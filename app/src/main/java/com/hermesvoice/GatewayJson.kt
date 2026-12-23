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
