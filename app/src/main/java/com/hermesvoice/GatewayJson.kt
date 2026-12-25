package com.hermesvoice

import org.json.JSONObject

/** Trimmed string value, or "" when the key is missing or JSON null (optString would give "null"). */
internal fun JSONObject.optNonNullString(key: String): String = optRawString(key).trim()

/** Like [optNonNullString] but keeps whitespace: for streamed chunks and reply text. */
internal fun JSONObject.optRawString(key: String): String =
    if (!has(key) || isNull(key)) "" else optString(key, "")

/** The key's value only when it is a JSON string; never an array/object dump. Capped. */
internal fun JSONObject.optStringValue(key: String, maxLength: Int = 200): String =
    (opt(key) as? String)?.trim()?.take(maxLength).orEmpty()

/** Names the Hermes profile a request is for; a blank one is left out, which means the server's own. */
internal fun JSONObject.putProfile(profile: String): JSONObject =
    if (profile.isBlank()) this else put("profile", profile)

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
    val message = error.optStringValue("message")
    val code = error.optInt("code", 0)
    return when {
        message.isNotEmpty() -> message
        code != 0 -> "$fallback (code $code)"
        else -> fallback
    }
}

/** [extractRpcError] for a request made for [profile], with a readable message when that is not available. */
internal fun extractTurnError(frame: JSONObject, profile: String, fallback: String): String =
    if (profile.isNotBlank() && isProfileMismatch(frame)) {
        "Agent '$profile' is not available on this server"
    } else {
        extractRpcError(frame, fallback)
    }

/** Whether the gateway refused a request's parameters, as an older one does for a field it does not know. */
internal fun isInvalidParams(frame: JSONObject): Boolean = isRefusal(frame, "invalid_params")

/** Whether the gateway does not serve the Hermes profile that the request named (e.g. a deleted one). */
internal fun isProfileMismatch(frame: JSONObject): Boolean = isRefusal(frame, "profile_mismatch")

/** Whether the canonical gateway refused a request (code 4001) for [expected]. */
private fun isRefusal(frame: JSONObject, expected: String): Boolean {
    val error = frame.optJSONObject("error") ?: return false
    if (error.optInt("code", 0) != 4001) return false
    val reason = error.optJSONObject("data")?.optNonNullString("reason").orEmpty()
    return reason.ifEmpty { error.optNonNullString("message") } == expected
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
