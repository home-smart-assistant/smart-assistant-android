package com.example.smart_assistant_android

import android.content.Context
import android.content.pm.ApplicationInfo

/**
 * 应用运行模式配置。
 * Debug 默认 UI 模式，Release 默认全后台模式。
 */
object AppModePreferences {
    private const val PREFS_NAME = "assistant_mode_prefs"
    private const val KEY_BACKGROUND_MODE = "background_mode_enabled"
    private const val KEY_BACKGROUND_ASSISTANT_RUNNING = "background_assistant_running"

    fun isBackgroundModeEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val isDebuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val defaultValue = !isDebuggable

        if (!prefs.contains(KEY_BACKGROUND_MODE)) {
            return defaultValue
        }
        return prefs.getBoolean(KEY_BACKGROUND_MODE, defaultValue)
    }

    fun setBackgroundModeEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_BACKGROUND_MODE, enabled)
            .apply()
    }

    fun isBackgroundAssistantRunningEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY_BACKGROUND_ASSISTANT_RUNNING)) {
            return isBackgroundModeEnabled(context)
        }
        return prefs.getBoolean(KEY_BACKGROUND_ASSISTANT_RUNNING, false)
    }

    fun setBackgroundAssistantRunningEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_BACKGROUND_ASSISTANT_RUNNING, enabled)
            .apply()
    }
}
