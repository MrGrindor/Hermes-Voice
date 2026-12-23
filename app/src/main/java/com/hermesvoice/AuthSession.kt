package com.hermesvoice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject

/** The stored sign-in and the server it belongs to, read as one consistent unit. */
data class AuthSnapshot(
    val baseUrl: String = "",
    val accessToken: String = "",
    val refreshToken: String = "",
    val provider: String = "",
    val expiresAt: Long = 0L,
) {
    /** True while nobody has signed in or out, rotated the tokens or changed the server in between. */
    fun sameLoginAs(other: AuthSnapshot): Boolean =
        baseUrl == other.baseUrl &&
            accessToken == other.accessToken &&
            refreshToken == other.refreshToken

    /** Tokens must never end up in a log line. */
    override fun toString(): String = "AuthSnapshot(redacted)"
}

/** Where the sign-in is kept. Every operation is atomic across the whole process. */
interface AuthStore {
    fun auth(): AuthSnapshot

    /** Replaces the tokens if [onlyIf] accepts the stored sign-in; returns whether it did. */
    fun saveTokens(tokens: AuthSnapshot, onlyIf: (AuthSnapshot) -> Boolean): Boolean

    /** Signs out if [onlyIf] accepts the stored sign-in; returns whether it did. */
    fun clearAuth(onlyIf: (AuthSnapshot) -> Boolean): Boolean
}

/**
 * Serialises token refreshes. The refresh token rotates, so the whole process must share [shared],
 * no matter how many [HermesClient]s there are.
 */
internal class RefreshGate(
    /**
     * Refreshes outlive the caller: a cancelled caller stops waiting at once, but the rotated
     * refresh token in the response must still be stored or the user is signed out.
     */
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val mutex = Mutex()

    suspend fun <T> run(refresh: suspend () -> T): T {
        // Waiting happens on the caller's coroutine: a cancelled waiter leaves the queue instead of
        // sending a refresh nobody wants. Only the refresh itself is detached.
        mutex.lock()
        try {
            currentCoroutineContext().ensureActive()
        } catch (e: CancellationException) {
            mutex.unlock()
            throw e
        }
        return scope.async {
            try {
                refresh()
            } finally {
                mutex.unlock()
            }
        }.await()
    }

    companion object {
        val shared = RefreshGate()
    }
}

/**
 * Hands out usable access tokens and refreshes them single-flight. A refresh result only takes
 * effect while the sign-in it was made for is still the stored one, so a late response can neither
 * undo a sign-out nor touch a newer sign-in.
 */
internal class AuthSession(
    private val store: AuthStore,
    private val gate: RefreshGate = RefreshGate.shared,
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / 1000L },
    /** Sends the refresh request for the given sign-in. */
    private val sendRefresh: suspend (AuthSnapshot) -> RawResponse,
) {
    /** The stored sign-in, refreshed first when its access token is missing or about to expire. */
    suspend fun fresh(): AuthSnapshot {
        val stored = store.auth()
        if (!needsRefresh(stored)) return stored
        return refresh(stored.baseUrl) { !needsRefresh(it) }
    }

    /** A replacement for [rejected], whose access token the server answered with a 401. */
    suspend fun afterUnauthorized(rejected: AuthSnapshot): AuthSnapshot =
        refresh(rejected.baseUrl) { it.accessToken.isNotBlank() && it.accessToken != rejected.accessToken }

    /** Signs out (unless [auth] is no longer the stored sign-in) and reports the expired session. */
    fun expire(auth: AuthSnapshot): Nothing {
        store.clearAuth { it.sameLoginAs(auth) }
        throw HermesException(HermesClient.SESSION_EXPIRED_MESSAGE)
    }

    private suspend fun refresh(baseUrl: String, usable: (AuthSnapshot) -> Boolean): AuthSnapshot = gate.run {
        // Re-read under the lock: another caller may have rotated the tokens meanwhile.
        val current = storedFor(baseUrl)
        if (usable(current)) return@run current
        if (current.refreshToken.isBlank()) expire(current)

        val response = sendRefresh(current)
        when {
            response.isSuccessful -> {
                val json = parseJsonOrNull(response.body)
                    ?: throw HermesException("Invalid response from token refresh")
                val refreshed = tokensFrom(json, previous = current)
                    ?: throw HermesException("Server returned no access token on refresh")
                if (store.saveTokens(refreshed) { it.sameLoginAs(current) }) refreshed else superseding(baseUrl)
            }
            response.code == 400 || response.code == 401 ->
                if (store.clearAuth { it.sameLoginAs(current) }) {
                    throw HermesException(HermesClient.SESSION_EXPIRED_MESSAGE)
                } else {
                    superseding(baseUrl)
                }
            else -> throw HermesException(
                "Could not reach server: " +
                    HermesClient.extractError(response.code, response.body, "HTTP ${response.code}"),
            )
        }
    }

    /** The newer sign-in that replaced the one being refreshed; fails if the user signed out. */
    private fun superseding(baseUrl: String): AuthSnapshot {
        val stored = storedFor(baseUrl)
        if (stored.accessToken.isBlank()) throw HermesException(HermesClient.SESSION_EXPIRED_MESSAGE)
        return stored
    }

    /** Requests belong to one server: never answer with a token issued by another. */
    private fun storedFor(baseUrl: String): AuthSnapshot {
        val stored = store.auth()
        if (stored.baseUrl != baseUrl) throw HermesException(SERVER_CHANGED_MESSAGE)
        return stored
    }

    private fun needsRefresh(auth: AuthSnapshot): Boolean = when {
        auth.accessToken.isBlank() -> true
        auth.expiresAt <= 0L -> false
        else -> auth.expiresAt <= nowSeconds() + EXPIRY_LEEWAY_SECONDS
    }

    companion object {
        const val SERVER_CHANGED_MESSAGE = "Server changed — try again"
        private const val EXPIRY_LEEWAY_SECONDS = 120L

        /**
         * Tokens of a sign-in or refresh response, or null without an access token. [previous]
         * supplies the server and whatever the response leaves out.
         */
        fun tokensFrom(json: JSONObject, previous: AuthSnapshot): AuthSnapshot? {
            val accessToken = json.optNonNullString("access_token")
            if (accessToken.isBlank()) return null
            return AuthSnapshot(
                baseUrl = previous.baseUrl,
                accessToken = accessToken,
                refreshToken = json.optNonNullString("refresh_token").ifBlank { previous.refreshToken },
                provider = json.optNonNullString("provider").ifBlank { previous.provider },
                expiresAt = if (json.isNull("expires_at")) 0L else json.optLong("expires_at", 0L),
            )
        }
    }
}
