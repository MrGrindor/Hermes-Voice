package com.hermesvoice

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface AuthFlowState {
    data object Idle : AuthFlowState
    data class Waiting(val port: Int) : AuthFlowState
    data object Exchanging : AuthFlowState
    data class Succeeded(val label: String) : AuthFlowState
    data class Failed(val message: String) : AuthFlowState
}

/**
 * Application-scoped sign-in state machine owning the loopback CallbackServer, PKCE secrets
 * (memory only), and token exchange so browser sign-in survives activity recreation and
 * backgrounding.
 */
object NativeAuthFlow {
    private const val CALLBACK_TIMEOUT_MS = 600_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    private val _state = MutableStateFlow<AuthFlowState>(AuthFlowState.Idle)
    val state: StateFlow<AuthFlowState> = _state.asStateFlow()

    // Every begin/cancel bumps the id so callbacks from a superseded flow are ignored.
    private var activeFlowId: Long = 0L
    private var activeJob: Job? = null
    private var activeServer: CallbackServer? = null

    /** Starts a browser sign-in and returns the authorize URL to open. */
    fun begin(context: Context, baseUrl: String): String {
        val safeBaseUrl = ServerUrl.requireSecureUrl(baseUrl)
        val appContext = context.applicationContext

        // Cancel any in-flight flow before starting a new one.
        val previousFlowId = abandonActiveFlow()
        SignInNotifications.cancelResult(appContext)

        val server = CallbackServer()
        val port = try {
            server.start()
        } catch (e: Exception) {
            server.close()
            AuthCallbackService.stop(appContext, previousFlowId)
            throw e
        }

        // Keep PKCE verifier and state in memory only; never persist or log them.
        val verifier = Pkce.newVerifier()
        val challenge = Pkce.challengeS256(verifier)
        val expectedState = Pkce.newState()
        val redirectUri = NativeAuthUrls.buildRedirectUri(port)
        val authorizeUrl = NativeAuthUrls.buildAuthorizeUrl(
            baseUrl = safeBaseUrl,
            redirectUri = redirectUri,
            codeChallenge = challenge,
            state = expectedState,
        )

        val flowId: Long
        synchronized(lock) {
            activeFlowId += 1L
            flowId = activeFlowId
            activeServer = server
            _state.value = AuthFlowState.Waiting(port)
        }

        Log.i(LOG_TAG, "sign-in started, port=$port")
        AuthCallbackService.start(appContext, flowId)

        val job = scope.launch {
            try {
                val callback = server.awaitCallback(
                    timeoutMs = CALLBACK_TIMEOUT_MS,
                    expectedState = expectedState,
                )
                // CallbackServer already rejects a wrong state; re-checked here as defence in depth.
                val stateOk = constantTimeEquals(callback.state, expectedState)
                Log.i(LOG_TAG, "callback received, state ok=$stateOk, error=${callback.error ?: "none"}")

                if (!stateOk) {
                    failFlow(flowId, appContext, "Sign-in failed (state mismatch)")
                    return@launch
                }

                if (!callback.error.isNullOrBlank()) {
                    val detail = if (!callback.errorDescription.isNullOrBlank()) {
                        "${callback.error}: ${callback.errorDescription}"
                    } else {
                        callback.error
                    }
                    failFlow(flowId, appContext, "Sign-in failed: $detail")
                    return@launch
                }

                val code = callback.code
                if (code.isNullOrBlank()) {
                    failFlow(flowId, appContext, "Sign-in failed (missing authorization code)")
                    return@launch
                }

                if (!updateStateIfCurrent(flowId, AuthFlowState.Exchanging)) {
                    return@launch
                }
                Log.i(LOG_TAG, "exchanging authorization code")

                val client = HermesClient(SettingsStore(appContext))
                client.exchangeNativeCode(safeBaseUrl, code, verifier)
                val label = client.connectionSummary()
                if (updateStateIfCurrent(flowId, AuthFlowState.Succeeded(label))) {
                    Log.i(LOG_TAG, "signed in")
                    SignInNotifications.postSuccess(appContext, label)
                    AuthCallbackService.stop(appContext, flowId)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: AuthTimeoutException) {
                failFlow(flowId, appContext, e.message ?: AuthTimeoutException.DEFAULT_MESSAGE)
            } catch (e: Exception) {
                failFlow(flowId, appContext, e.message ?: "Sign-in failed")
            } finally {
                server.close()
                clearFlowResourcesIfCurrent(flowId)
            }
        }

        synchronized(lock) {
            if (activeFlowId == flowId) {
                activeJob = job
            } else {
                job.cancel()
            }
        }

        return authorizeUrl
    }

    fun cancel(context: Context) {
        val flowId = abandonActiveFlow()
        AuthCallbackService.stop(context.applicationContext, flowId)
    }

    fun reset() {
        synchronized(lock) {
            val current = _state.value
            if (current is AuthFlowState.Succeeded || current is AuthFlowState.Failed) {
                _state.value = AuthFlowState.Idle
            }
        }
    }

    /**
     * Invalidates the current flow (if any), returns to Idle and releases its job and server.
     * Returns the id of the abandoned flow.
     */
    private fun abandonActiveFlow(): Long {
        val flowId: Long
        val oldJob: Job?
        val oldServer: CallbackServer?
        synchronized(lock) {
            flowId = activeFlowId
            activeFlowId += 1L
            oldJob = activeJob
            activeJob = null
            oldServer = activeServer
            activeServer = null
            _state.value = AuthFlowState.Idle
        }
        oldJob?.cancel()
        oldServer?.close()
        return flowId
    }

    private fun failFlow(flowId: Long, appContext: Context, message: String) {
        if (updateStateIfCurrent(flowId, AuthFlowState.Failed(message))) {
            Log.i(LOG_TAG, "sign-in failed: $message")
            AuthCallbackService.stop(appContext, flowId)
        }
    }

    private fun updateStateIfCurrent(flowId: Long, newState: AuthFlowState): Boolean {
        synchronized(lock) {
            if (activeFlowId != flowId) return false
            _state.value = newState
            return true
        }
    }

    private fun clearFlowResourcesIfCurrent(flowId: Long) {
        synchronized(lock) {
            if (activeFlowId != flowId) return
            activeJob = null
            activeServer = null
        }
    }
}
