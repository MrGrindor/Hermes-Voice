package com.hermesvoice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class RawResponse(
    val code: Int,
    val isSuccessful: Boolean,
    val body: String,
)

/** Largest HTTP response body that is read into memory. */
internal const val MAX_RESPONSE_BYTES = 8L * 1024 * 1024

/**
 * Runs the call and reads its body; cancelling the coroutine aborts the call at any point. A body
 * of more than [maxBytes] is an error.
 */
internal suspend fun Call.awaitRaw(maxBytes: Long = MAX_RESPONSE_BYTES): RawResponse = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            cont.resumeWithException(unreachable(e))
        }

        override fun onResponse(call: Call, response: Response) {
            val raw = try {
                response.use {
                    // Buffers at most maxBytes + 1 bytes; true means the body really is that long.
                    if (it.body?.source()?.request(maxBytes + 1) == true) {
                        throw HermesException("Response too large")
                    }
                    RawResponse(
                        code = it.code,
                        isSuccessful = it.isSuccessful,
                        body = it.body?.string().orEmpty(),
                    )
                }
            } catch (e: HermesException) {
                cont.resumeWithException(e)
                return
            } catch (e: Exception) {
                cont.resumeWithException(unreachable(e))
                return
            }
            cont.resume(raw)
        }
    })
}

private fun unreachable(e: Exception) =
    HermesException("Could not reach server: ${e.message ?: "network error"}", e)

/**
 * First line of every generic `catch` that goes on to update state: work that was cancelled can
 * still fail with an ordinary exception, and that must not overwrite the state of its successor.
 */
internal suspend fun rethrowIfCancelled(e: Exception) {
    if (e is CancellationException) throw e
    currentCoroutineContext().ensureActive()
}
