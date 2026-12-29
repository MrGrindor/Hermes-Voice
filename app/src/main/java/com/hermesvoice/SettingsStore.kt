package com.hermesvoice

import android.content.Context
import android.content.SharedPreferences
import java.net.URI
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/**
 * Pure URL normalization and WebSocket derivation helpers (no Android framework types).
 *
 * Security policy: public servers must use https://. Plain http:// is accepted only for
 * loopback / private LAN hosts (see [isPrivateHost]), since the bearer token travels with it.
 */
object ServerUrl {
    fun normalizeBaseUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            throw IllegalArgumentException("Server URL is required")
        }
        val lower = trimmed.lowercase()
        val scheme = when {
            lower.startsWith("https://") -> "https"
            lower.startsWith("http://") -> "http"
            else -> throw IllegalArgumentException("Server URL must start with http:// or https://")
        }
        val rest = trimmed.substring(scheme.length + 3).trimEnd('/')
        if (rest.isEmpty() || rest.any { it.isWhitespace() }) {
            throw IllegalArgumentException("Invalid server URL")
        }
        val normalized = "$scheme://$rest"
        val uri = try {
            URI(normalized)
        } catch (_: Exception) {
            // Without the cause: its message repeats the URL, which may contain a password.
            throw IllegalArgumentException("Invalid server URL")
        }
        if (uri.host.isNullOrBlank()) {
            throw IllegalArgumentException("Server URL must include a valid host")
        }
        if (uri.port < -1 || uri.port > 65535) {
            throw IllegalArgumentException("Invalid port in server URL")
        }
        return normalized
    }

    /**
     * [normalizeBaseUrl] plus the rules for a server to connect to: scheme, host, optional port and
     * path only, and no plain http:// to a public host.
     */
    fun requireSecureUrl(raw: String): String {
        val normalized = normalizeBaseUrl(raw)
        requirePlainServerUrl(URI(normalized))
        if (normalized.startsWith("http://")) {
            val host = hostOrNull(normalized).orEmpty()
            if (!isPrivateHost(host)) {
                throw IllegalArgumentException(
                    "Plain http:// is only allowed for private LAN addresses — use https:// for $host"
                )
            }
        }
        return normalized
    }

    /** The messages leave the URL out: user info may contain a password. */
    private fun requirePlainServerUrl(uri: URI) {
        if (uri.rawAuthority.orEmpty().contains('@')) {
            throw IllegalArgumentException("Server URL must not contain a user name or password")
        }
        if (uri.rawQuery != null || uri.rawFragment != null) {
            throw IllegalArgumentException("Server URL must not contain ? or #")
        }
        // Some parsers read such octets as octal, so the address would be ambiguous.
        val octets = uri.host.orEmpty().trimEnd('.').split('.')
        if (octets.size == 4 && octets.all { octet -> octet.isNotEmpty() && octet.all { it in '0'..'9' } } &&
            octets.any { it.length > 1 && it.startsWith('0') }
        ) {
            throw IllegalArgumentException("IP address in server URL must not have leading zeros")
        }
    }

    fun toWebSocketBaseUrl(baseUrl: String): String {
        val normalized = requireSecureUrl(baseUrl)
        return when {
            normalized.startsWith("https://") -> "wss://" + normalized.removePrefix("https://")
            normalized.startsWith("http://") -> "ws://" + normalized.removePrefix("http://")
            else -> throw IllegalArgumentException("Unsupported URL scheme: $normalized")
        }
    }

    /** True for a valid plain-http URL to a private host (allowed, but shown with a warning). */
    fun isPrivateHttpUrl(raw: String): Boolean {
        val host = plainHttpHostOrNull(raw) ?: return false
        return isPrivateHost(host)
    }

    /** True for a valid plain-http URL to a public host (rejected by [requireSecureUrl]). */
    fun isInsecurePublicHttpUrl(raw: String): Boolean {
        val host = plainHttpHostOrNull(raw) ?: return false
        return !isPrivateHost(host)
    }

    /** Host of [raw] if it is a valid http:// URL; null for https://, invalid URLs or no host. */
    private fun plainHttpHostOrNull(raw: String): String? {
        val normalized = try {
            normalizeBaseUrl(raw)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (!normalized.startsWith("http://")) return null
        return hostOrNull(normalized)
    }

    private fun hostOrNull(normalizedUrl: String): String? = try {
        URI(normalizedUrl).host
    } catch (_: Exception) {
        null
    }

    fun isPrivateHost(rawHost: String): Boolean {
        var host = rawHost.trim().lowercase()
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length - 1)
        }
        val zoneIdx = host.indexOf('%')
        if (zoneIdx >= 0) {
            host = host.substring(0, zoneIdx)
        }
        host = host.trimEnd('.')
        if (host.isEmpty()) return false

        if (host == "localhost") return true

        parseIpv4(host)?.let { octets ->
            return octets[0] == 127 ||
                octets[0] == 10 ||
                (octets[0] == 192 && octets[1] == 168) ||
                (octets[0] == 172 && octets[1] in 16..31)
        }

        if (host.contains(':')) {
            val groups = parseIpv6Groups(host) ?: return false
            val isLoopback = (0..6).all { groups[it] == 0 } && groups[7] == 1
            val isUla = (groups[0] and 0xFE00) == 0xFC00 // fc00::/7
            val isLinkLocal = (groups[0] and 0xFFC0) == 0xFE80 // fe80::/10
            return isLoopback || isUla || isLinkLocal
        }

        return false
    }

    private fun parseIpv4(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val octets = IntArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.isEmpty() || part.any { it !in '0'..'9' }) return null
            val v = part.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            octets[i] = v
        }
        return octets
    }

    private fun parseIpv6Groups(host: String): IntArray? {
        val halves = host.split("::")
        if (halves.size > 2) return null

        fun parsePart(part: String): List<Int>? {
            if (part.isEmpty()) return emptyList()
            val items = part.split(':')
            val out = ArrayList<Int>(items.size)
            for (item in items) {
                if (item.isEmpty() || item.length > 4) return null
                val v = item.toIntOrNull(16) ?: return null
                if (v !in 0..0xFFFF) return null
                out.add(v)
            }
            return out
        }

        val left = parsePart(halves[0]) ?: return null
        if (halves.size == 1) {
            if (left.size != 8) return null
            return left.toIntArray()
        }
        val right = parsePart(halves[1]) ?: return null
        val missing = 8 - left.size - right.size
        if (missing < 1) return null
        val groups = IntArray(8)
        for (i in left.indices) groups[i] = left[i]
        for (i in right.indices) groups[left.size + missing + i] = right[i]
        return groups
    }
}

