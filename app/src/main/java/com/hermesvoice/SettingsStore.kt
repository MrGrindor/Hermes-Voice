package com.hermesvoice

import android.content.Context
import android.content.SharedPreferences
import java.net.URI

/**
 * Pure URL normalization and WebSocket derivation helpers (no Android framework types).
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
            throw IllegalArgumentException("Invalid server URL: $raw")
        }
        val normalized = "$scheme://$rest"
        val uri = try {
            URI(normalized)
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid server URL: $raw", e)
        }
        if (uri.host.isNullOrBlank()) {
            throw IllegalArgumentException("Server URL must include a valid host")
        }
        if (uri.port < -1 || uri.port > 65535) {
            throw IllegalArgumentException("Invalid port in server URL")
        }
        return normalized
    }

    fun toWebSocketBaseUrl(baseUrl: String): String {
        val normalized = normalizeBaseUrl(baseUrl)
        return when {
            normalized.startsWith("https://") -> "wss://" + normalized.removePrefix("https://")
            normalized.startsWith("http://") -> "ws://" + normalized.removePrefix("http://")
            else -> throw IllegalArgumentException("Unsupported URL scheme: $normalized")
        }
    }
}

class SettingsStore(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var baseUrl: String
        get() = prefs.getString(KEY_BASE_URL, "") ?: ""
        set(value) {
            val cleaned = value.trim().trimEnd('/')
            prefs.edit().putString(KEY_BASE_URL, cleaned).apply()
        }

    var username: String
        get() = prefs.getString(KEY_USERNAME, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_USERNAME, value).apply()
        }

    var password: String
        get() = prefs.getString(KEY_PASSWORD, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_PASSWORD, value).apply()
        }

    var speakReplies: Boolean
        get() = prefs.getBoolean(KEY_SPEAK_REPLIES, true)
        set(value) {
            prefs.edit().putBoolean(KEY_SPEAK_REPLIES, value).apply()
        }

    var autoListen: Boolean
        get() = prefs.getBoolean(KEY_AUTO_LISTEN, true)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_LISTEN, value).apply()
        }

    var cookies: String
        get() = prefs.getString(KEY_COOKIES, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_COOKIES, value).apply()
        }

    var sessionId: String
        get() = prefs.getString(KEY_SESSION_ID, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_SESSION_ID, value).apply()
        }

    var remindersJson: String
        get() = prefs.getString(KEY_REMINDERS, "[]") ?: "[]"
        set(value) {
            prefs.edit().putString(KEY_REMINDERS, value).apply()
        }

    var askedNotificationPermission: Boolean
        get() = prefs.getBoolean(KEY_ASKED_NOTIFICATIONS, false)
        set(value) {
            prefs.edit().putBoolean(KEY_ASKED_NOTIFICATIONS, value).apply()
        }

    val isConfigured: Boolean
        get() = baseUrl.isNotBlank()

    fun clearSession() {
        sessionId = ""
    }

    fun clearCookies() {
        cookies = ""
    }

    fun normalizedBaseUrl(): String = ServerUrl.normalizeBaseUrl(baseUrl)

    fun webSocketBaseUrl(): String = ServerUrl.toWebSocketBaseUrl(baseUrl)

    companion object {
        const val PREFS_NAME = "hermes_voice"
        const val KEY_BASE_URL = "base_url"
        const val KEY_USERNAME = "username"
        const val KEY_PASSWORD = "password"
        const val KEY_SPEAK_REPLIES = "speak_replies"
        const val KEY_AUTO_LISTEN = "auto_listen"
        const val KEY_COOKIES = "cookies"
        const val KEY_SESSION_ID = "session_id"
        const val KEY_REMINDERS = "reminders"
        private const val KEY_ASKED_NOTIFICATIONS = "asked_notifications"
    }
}
