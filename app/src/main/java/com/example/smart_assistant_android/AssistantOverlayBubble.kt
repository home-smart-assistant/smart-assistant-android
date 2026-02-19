package com.example.smart_assistant_android

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView

/**
 * 简单对话球浮层（悬浮窗）。
 */
class AssistantOverlayBubble(private val context: Context) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var bubbleView: View? = null

    private val hideRunnable = Runnable {
        removeBubbleInternal()
    }

    fun show(message: String, durationMs: Long = 2_200L): Boolean {
        if (!Settings.canDrawOverlays(appContext)) {
            return false
        }

        mainHandler.post {
            removeBubbleInternal()

            val textView = TextView(appContext).apply {
                text = message
                setTextColor(0xFFFFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(18).toFloat()
                    setColor(0xCC222222.toInt())
                }
            }

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = dp(16)
                y = dp(120)
            }

            windowManager.addView(textView, params)
            bubbleView = textView

            mainHandler.removeCallbacks(hideRunnable)
            mainHandler.postDelayed(hideRunnable, durationMs)
        }

        return true
    }

    fun release() {
        mainHandler.removeCallbacks(hideRunnable)
        mainHandler.post {
            removeBubbleInternal()
        }
    }

    private fun removeBubbleInternal() {
        val view = bubbleView ?: return
        try {
            windowManager.removeView(view)
        } catch (_: Exception) {
        }
        bubbleView = null
    }

    private fun dp(value: Int): Int {
        val density = appContext.resources.displayMetrics.density
        return (value * density).toInt()
    }
}
