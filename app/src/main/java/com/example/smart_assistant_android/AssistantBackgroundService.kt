package com.example.smart_assistant_android

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class AssistantBackgroundService : Service() {
    private lateinit var recorder: Recorder
    private lateinit var player: Player
    private lateinit var tts: TTS
    private lateinit var wakeWord: WakeWord
    private lateinit var serverApi: ServerApi
    private lateinit var heartbeatMonitor: BackendHeartbeatMonitor

    private var homeAssistantClient: HomeAssistantClient? = null
    private var overlayBubble: AssistantOverlayBubble? = null

    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var isAssistantRunning = false
    private var isProcessingTurn = false
    private var activeRecordingFile: File? = null
    private var currentSessionId: String? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        initializeModules()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == null) {
            if (!shouldKeepAlive()) {
                stopSelf()
                return START_NOT_STICKY
            }
            AssistantKeepAliveReceiver.cancelScheduledRestart(this)
            startAssistantInternal()
            return START_STICKY
        }

        when (action) {
            ACTION_START -> {
                AppModePreferences.setBackgroundAssistantRunningEnabled(this, true)
                AssistantKeepAliveReceiver.cancelScheduledRestart(this)
                startAssistantInternal()
            }

            ACTION_STOP -> {
                AppModePreferences.setBackgroundAssistantRunningEnabled(this, false)
                AssistantKeepAliveReceiver.cancelScheduledRestart(this)
                stopServiceInternal(removeNotification = true)
            }
        }

        return if (shouldKeepAlive()) START_STICKY else START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (shouldKeepAlive()) {
            scheduleKeepAliveRestart("task_removed")
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun initializeModules() {
        recorder = Recorder(this)
        player = Player()

        tts = TTS(this)
        tts.initialize()

        val keywords = WakeWordPreferences.loadKeywords(this)
        wakeWord = WakeWord(
            context = this,
            keywords = keywords,
            onWake = { onWakeDetected() },
            onStatus = { message -> Log.i(TAG, message) }
        )

        serverApi = ServerApi(
            baseUrl = AssistantConfig.SERVER_BASE_URL,
            turnPath = AssistantConfig.ASSISTANT_TURN_PATH
        )
        heartbeatMonitor = BackendHeartbeatMonitor(
            serverApi = serverApi,
            onStatusChanged = { reachable ->
                Log.i(TAG, if (reachable) "心跳: 服务器在线" else "心跳: 服务器离线")
            }
        )

        if (AssistantConfig.HOME_ASSISTANT_ENABLED && AssistantConfig.HOME_ASSISTANT_TOKEN.isNotBlank()) {
            homeAssistantClient = HomeAssistantClient(
                baseUrl = AssistantConfig.HOME_ASSISTANT_BASE_URL,
                accessToken = AssistantConfig.HOME_ASSISTANT_TOKEN
            )
        }

        overlayBubble = AssistantOverlayBubble(this)
    }

    private fun startAssistantInternal() {
        if (!hasRecordPermission()) {
            Log.e(TAG, "Missing RECORD_AUDIO permission, cannot start background assistant")
            AppModePreferences.setBackgroundAssistantRunningEnabled(this, false)
            stopServiceInternal(removeNotification = true)
            return
        }

        startForeground(NOTIFICATION_ID, buildNotification(getString(R.string.notification_text_listening)))

        if (isAssistantRunning) {
            updateNotification(getString(R.string.notification_text_listening))
            isRunning = true
            return
        }

        isRunning = true
        isAssistantRunning = true
        isProcessingTurn = false
        heartbeatMonitor.start()

        startWakeListening()
        Log.i(TAG, "Background assistant started")
    }

    private fun startWakeListening() {
        val started = wakeWord.startListening()
        if (started) {
            updateNotification(getString(R.string.notification_text_listening))
        } else {
            updateNotification(getString(R.string.notification_text_wake_failed))
        }
    }

    private fun onWakeDetected() {
        mainHandler.post {
            if (!isAssistantRunning || isProcessingTurn) return@post

            isProcessingTurn = true
            wakeWord.stopListening()
            updateNotification(getString(R.string.notification_text_processing))

            overlayBubble?.show(AssistantConfig.BACKGROUND_WAKE_ACK_TEXT)
            speakWakeAckThenBeginTurn()
        }
    }

    private fun speakWakeAckThenBeginTurn() {
        val consumed = AtomicBoolean(false)
        val runOnce = {
            if (consumed.compareAndSet(false, true)) {
                announceConnectivityThenContinue()
            }
        }

        tts.speak(
            text = AssistantConfig.BACKGROUND_WAKE_ACK_TEXT,
            queueMode = TextToSpeech.QUEUE_FLUSH,
            onDone = runOnce
        )

        mainHandler.postDelayed(runOnce, AssistantConfig.BACKGROUND_WAKE_ACK_DELAY_MS)
    }

    private fun announceConnectivityThenContinue() {
        val cached = heartbeatMonitor.getReachableIfFresh()
        if (cached != null) {
            speakConnectivityStatusAndContinue(cached)
            return
        }

        heartbeatMonitor.probeNow { reachable ->
            mainHandler.post {
                if (!isAssistantRunning || !isProcessingTurn) return@post
                speakConnectivityStatusAndContinue(reachable)
            }
        }
    }

    private fun speakConnectivityStatusAndContinue(reachable: Boolean) {
        val text = if (reachable) {
            AssistantConfig.BACKGROUND_NETWORK_OK_TEXT
        } else {
            AssistantConfig.BACKGROUND_NETWORK_FAIL_TEXT
        }

        val consumed = AtomicBoolean(false)
        val runOnce = {
            if (consumed.compareAndSet(false, true)) {
                if (isAssistantRunning && isProcessingTurn) {
                    if (reachable) {
                        startOnlineTurn()
                    } else {
                        finishTurn(resumeWake = true)
                    }
                }
            }
        }

        tts.speak(
            text = text,
            queueMode = TextToSpeech.QUEUE_FLUSH,
            onDone = runOnce
        )

        mainHandler.postDelayed(
            runOnce,
            estimateSpeechDelay(text, 1_000L, 6_000L)
        )
    }

    private fun startOnlineTurn() {
        val outputFile = File(cacheDir, "bg_assistant_turn_${System.currentTimeMillis()}.m4a")
        activeRecordingFile = outputFile

        val started = recorder.startRecording(outputFile.absolutePath)
        if (!started) {
            finishTurn(resumeWake = true)
            return
        }

        mainHandler.postDelayed(
            { finishRecordingAndSend() },
            AssistantConfig.RECORD_DURATION_MS
        )
    }

    private fun finishRecordingAndSend() {
        val recordedPath = recorder.stopRecording()
        val recordedFile = when {
            !recordedPath.isNullOrBlank() -> File(recordedPath)
            activeRecordingFile != null -> activeRecordingFile
            else -> null
        }
        activeRecordingFile = null

        if (recordedFile == null || !recordedFile.exists()) {
            finishTurn(resumeWake = true)
            return
        }

        ioExecutor.execute {
            val reply = serverApi.sendAudioTurn(recordedFile, currentSessionId)
            safeDelete(recordedFile)

            if (!isAssistantRunning || !isProcessingTurn) {
                return@execute
            }

            if (reply == null) {
                mainHandler.post {
                    speakNetworkFailureAndResume()
                }
                return@execute
            }

            currentSessionId = reply.sessionId ?: currentSessionId
            handleHomeAssistantCall(reply.homeAssistantCall)

            mainHandler.post {
                if (!isAssistantRunning || !isProcessingTurn) return@post

                val text = reply.replyText ?: getString(R.string.default_reply)
                playReply(reply, text)
            }
        }
    }

    private fun speakNetworkFailureAndResume() {
        updateNotification(getString(R.string.notification_text_network_failed))

        val consumed = AtomicBoolean(false)
        val runOnce = {
            if (consumed.compareAndSet(false, true)) {
                finishTurn(resumeWake = true)
            }
        }

        tts.speak(
            text = AssistantConfig.BACKGROUND_NETWORK_FAIL_TEXT,
            queueMode = TextToSpeech.QUEUE_FLUSH,
            onDone = runOnce
        )

        mainHandler.postDelayed(
            runOnce,
            estimateSpeechDelay(AssistantConfig.BACKGROUND_NETWORK_FAIL_TEXT, 1_600L, 6_000L)
        )
    }

    private fun playReply(reply: AssistantReply, text: String) {
        val audioUrl = reply.replyAudioUrl
        if (!audioUrl.isNullOrBlank()) {
            player.play(audioUrl) {
                mainHandler.post {
                    finishTurn(resumeWake = true)
                }
            }
            return
        }

        val consumed = AtomicBoolean(false)
        val runOnce = {
            if (consumed.compareAndSet(false, true)) {
                finishTurn(resumeWake = true)
            }
        }

        tts.speak(
            text = text,
            queueMode = TextToSpeech.QUEUE_FLUSH,
            onDone = runOnce
        )

        mainHandler.postDelayed(
            runOnce,
            estimateSpeechDelay(text, 1_200L, 10_000L)
        )
    }

    private fun finishTurn(resumeWake: Boolean) {
        isProcessingTurn = false
        updateNotification(getString(R.string.notification_text_listening))

        if (resumeWake && isAssistantRunning) {
            mainHandler.postDelayed(
                {
                    if (isAssistantRunning && !isProcessingTurn) {
                        startWakeListening()
                    }
                },
                AssistantConfig.WAKE_RESTART_DELAY_MS
            )
        }
    }

    private fun handleHomeAssistantCall(call: HomeAssistantServiceCall?) {
        if (call == null) return

        val client = homeAssistantClient ?: return
        val success = client.callService(call)
        Log.d(TAG, "Home Assistant call result: $success")
    }

    private fun stopServiceInternal(removeNotification: Boolean) {
        isAssistantRunning = false
        isProcessingTurn = false
        isRunning = false

        mainHandler.removeCallbacksAndMessages(null)

        try {
            wakeWord.stopListening()
        } catch (_: Exception) {
        }

        recorder.cancelRecording()
        player.stop()
        tts.stop()
        heartbeatMonitor.stop()

        activeRecordingFile?.let { safeDelete(it) }
        activeRecordingFile = null

        if (removeNotification) {
            stopForegroundCompat()
        }

        stopSelf()
        Log.i(TAG, "Background assistant stopped")
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun hasRecordPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun estimateSpeechDelay(text: String, min: Long, max: Long): Long {
        return (text.length * 180L).coerceIn(min, max)
    }

    private fun safeDelete(file: File) {
        try {
            if (file.exists()) {
                file.delete()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to delete temp file: ${file.absolutePath}", e)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(contentText: String): android.app.Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_KEEP_UI_VISIBLE, true)
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            1001,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(contentText)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun updateNotification(contentText: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(contentText))
    }

    private fun shouldKeepAlive(): Boolean {
        return AppModePreferences.isBackgroundModeEnabled(this) &&
            AppModePreferences.isBackgroundAssistantRunningEnabled(this)
    }

    private fun scheduleKeepAliveRestart(reason: String) {
        AssistantKeepAliveReceiver.scheduleRestart(this, reason)
        Log.w(TAG, "Scheduling background assistant restart, reason=$reason")
    }

    override fun onDestroy() {
        val keepAlive = shouldKeepAlive()

        isRunning = false
        isAssistantRunning = false
        isProcessingTurn = false

        mainHandler.removeCallbacksAndMessages(null)

        try {
            wakeWord.release()
        } catch (_: Exception) {
        }
        tts.release()
        heartbeatMonitor.release()
        player.stop()
        recorder.cancelRecording()
        overlayBubble?.release()
        ioExecutor.shutdownNow()

        if (keepAlive) {
            scheduleKeepAliveRestart("service_destroyed")
        }

        super.onDestroy()
    }

    companion object {
        private const val TAG = "AssistantBgService"
        private const val CHANNEL_ID = "assistant_background_channel"
        private const val NOTIFICATION_ID = 10001

        private const val ACTION_START = "com.example.smart_assistant_android.action.START_BG_ASSISTANT"
        private const val ACTION_STOP = "com.example.smart_assistant_android.action.STOP_BG_ASSISTANT"

        @Volatile
        private var isRunning: Boolean = false

        fun isRunning(): Boolean = isRunning

        fun start(context: Context) {
            val appContext = context.applicationContext
            AppModePreferences.setBackgroundAssistantRunningEnabled(appContext, true)
            AssistantKeepAliveReceiver.cancelScheduledRestart(appContext)

            val intent = Intent(appContext, AssistantBackgroundService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(appContext, intent)
        }

        fun stop(context: Context) {
            val appContext = context.applicationContext
            AppModePreferences.setBackgroundAssistantRunningEnabled(appContext, false)
            AssistantKeepAliveReceiver.cancelScheduledRestart(appContext)

            val intent = Intent(appContext, AssistantBackgroundService::class.java).apply {
                action = ACTION_STOP
            }
            appContext.startService(intent)
        }

        fun restart(context: Context) {
            stop(context)
            Handler(Looper.getMainLooper()).postDelayed({
                start(context)
            }, 350L)
        }
    }
}