class SettingsStore internal constructor(private val prefs: SharedPreferences) : SessionIdStore, AuthStore {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
    )

    // Server and sign-in. They change together, so every write is one edit under [authLock] and
    // reads that need more than one of them go through [auth].
    val baseUrl: String get() = prefs.getString(KEY_BASE_URL, "") ?: ""
    val accountLabel: String get() = prefs.getString(KEY_ACCOUNT_LABEL, "") ?: ""

    // User preferences. "Listen automatically" must default to off.
    var speakReplies: Boolean by booleanPref(KEY_SPEAK_REPLIES, true)
    var autoListen: Boolean by booleanPref(KEY_AUTO_LISTEN, false)
    var continuousConversation: Boolean by booleanPref(KEY_CONTINUOUS_CONVERSATION, false)

    /**
     * Interrupt by talking: keep the microphone open while a spoken reply plays, so speech stops it.
     * Off by default: on phones whose echo canceller lets the reply through, Hermes hears itself.
     */
    var interruptByTalking: Boolean by booleanPref(KEY_INTERRUPT_BY_TALKING, false)

    /** Screen context: attach the text of the last other-app screen to each request (§1d). */
    var screenContext: Boolean by booleanPref(KEY_SCREEN_CONTEXT, false)

    /** The user wants the wake word; whether it is listening is [WakeWordService.activeState]. */
    var wakeWordEnabled: Boolean by booleanPref(KEY_WAKE_WORD_ENABLED, false)

    // App state.
    override var sessionId: String
        get() = synchronized(authLock) { prefs.getString(KEY_SESSION_ID, "") ?: "" }
        set(value) {
            synchronized(authLock) {
                prefs.edit().putString(KEY_SESSION_ID, value).apply()
            }
        }

    /** The Hermes profile that answers the turns; "" leaves the choice to the server. */
    var agentProfile: String
        get() = synchronized(authLock) { prefs.getString(KEY_AGENT_PROFILE, "") ?: "" }
        set(value) {
            val profile = value.trim()
            synchronized(authLock) {
                if (profile == agentProfile) return
                // A conversation belongs to the agent that ran it, so this also does [clearSession].
                sessionGenerationCounter++
                prefs.edit()
                    .putString(KEY_AGENT_PROFILE, profile)
                    .putString(KEY_SESSION_ID, "")
                    .apply()
            }
        }
    var remindersJson: String by stringPref(KEY_REMINDERS, "[]")
    var clockJson: String by stringPref(KEY_CLOCK, "[]")
    var askedNotificationPermission: Boolean by booleanPref(KEY_ASKED_NOTIFICATIONS, false)

    val hasAuth: Boolean
        get() = auth().run { accessToken.isNotBlank() || refreshToken.isNotBlank() }

    val isConfigured: Boolean
        get() = auth().run { baseUrl.isNotBlank() && (accessToken.isNotBlank() || refreshToken.isNotBlank()) }

    /**
     * Forgets the conversation. Always counts as a new one, even when no id was stored yet: the
     * first turn of a conversation may be about to store its own.
     */
    override fun clearSession() {
        synchronized(authLock) {
            sessionGenerationCounter++
            prefs.edit().putString(KEY_SESSION_ID, "").apply()
        }
    }

    override fun compareAndSetSession(expected: String, newValue: String): Boolean =
        synchronized(authLock) {
            val current = prefs.getString(KEY_SESSION_ID, "") ?: ""
            if (current != expected) return false
            if (newValue != current) {
                sessionGenerationCounter++
                prefs.edit().putString(KEY_SESSION_ID, newValue).apply()
            }
            true
        }

    override fun sessionGeneration(): Long = synchronized(authLock) { sessionGenerationCounter }

    fun authGeneration(): Long = synchronized(authLock) { authGenerationCounter }

    fun noteNewSignIn() {
        synchronized(authLock) {
            authGenerationCounter++
        }
    }

    override fun auth(): AuthSnapshot = synchronized(authLock) {
        AuthSnapshot(
            baseUrl = baseUrl,
            accessToken = prefs.getString(KEY_ACCESS_TOKEN, "") ?: "",
            refreshToken = prefs.getString(KEY_REFRESH_TOKEN, "") ?: "",
            provider = prefs.getString(KEY_TOKEN_PROVIDER, "") ?: "",
            expiresAt = prefs.getLong(KEY_TOKEN_EXPIRES_AT, 0L),
        )
    }

    override fun saveTokens(tokens: AuthSnapshot, onlyIf: (AuthSnapshot) -> Boolean): Boolean = editAuthIf(onlyIf) {
        putString(KEY_ACCESS_TOKEN, tokens.accessToken)
        putString(KEY_REFRESH_TOKEN, tokens.refreshToken)
        putString(KEY_TOKEN_PROVIDER, tokens.provider)
        putLong(KEY_TOKEN_EXPIRES_AT, tokens.expiresAt)
    }

    /** Saves the tokens of a fresh sign-in; the auth generation bumps in the same locked edit. */
    fun saveTokensForNewSignIn(tokens: AuthSnapshot, onlyIf: (AuthSnapshot) -> Boolean): Boolean = editAuthIf(onlyIf) {
        putString(KEY_ACCESS_TOKEN, tokens.accessToken)
        putString(KEY_REFRESH_TOKEN, tokens.refreshToken)
        putString(KEY_TOKEN_PROVIDER, tokens.provider)
        putLong(KEY_TOKEN_EXPIRES_AT, tokens.expiresAt)
        authGenerationCounter++
    }

    override fun clearAuth(onlyIf: (AuthSnapshot) -> Boolean): Boolean = editAuthIf(onlyIf) {
        removeAuth()
        authGenerationCounter++
    }

    /** Signs out on this device. */
    fun clearAuth() {
        clearAuth { true }
    }

    fun saveAccountLabel(label: String, onlyIf: (AuthSnapshot) -> Boolean): Boolean = editAuthIf(onlyIf) {
        putString(KEY_ACCOUNT_LABEL, label)
    }

    /** Whether [changeServer] with [url] would end a sign-in. */
    fun changingServerSignsOut(url: String): Boolean = hasAuth && auth().baseUrl != cleanServerUrl(url)

    /**
     * Stores the server URL; a different server also signs out (tokens belong to the old one) and
     * forgets the chosen agent (so do profile names).
     */
    fun changeServer(url: String) {
        val cleaned = cleanServerUrl(url)
        editAuthIf({ it.baseUrl != cleaned }) {
            removeAuth()
            putString(KEY_BASE_URL, cleaned)
            remove(KEY_AGENT_PROFILE)
            authGenerationCounter++
        }
    }

    private fun cleanServerUrl(url: String): String = url.trim().trimEnd('/')

    private fun editAuthIf(
        onlyIf: (AuthSnapshot) -> Boolean,
        change: SharedPreferences.Editor.() -> Unit,
    ): Boolean = synchronized(authLock) {
        if (!onlyIf(auth())) return false
        prefs.edit().apply(change).apply()
        true
    }

    /** Signing out also ends the conversation. */
    private fun SharedPreferences.Editor.removeAuth() {
        sessionGenerationCounter++
        remove(KEY_ACCESS_TOKEN)
        remove(KEY_REFRESH_TOKEN)
        remove(KEY_TOKEN_PROVIDER)
        remove(KEY_TOKEN_EXPIRES_AT)
        remove(KEY_ACCOUNT_LABEL)
        remove(KEY_LEGACY_USERNAME)
        remove(KEY_LEGACY_PASSWORD)
        remove(KEY_LEGACY_COOKIES)
        remove(KEY_SESSION_ID)
    }

    /** Removes username/password/cookie keys stored by pre-OAuth versions of the app. */
    fun clearLegacyAuthKeys() {
        if (prefs.contains(KEY_LEGACY_USERNAME) ||
            prefs.contains(KEY_LEGACY_PASSWORD) ||
            prefs.contains(KEY_LEGACY_COOKIES)
        ) {
            prefs.edit()
                .remove(KEY_LEGACY_USERNAME)
                .remove(KEY_LEGACY_PASSWORD)
                .remove(KEY_LEGACY_COOKIES)
                .apply()
        }
    }

    private fun stringPref(key: String, default: String = "") = object : ReadWriteProperty<Any?, String> {
        override fun getValue(thisRef: Any?, property: KProperty<*>): String =
            prefs.getString(key, default) ?: default

        override fun setValue(thisRef: Any?, property: KProperty<*>, value: String) {
            prefs.edit().putString(key, value).apply()
        }
    }

    private fun booleanPref(key: String, default: Boolean) = object : ReadWriteProperty<Any?, Boolean> {
        override fun getValue(thisRef: Any?, property: KProperty<*>): Boolean = prefs.getBoolean(key, default)

        override fun setValue(thisRef: Any?, property: KProperty<*>, value: Boolean) {
            prefs.edit().putBoolean(key, value).apply()
        }
    }

    companion object {
        /** Process-wide, like the preferences file: every [SettingsStore] shares it. */
        private val authLock = Any()
        private var authGenerationCounter = 0L
        private var sessionGenerationCounter = 0L

        // Stored preference names/keys: never rename (existing installs would lose their session).
        const val PREFS_NAME = "hermes_voice"
        const val KEY_BASE_URL = "base_url"
        const val KEY_ACCESS_TOKEN = "access_token"
        const val KEY_REFRESH_TOKEN = "refresh_token"
        const val KEY_TOKEN_PROVIDER = "token_provider"
        const val KEY_TOKEN_EXPIRES_AT = "token_expires_at"
        const val KEY_ACCOUNT_LABEL = "account_label"
        const val KEY_SPEAK_REPLIES = "speak_replies"
        const val KEY_INTERRUPT_BY_TALKING = "interrupt_by_talking"
        const val KEY_AUTO_LISTEN = "auto_listen"
        const val KEY_CONTINUOUS_CONVERSATION = "continuous_conversation"
        const val KEY_SCREEN_CONTEXT = "screen_context"
        const val KEY_WAKE_WORD_ENABLED = "wake_word_enabled"
        const val KEY_SESSION_ID = "session_id"
        const val KEY_AGENT_PROFILE = "agent_profile"
        const val KEY_REMINDERS = "reminders"
        const val KEY_CLOCK = "clock_alarms"
        private const val KEY_ASKED_NOTIFICATIONS = "asked_notifications"
        private const val KEY_LEGACY_USERNAME = "username"
        private const val KEY_LEGACY_PASSWORD = "password"
        private const val KEY_LEGACY_COOKIES = "cookies"
    }
}
