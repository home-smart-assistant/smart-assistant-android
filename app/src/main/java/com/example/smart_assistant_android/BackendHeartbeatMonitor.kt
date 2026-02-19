package com.example.smart_assistant_android

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 后台心跳：周期探测服务器可达性，并缓存最近状态。
 */
class BackendHeartbeatMonitor(
    private val serverApi: ServerApi,
    private val intervalMs: Long = AssistantConfig.SERVER_HEARTBEAT_INTERVAL_MS,
    private val timeoutMs: Int = AssistantConfig.SERVER_HEARTBEAT_TIMEOUT_MS,
    private val onStatusChanged: ((Boolean) -> Unit)? = null
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val lock = Any()

    @Volatile
    private var started = false

    private var hasSnapshot = false
    private var reachable = false
    private var lastCheckedAtElapsedMs: Long = 0L

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            if (!started) return
            probeInternal(callback = null)
            mainHandler.postDelayed(this, intervalMs)
        }
    }

    fun start() {
        if (started) return
        started = true
        mainHandler.removeCallbacks(heartbeatRunnable)
        mainHandler.post(heartbeatRunnable)
    }

    fun stop() {
        started = false
        mainHandler.removeCallbacks(heartbeatRunnable)
    }

    fun release() {
        stop()
        ioExecutor.shutdownNow()
    }

    fun getReachableIfFresh(maxAgeMs: Long = AssistantConfig.SERVER_HEARTBEAT_STALE_MS): Boolean? {
        synchronized(lock) {
            if (!hasSnapshot) return null
            val age = SystemClock.elapsedRealtime() - lastCheckedAtElapsedMs
            if (age > maxAgeMs) return null
            return reachable
        }
    }

    fun probeNow(callback: ((Boolean) -> Unit)? = null) {
        probeInternal(callback)
    }

    private fun probeInternal(callback: ((Boolean) -> Unit)?) {
        ioExecutor.execute {
            val ok = try {
                serverApi.canCommunicate(timeoutMs = timeoutMs)
            } catch (e: Exception) {
                Log.w(TAG, "Heartbeat probe failed", e)
                false
            }

            val changed: Boolean
            synchronized(lock) {
                changed = !hasSnapshot || reachable != ok
                reachable = ok
                hasSnapshot = true
                lastCheckedAtElapsedMs = SystemClock.elapsedRealtime()
            }

            if (changed) {
                onStatusChanged?.let { listener ->
                    mainHandler.post { listener.invoke(ok) }
                }
            }

            callback?.let { cb ->
                mainHandler.post { cb.invoke(ok) }
            }
        }
    }

    companion object {
        private const val TAG = "HeartbeatMonitor"
    }
}
