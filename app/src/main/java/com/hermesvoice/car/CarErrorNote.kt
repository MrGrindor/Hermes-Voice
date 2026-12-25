package com.hermesvoice.car

import com.hermesvoice.HermesClient
import com.hermesvoice.HermesException

private val HTTP_CODE = Regex("""\bHTTP (\d{3})\b""")

/**
 * What the car screen says about a failed turn. Never the exception's own message, which may contain
 * host names, server text or part of a reply.
 */
internal fun carErrorNote(e: Throwable): String {
    val message = e.message.orEmpty()
    if (e is HermesException && message == HermesClient.SESSION_EXPIRED_MESSAGE) {
        return "Sign in again on your phone"
    }
    if (e is HermesException && message == HermesClient.SWITCH_AGENTS_MESSAGE) {
        return "Can't switch agents on this server"
    }
    val code = HTTP_CODE.find(message)?.groupValues?.get(1)
    return if (code == null) "Request failed" else "Request failed (HTTP $code)"
}
