package com.hermesvoice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AuthSessionTest {
    private val now = 1_000L
    private val old = AuthSnapshot("https://a.example", "access1", "refresh1", "github", expiresAt = now - 1)
    private val newLogin = AuthSnapshot("https://a.example", "accessN", "refreshN", "google", expiresAt = now + 9_999)
    private val settings = SettingsStore(FakePreferences()).apply {
        changeServer(old.baseUrl)
        saveTokens(old) { true }
    }
    private val requests = ArrayList<AuthSnapshot>()

    private val rotated = RawResponse(
        200, true, """{"access_token":"access2","refresh_token":"refresh2","expires_at":${now + 3_600}}""",
    )
    private val rejected = RawResponse(401, false, """{"detail":"invalid refresh token"}""")

    /** Two sessions made from one call to this share a gate, like two HermesClients do. */
    private fun TestScope.gate() =
        RefreshGate(CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)))

    private fun session(gate: RefreshGate, respond: suspend () -> RawResponse) =
        AuthSession(settings, gate, nowSeconds = { now }) {
            requests.add(it)
            respond()
        }

    private suspend fun assertFails(message: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: HermesException) {
            assertEquals(message, e.message)
            return
        }
        fail("expected: $message")
    }

    @Test
    fun aValidTokenIsUsedWithoutRefreshing() = runTest {
        settings.saveTokens(newLogin) { true }
        assertEquals(newLogin, session(gate()) { error("no refresh expected") }.fresh())
    }

    @Test
    fun refreshStoresTheRotatedTokensAndKeepsWhatTheServerLeftOut() = runTest {
        val fresh = session(gate()) { rotated }.fresh()
        assertEquals(old.copy(accessToken = "access2", refreshToken = "refresh2", expiresAt = now + 3_600), fresh)
        assertEquals(fresh, settings.auth())
    }

    @Test
    fun concurrentRefreshesOfDifferentClientsAreSingleFlight() = runTest {
        val gate = gate()
        val answer = CompletableDeferred<RawResponse>()
        val a = async { session(gate) { answer.await() }.fresh() }
        val b = async { session(gate) { answer.await() }.afterUnauthorized(old) }
        runCurrent()
        answer.complete(rotated)
        assertEquals("access2", a.await().accessToken)
        assertEquals("access2", b.await().accessToken)
        assertEquals(1, requests.size)
    }

    @Test
    fun aRefreshFinishingAfterSignOutStoresNothing() = runTest {
        assertFails(HermesClient.SESSION_EXPIRED_MESSAGE) {
            session(gate()) { settings.clearAuth(); rotated }.fresh()
        }
        assertEquals(AuthSnapshot(baseUrl = old.baseUrl), settings.auth())
    }

    @Test
    fun aRefreshFinishingAfterAServerChangeStoresNothing() = runTest {
        assertFails(AuthSession.SERVER_CHANGED_MESSAGE) {
            session(gate()) { settings.changeServer("https://b.example"); rotated }.fresh()
        }
        assertEquals(AuthSnapshot(baseUrl = "https://b.example"), settings.auth())
    }

    @Test
    fun aRefreshFinishingAfterANewSignInUsesTheNewSignIn() = runTest {
        val auth = session(gate()) { settings.saveTokens(newLogin) { true }; rotated }.fresh()
        assertEquals(newLogin, auth)
        assertEquals(newLogin, settings.auth())
    }

    @Test
    fun aRejectedRefreshSignsOut() = runTest {
        assertFails(HermesClient.SESSION_EXPIRED_MESSAGE) { session(gate()) { rejected }.fresh() }
        assertEquals(AuthSnapshot(baseUrl = old.baseUrl), settings.auth())
    }

    @Test
    fun aRejectedRefreshDoesNotEraseTokensThatReplacedIt() = runTest {
        val auth = session(gate()) { settings.saveTokens(newLogin) { true }; rejected }.fresh()
        assertEquals(newLogin, auth)
        assertEquals(newLogin, settings.auth())
    }

    @Test
    fun aServerErrorKeepsTheSignIn() = runTest {
        assertFails("Could not reach server: HTTP 503 (HTTP 503)") {
            session(gate()) { RawResponse(503, false, "") }.fresh()
        }
        assertEquals(old, settings.auth())
    }

    @Test
    fun withoutARefreshTokenAnExpiredSignInEndsWithoutARequest() = runTest {
        settings.saveTokens(old.copy(refreshToken = "")) { true }
        assertFails(HermesClient.SESSION_EXPIRED_MESSAGE) { session(gate()) { rotated }.fresh() }
        assertTrue(requests.isEmpty())
        assertEquals("", settings.auth().accessToken)
    }

    @Test
    fun aLateExpiryDoesNotEraseANewerSignIn() = runTest {
        settings.saveTokens(newLogin) { true }
        assertFails(HermesClient.SESSION_EXPIRED_MESSAGE) { session(gate()) { rotated }.expire(old) }
        assertEquals(newLogin, settings.auth())
    }

    @Test
    fun aCancelledCallerStillGetsTheRotatedTokenStored() = runTest {
        val answer = CompletableDeferred<RawResponse>()
        val caller = launch { session(gate()) { answer.await() }.fresh() }
        runCurrent()
        caller.cancel()
        runCurrent()
        assertTrue(caller.isCompleted)
        answer.complete(rotated)
        runCurrent()
        assertEquals("refresh2", settings.auth().refreshToken)
    }

    @Test
    fun aWaiterCancelledInTheQueueSendsNoRefreshLater() = runTest {
        val gate = gate()
        val answer = CompletableDeferred<RawResponse>()
        val holder = async { runCatching { session(gate) { answer.await() }.fresh() } }
        runCurrent()
        val waiter = launch { session(gate) { rotated }.fresh() }
        runCurrent()
        waiter.cancel()
        runCurrent()
        assertTrue(waiter.isCompleted)

        // The sign-in still needs a refresh after this, so a leftover waiter would send one.
        answer.complete(RawResponse(503, false, ""))
        runCurrent()
        assertTrue(holder.await().isFailure)
        assertEquals(1, requests.size)

        assertEquals("access2", session(gate) { rotated }.fresh().accessToken)
        assertEquals(2, requests.size)
    }

    @Test
    fun anAlreadyCancelledCallerLeavesTheGateOpen() = runTest {
        val gate = gate()
        launch {
            cancel()
            session(gate) { rotated }.fresh()
        }
        runCurrent()
        assertTrue(requests.isEmpty())
        assertEquals("access2", session(gate) { rotated }.fresh().accessToken)
    }
}
