package com.example.smart_assistant_android

import android.content.Context
import java.net.URL
import java.util.Locale

/**
 * Persisted server endpoint for Android -> gateway communication.
 */
object ServerEndpointPreferences {
    private const val PREFS_NAME = "server_endpoint_prefs"
    private const val KEY_BASE_URL = "assistant_server_base_url"

    fun loadBaseUrl(context: Context): String {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_BASE_URL, null)
        return normalizeBaseUrl(raw) ?: defaultBaseUrl()
    }

    fun saveBaseUrl(context: Context, rawValue: String): String {
        val normalized = normalizeBaseUrl(rawValue) ?: defaultBaseUrl()
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_BASE_URL, normalized)
            .apply()
        return normalized
    }

    fun normalizeBaseUrl(rawValue: String?): String? {
        var value = rawValue?.trim().orEmpty()
        if (value.isBlank()) {
            return null
        }

        val hasScheme = value.startsWith("http://", ignoreCase = true) ||
            value.startsWith("https://", ignoreCase = true)
        if (!hasScheme) {
            value = "http://$value"
        }

        val parsed = runCatching { URL(value) }.getOrNull() ?: return null
        val protocol = parsed.protocol?.lowercase(Locale.US).orEmpty()
        if (protocol != "http" && protocol != "https") {
            return null
        }

        val host = parsed.host?.trim().orEmpty()
        if (host.isBlank()) {
            return null
        }

        val port = if (parsed.port > 0) ":${parsed.port}" else ""
        return "$protocol://$host$port"
    }

    private fun defaultBaseUrl(): String {
        return normalizeBaseUrl(AssistantConfig.SERVER_BASE_URL)
            ?: AssistantConfig.SERVER_BASE_URL.trimEnd('/')
    }
}
