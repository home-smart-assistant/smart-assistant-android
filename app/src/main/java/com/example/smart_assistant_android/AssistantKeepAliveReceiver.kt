package com.example.smart_assistant_android

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log

class AssistantKeepAliveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val appContext = context.applicationContext

        when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            ACTION_RESTART_BACKGROUND_ASSISTANT -> {
                if (!shouldAutoStart(appContext)) {
                    Log.i(TAG, "Skip background assistant auto start, action=$action")
                    return
                }

                Log.i(TAG, "Auto starting background assistant, action=$action")
                AssistantBackgroundService.start(appContext)
            }
        }
    }

    companion object {
        private const val TAG = "AssistantKeepAlive"
        private const val REQUEST_CODE_RESTART = 23021
        private const val RESTART_DELAY_MS = 1_500L

        const val ACTION_RESTART_BACKGROUND_ASSISTANT =
            "com.example.smart_assistant_android.action.RESTART_BG_ASSISTANT"
        private const val EXTRA_REASON = "restart_reason"

        fun scheduleRestart(context: Context, reason: String) {
            val appContext = context.applicationContext
            if (!shouldAutoStart(appContext)) {
                return
            }

            val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(appContext, AssistantKeepAliveReceiver::class.java).apply {
                action = ACTION_RESTART_BACKGROUND_ASSISTANT
                putExtra(EXTRA_REASON, reason)
            }

            val pendingIntent = PendingIntent.getBroadcast(
                appContext,
                REQUEST_CODE_RESTART,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val triggerAt = SystemClock.elapsedRealtime() + RESTART_DELAY_MS
            alarmManager.setExactAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                triggerAt,
                pendingIntent
            )

            Log.w(TAG, "Scheduled service restart, reason=$reason")
        }

        fun cancelScheduledRestart(context: Context) {
            val appContext = context.applicationContext
            val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(appContext, AssistantKeepAliveReceiver::class.java).apply {
                action = ACTION_RESTART_BACKGROUND_ASSISTANT
            }

            val pendingIntent = PendingIntent.getBroadcast(
                appContext,
                REQUEST_CODE_RESTART,
                intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )

            if (pendingIntent != null) {
                alarmManager.cancel(pendingIntent)
                pendingIntent.cancel()
                Log.i(TAG, "Cancelled scheduled restart")
            }
        }

        private fun shouldAutoStart(context: Context): Boolean {
            return AppModePreferences.isBackgroundModeEnabled(context) &&
                AppModePreferences.isBackgroundAssistantRunningEnabled(context)
        }
    }
}
