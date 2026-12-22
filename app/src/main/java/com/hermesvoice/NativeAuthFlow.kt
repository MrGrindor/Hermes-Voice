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
    private const val TAG = "HermesVoice"
    private const val CALLBACK_TIMEOUT_MS = 600_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    private val _state = MutableStateFlow<AuthFlowState>(AuthFlowState.Idle)
    val state: StateFlow<AuthFlowState> = _state.asStateFlow()

    private var activeFlowId: Long = 0L
    private var activeJob: Job? = null
    private var activeServer: CallbackServer? = null
    private var pendingVerifier: String? = null
    private var pendingState: String? = null

    fun isActive(): Boolean {
        val current = _state.value
        return current is AuthFlowState.Waiting || current is AuthFlowState.Exchanging
    }

    fun begin(context: Context, baseUrl: String): String {
        val safeBaseUrl = ServerUrl.requireSecureUrl(baseUrl)
        val appContext = context.applicationContext

        // Cancel any in-flight flow before starting a new one.
        val oldJob: Job?
        val oldServer: CallbackServer?
        synchronized(lock) {
            activeFlowId += 1L
            oldJob = activeJob
            activeJob = null
            oldServer = activeServer
            activeServer = null
            pendingVerifier = null
            pendingState = null
            _state.value = AuthFlowState.Idle
        }
        oldJob?.cancel()
        oldServer?.close()

        val server = CallbackServer()
        val port = try {
            server.start()
        } catch (e: Exception) {
            server.close()
            AuthCallbackService.stop(appContext)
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
            pendingVerifier = verifier
            pendingState = expectedState
            _state.value = AuthFlowState.Waiting(port)
        }

        Log.i(TAG, "sign-in started, port=$port")
        AuthCallbackService.start(appContext)

        val job = scope.launch {
            try {
                val callback = server.awaitCallback(
                    timeoutMs = CALLBACK_TIMEOUT_MS,
                    expectedState = expectedState,
                )
                val stateOk = constantTimeEquals(callback.state, expectedState)
                Log.i(TAG, "callback received, state ok=$stateOk, error=${callback.error ?: "none"}")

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
                Log.i(TAG, "exchanging authorization code")

                val client = HermesClient(SettingsStore(appContext))
                client.exchangeNativeCode(code, verifier)
                val label = client.connectionSummary()
                if (updateStateIfCurrent(flowId, AuthFlowState.Succeeded(label))) {
                    Log.i(TAG, "signed in")
                    AuthCallbackService.finish(appContext, success = true, label = label)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: AuthTimeoutException) {
                val msg = e.message ?: AuthTimeoutException.DEFAULT_MESSAGE
                failFlow(flowId, appContext, msg)
            } catch (e: Exception) {
                val msg = e.message ?: "Sign-in failed"
                failFlow(flowId, appContext, msg)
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
        val appContext = context.applicationContext
        val jobToCancel: Job?
        val serverToClose: CallbackServer?
        synchronized(lock) {
            activeFlowId += 1L
            jobToCancel = activeJob
            activeJob = null
            serverToClose = activeServer
            activeServer = null
            pendingVerifier = null
            pendingState = null
            _state.value = AuthFlowState.Idle
        }
        jobToCancel?.cancel()
        serverToClose?.close()
        AuthCallbackService.stop(appContext)
    }

    fun reset() {
        synchronized(lock) {
            val current = _state.value
            if (current is AuthFlowState.Succeeded || current is AuthFlowState.Failed) {
                _state.value = AuthFlowState.Idle
            }
        }
    }

    private fun failFlow(flowId: Long, appContext: Context, message: String) {
        if (updateStateIfCurrent(flowId, AuthFlowState.Failed(message))) {
            Log.i(TAG, "sign-in failed: $message")
            AuthCallbackService.finish(appContext, success = false, label = null)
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
            pendingVerifier = null
            pendingState = null
        }
    }
}
