package com.example.smart_assistant_android

import android.content.Context
import android.provider.Settings
import java.util.UUID

/**
 * Stable identifiers used by wake arbitration and client identity.
 */
object DeviceIdentity {
    private const val PREFS_NAME = "assistant_identity"
    private const val KEY_DEVICE_ID = "device_id"

    fun homeId(): String = AssistantConfig.WAKE_HOME_ID

    fun deviceId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) {
            return existing
        }

        val androidId = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty()

        val generated = if (androidId.isNotBlank()) {
            "android-$androidId"
        } else {
            "android-${UUID.randomUUID()}"
        }

        prefs.edit().putString(KEY_DEVICE_ID, generated).apply()
        return generated
    }
}
