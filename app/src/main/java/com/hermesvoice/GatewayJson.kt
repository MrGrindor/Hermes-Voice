package com.hermesvoice

import org.json.JSONObject

/** Trimmed string value, or "" when the key is missing or JSON null (optString would give "null"). */
internal fun JSONObject.optNonNullString(key: String): String = optRawString(key).trim()

/** Like [optNonNullString] but keeps whitespace: for streamed chunks and reply text. */
internal fun JSONObject.optRawString(key: String): String =
    if (!has(key) || isNull(key)) "" else optString(key, "")

internal fun parseJsonOrNull(text: String): JSONObject? {
    if (text.isBlank()) return null
    return try {
        JSONObject(text)
    } catch (_: Exception) {
        null
    } catch (_: StackOverflowError) {
        null // nested too deeply
    }
}

internal fun hasRpcError(frame: JSONObject): Boolean =
    frame.has("error") && !frame.isNull("error")

internal fun extractRpcError(frame: JSONObject, fallback: String): String {
    val error = frame.optJSONObject("error") ?: return fallback
    val message = error.optNonNullString("message")
    val code = error.optInt("code", 0)
    return when {
        message.isNotEmpty() -> message
        code != 0 -> "$fallback (code $code)"
        else -> fallback
    }
}

/** Whether the gateway refused a request's parameters, as an older one does for a field it does not know. */
internal fun isInvalidParams(frame: JSONObject): Boolean {
    val error = frame.optJSONObject("error") ?: return false
    if (error.optInt("code", 0) != 4001) return false
    val reason = error.optJSONObject("data")?.optNonNullString("reason").orEmpty()
    return reason.ifEmpty { error.optNonNullString("message") } == "invalid_params"
}

/**
 * Whether a `session.resume` error means the session is gone for good. The canonical gateway sends
 * every refusal as code 4001 and names it in `data.reason`; the older one uses 4007, but also for a
 * live session that was replaced meanwhile ("session no longer live; retry resume").
 */
internal fun isSessionNotFound(frame: JSONObject): Boolean {
    val error = frame.optJSONObject("error") ?: return false
    val reason = error.optJSONObject("data")?.optNonNullString("reason").orEmpty()
    if (reason.isNotEmpty()) return reason == "not_found"
    val message = error.optNonNullString("message").lowercase()
    return message == "not_found" || message == "session not found" ||
        (error.optInt("code", 0) == 4007 && "retry resume" !in message)
}
