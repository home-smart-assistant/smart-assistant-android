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
    private var currentWakeToken: String? = null
    private var currentWakeKeywords: List<String> = AssistantConfig.WAKE_KEYWORDS
    private var currentServerBaseUrl: String = AssistantConfig.SERVER_BASE_URL
    private var isConversationModeActive = false
    private var lastConversationActivityAt = 0L
    private val conversationIdleTimeoutRunnable = Runnable { onConversationIdleTimeout() }
    private lateinit var deviceId: String
    private val homeId: String = DeviceIdentity.homeId()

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

        deviceId = DeviceIdentity.deviceId(this)
        val storedKeywords = WakeWordPreferences.loadKeywords(this)
        currentWakeKeywords = normalizeWakeKeywordsForRuntime(storedKeywords, source = "启动校验")
        if (currentWakeKeywords != storedKeywords) {
            WakeWordPreferences.saveKeywords(this, currentWakeKeywords)
        }
        wakeWord = createWakeWord(currentWakeKeywords)

        currentServerBaseUrl = ServerEndpointPreferences.loadBaseUrl(this)
        serverApi = ServerApi(
            baseUrl = currentServerBaseUrl,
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
        val catalogSize = WakeWordKeywordCatalog.listAllKeywords(this).size
        Log.i(TAG, if (catalogSize > 0) "Offline wake catalog size=$catalogSize" else "Offline wake catalog unavailable")
        Log.i(TAG, "Initialized background assistant homeId=$homeId deviceId=$deviceId serverBaseUrl=$currentServerBaseUrl")
    }

    private fun createWakeWord(keywords: List<String>): WakeWord {
        return WakeWord(
            context = this,
            keywords = keywords,
            onWake = { onWakeDetected() },
            onStatus = { message -> Log.i(TAG, message) }
        )
    }

    private fun enterConversationMode() {
        if (!isConversationModeActive) {
            isConversationModeActive = true
            Log.i(TAG, "进入对话模式")
        }
        markConversationActivity()
    }

    private fun markConversationActivity() {
        if (!isConversationModeActive) return
        lastConversationActivityAt = System.currentTimeMillis()
        scheduleConversationIdleTimeout()
    }

    private fun scheduleConversationIdleTimeout() {
        mainHandler.removeCallbacks(conversationIdleTimeoutRunnable)
        if (!isConversationModeActive || !isAssistantRunning) return
        mainHandler.postDelayed(conversationIdleTimeoutRunnable, AssistantConfig.CONVERSATION_IDLE_TIMEOUT_MS)
    }

    private fun onConversationIdleTimeout() {
        if (!isConversationModeActive || !isAssistantRunning) return

        if (isProcessingTurn) {
            scheduleConversationIdleTimeout()
            return
        }

        val idleMs = System.currentTimeMillis() - lastConversationActivityAt
        if (idleMs < AssistantConfig.CONVERSATION_IDLE_TIMEOUT_MS) {
            val remain = AssistantConfig.CONVERSATION_IDLE_TIMEOUT_MS - idleMs
            mainHandler.postDelayed(conversationIdleTimeoutRunnable, remain)
            return
        }

        speakConversationIdleExitThenResume()
    }

    private fun exitConversationMode(logMessage: String? = null) {
        mainHandler.removeCallbacks(conversationIdleTimeoutRunnable)
        if (!isConversationModeActive && currentSessionId == null) return

        isConversationModeActive = false
        lastConversationActivityAt = 0L
        currentSessionId = null
        if (!logMessage.isNullOrBlank()) {
            Log.i(TAG, logMessage)
        }
    }

    private fun speakConversationIdleExitThenResume() {
        if (!isAssistantRunning || isProcessingTurn) return

        isProcessingTurn = true
        wakeWord.stopListening()
        updateNotification(getString(R.string.notification_text_processing))
        val text = AssistantConfig.CONVERSATION_IDLE_EXIT_TEXT
        val consumed = AtomicBoolean(false)
        val runOnce = {
            if (consumed.compareAndSet(false, true) && isAssistantRunning) {
                exitConversationMode("超过30秒没有对话，已退出对话模式")
                finishTurn(resumeWake = true)
            }
        }

        tts.speak(
            text = text,
            queueMode = TextToSpeech.QUEUE_FLUSH,
            onDone = runOnce
        )
        mainHandler.postDelayed(runOnce, estimateSpeechDelay(text, 900L, 4_000L))
    }

    private fun applyWakeKeywords(keywords: List<String>) {
        val normalized = normalizeWakeKeywordsForRuntime(keywords, source = "应用配置")
        WakeWordPreferences.saveKeywords(this, normalized)
        currentWakeKeywords = normalized
        wakeWord.release()
        wakeWord = createWakeWord(currentWakeKeywords)

        if (isAssistantRunning && !isProcessingTurn) {
            startWakeListening()
        }
    }

    private fun normalizeWakeKeywordsForRuntime(raw: List<String>, source: String): List<String> {
        val validation = WakeWordKeywordCatalog.validate(this, raw)
        if (!validation.catalogLoaded) {
            Log.w(TAG, "$source: wake catalog unavailable, keep local keywords")
            return raw
        }

        if (validation.unsupportedKeywords.isNotEmpty()) {
            Log.w(TAG, "$source: dropped unsupported keywords=${validation.unsupportedKeywords.joinToString("/")}")
        }

        if (validation.supportedKeywords.isNotEmpty()) {
            return validation.supportedKeywords
        }

        val fallback = WakeWordKeywordCatalog.chooseFallbackKeywords(this, AssistantConfig.WAKE_KEYWORDS)
        if (fallback.isNotEmpty()) {
            Log.w(TAG, "$source: fallback to default keywords=${fallback.joinToString("/")}")
            return fallback
        }

        Log.w(TAG, "$source: no usable wake keywords available")
        return raw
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

            if (!AssistantConfig.WAKE_ARBITRATION_ENABLED) {
                prepareWakeTurn()
                return@post
            }
            claimWakeThenBeginTurn()
        }
    }

    private fun claimWakeThenBeginTurn() {
        isProcessingTurn = true
        wakeWord.stopListening()
        updateNotification("正在仲裁设备响应权...")

        ioExecutor.execute {
            val claim = serverApi.claimWake(
                homeId = homeId,
                deviceId = deviceId,
                timeoutMs = AssistantConfig.WAKE_ARBITRATION_TIMEOUT_MS
            )
            mainHandler.post {
                if (!isAssistantRunning) return@post

                if (claim?.granted == true && !claim.wakeToken.isNullOrBlank()) {
                    currentWakeToken = claim.wakeToken
                    prepareWakeTurn(prepared = true)
                    return@post
                }

                currentWakeToken = null
                val shouldFallbackLocal = shouldFallbackToLocal(claim)
                Log.i(
                    TAG,
                    "Wake fallback decision: claimNull=${claim == null}, enabled=${AssistantConfig.WAKE_LOCAL_FALLBACK_ON_ARBITRATION_FAILURE}, primaryOnly=${AssistantConfig.WAKE_LOCAL_FALLBACK_PRIMARY_DEVICE_ONLY}, deviceId=$deviceId, primaryDeviceId=${AssistantConfig.WAKE_LOCAL_FALLBACK_PRIMARY_DEVICE_ID}, apply=$shouldFallbackLocal"
                )
                if (shouldFallbackLocal) {
                    Log.w(TAG, "Arbitration unavailable/timeout, primary-device local fallback enabled")
                    prepareWakeTurn(prepared = true)
                    return@post
                }

                Log.i(TAG, "Wake arbitration denied owner=${claim?.ownerDeviceId} reason=${claim?.reason}")
                exitConversationMode()
                finishTurn(resumeWake = true)
            }
        }
    }

    private fun shouldFallbackToLocal(claim: WakeClaimResult?): Boolean {
        if (!AssistantConfig.WAKE_LOCAL_FALLBACK_ON_ARBITRATION_FAILURE) {
            return false
        }
        if (claim != null) {
            return false
        }
        if (!AssistantConfig.WAKE_LOCAL_FALLBACK_PRIMARY_DEVICE_ONLY) {
            return true
        }

        val primaryDeviceId = AssistantConfig.WAKE_LOCAL_FALLBACK_PRIMARY_DEVICE_ID.trim()
        if (primaryDeviceId.isBlank()) {
            return false
        }

        return deviceId == primaryDeviceId
    }

    private fun prepareWakeTurn(prepared: Boolean = false) {
        if (!prepared) {
            isProcessingTurn = true
            wakeWord.stopListening()
        }

        updateNotification(getString(R.string.notification_text_processing))
        overlayBubble?.show(AssistantConfig.BACKGROUND_WAKE_ACK_TEXT)
        speakWakeAckThenBeginTurn()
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
                        enterConversationMode()
                        startOnlineTurn()
                    } else {
                        exitConversationMode()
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
        markConversationActivity()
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
            val reply = serverApi.sendAudioTurn(
                audioFile = recordedFile,
                sessionId = currentSessionId,
                homeId = homeId,
                deviceId = deviceId,
                wakeToken = currentWakeToken
            )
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
            markConversationActivity()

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
        releaseWakeOwnershipAsync()
        updateNotification(getString(R.string.notification_text_listening))
        if (isConversationModeActive) {
            scheduleConversationIdleTimeout()
        }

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

    private fun releaseWakeOwnershipAsync() {
        val token = currentWakeToken ?: return
        currentWakeToken = null

        ioExecutor.execute {
            val released = serverApi.releaseWake(homeId, deviceId, token)
            if (!released) {
                Log.w(TAG, "Failed to release wake token")
            }
        }
    }

    private fun handleHomeAssistantCall(call: HomeAssistantServiceCall?) {
        if (call == null) return

        val client = homeAssistantClient ?: return
        val success = client.callService(call)
        Log.d(TAG, "Home Assistant call result: $success")
    }

    private fun stopServiceInternal(removeNotification: Boolean) {
        exitConversationMode()
        releaseWakeOwnershipAsync()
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

        exitConversationMode()
        isRunning = false
        isAssistantRunning = false
        isProcessingTurn = false
        releaseWakeOwnershipAsync()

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


