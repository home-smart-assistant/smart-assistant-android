package com.example.smart_assistant_android

import android.content.Context

/**
 * 唤醒词本地配置。
 */
object WakeWordPreferences {
    private const val PREFS_NAME = "wake_word_prefs"
    private const val KEY_KEYWORDS = "keywords"

    fun loadKeywords(context: Context): List<String> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_KEYWORDS, null)

        if (raw.isNullOrBlank()) {
            return AssistantConfig.WAKE_KEYWORDS
        }

        val parsed = raw
            .split("/", "\n", "，", ",")
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()

        return if (parsed.isEmpty()) AssistantConfig.WAKE_KEYWORDS else parsed
    }

    fun saveKeywords(context: Context, keywords: List<String>) {
        val normalized = keywords
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()

        val content = normalized.joinToString("/")
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_KEYWORDS, content)
            .apply()
    }
}
