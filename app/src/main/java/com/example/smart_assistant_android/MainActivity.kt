package com.example.smart_assistant_android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {
    private lateinit var statusText: TextView
    private lateinit var logText: TextView
    private lateinit var toggleButton: Button
    private lateinit var manualButton: Button
    private lateinit var ttsTestButton: Button
    private lateinit var setWakeWordButton: Button
    private lateinit var backgroundModeSwitch: SwitchCompat

    private lateinit var recorder: Recorder
    private lateinit var player: Player
    private lateinit var tts: TTS
    private lateinit var wakeWord: WakeWord
    private lateinit var serverApi: ServerApi
    private lateinit var heartbeatMonitor: BackendHeartbeatMonitor
    private lateinit var offlineSpeechRecognizer: OfflineSpeechRecognizer
    private lateinit var offlineConversationEngine: OfflineConversationEngine

    private var homeAssistantClient: HomeAssistantClient? = null

    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var isAssistantRunning = false
    private var isProcessingTurn = false
    private var isBackgroundModeEnabled = false
    private var backgroundExpectedRunning: Boolean? = null
    private var activeRecordingFile: File? = null
    private var currentSessionId: String? = null
    private var currentWakeKeywords: List<String> = AssistantConfig.WAKE_KEYWORDS
    private var keepUiVisibleForThisLaunch = false
    private var hasAutoHiddenThisLaunch = false

    private val recordPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startAssistantInternal()
        } else {
            updateStatus(getString(R.string.permission_missing))
            appendLog(getString(R.string.permission_missing))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()

        keepUiVisibleForThisLaunch = intent?.getBooleanExtra(EXTRA_KEEP_UI_VISIBLE, false) == true
        hasAutoHiddenThisLaunch = false

        isBackgroundModeEnabled = AppModePreferences.isBackgroundModeEnabled(this)
        backgroundModeSwitch.isChecked = isBackgroundModeEnabled

        initializeModules()
        bindActions()
        applyRunModeUi()

        if (isBackgroundModeEnabled && AppModePreferences.isBackgroundAssistantRunningEnabled(this) && !isBackgroundAssistantRunning()) {
            ensureRecordPermissionThenStart()
        }

        appendLog("应用已启动")
        appendLog("目标设备：Android 10 (API 29)")

        maybeAutoHidePanel()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        keepUiVisibleForThisLaunch = intent?.getBooleanExtra(EXTRA_KEEP_UI_VISIBLE, false) == true
        hasAutoHiddenThisLaunch = false
        maybeAutoHidePanel()
    }

    override fun onResume() {
        super.onResume()
        if (isBackgroundModeEnabled) {
            backgroundExpectedRunning = null
        }
        applyRunModeUi()
        maybeAutoHidePanel()
    }
    private fun bindViews() {
        statusText = findViewById(R.id.tvStatus)
        logText = findViewById(R.id.tvLog)
        toggleButton = findViewById(R.id.btnToggleAssistant)
        manualButton = findViewById(R.id.btnManualTurn)
        ttsTestButton = findViewById(R.id.btnTestTts)
        setWakeWordButton = findViewById(R.id.btnSetWakeWord)
        backgroundModeSwitch = findViewById(R.id.switchBackgroundMode)
    }

    private fun initializeModules() {
        recorder = Recorder(this)
        player = Player()

        tts = TTS(this)
        tts.initialize()

        currentWakeKeywords = WakeWordPreferences.loadKeywords(this)
        wakeWord = createWakeWord(currentWakeKeywords)

        serverApi = ServerApi(
            baseUrl = AssistantConfig.SERVER_BASE_URL,
            turnPath = AssistantConfig.ASSISTANT_TURN_PATH
        )
        heartbeatMonitor = BackendHeartbeatMonitor(
            serverApi = serverApi,
            onStatusChanged = { reachable ->
                runOnUiThread {
                    if (isAssistantRunning && !isBackgroundModeEnabled) {
                        appendLog(if (reachable) "心跳: 服务器在线" else "心跳: 服务器离线")
                    }
                }
            }
        )

        offlineSpeechRecognizer = OfflineSpeechRecognizer(this)
        offlineConversationEngine = OfflineConversationEngine()

        if (AssistantConfig.HOME_ASSISTANT_ENABLED && AssistantConfig.HOME_ASSISTANT_TOKEN.isNotBlank()) {
            homeAssistantClient = HomeAssistantClient(
                baseUrl = AssistantConfig.HOME_ASSISTANT_BASE_URL,
                accessToken = AssistantConfig.HOME_ASSISTANT_TOKEN
            )
        }

        appendLog("当前唤醒词: ${currentWakeKeywords.joinToString("/")}")
        appendLog(
            if (isBackgroundModeEnabled) {
                "运行模式：全后台"
            } else {
                "运行模式：界面调试"
            }
        )
    }

    private fun bindActions() {
        backgroundModeSwitch.setOnCheckedChangeListener { _, checked ->
            if (isBackgroundModeEnabled == checked) return@setOnCheckedChangeListener

            isBackgroundModeEnabled = checked
            AppModePreferences.setBackgroundModeEnabled(this, checked)
            AppModePreferences.setBackgroundAssistantRunningEnabled(this, checked)

            if (checked) {
                appendLog("已开启全后台运行模式")
                stopAssistant()
                ensureOverlayPermissionIfNeeded()
                ensureRecordPermissionThenStart()
            } else {
                backgroundExpectedRunning = false
                AssistantBackgroundService.stop(this)
                appendLog("已关闭全后台运行模式，切换到界面调试")
                updateStatus(getString(R.string.status_idle))
            }

            applyRunModeUi()
        }

        toggleButton.setOnClickListener {
            if (isBackgroundModeEnabled) {
                if (isBackgroundAssistantRunning()) {
                    markBackgroundExpectedRunning(false)
                    AssistantBackgroundService.stop(this)
                    appendLog("后台助手已停止")
                    updateStatus(getString(R.string.status_background_stopped))
                    applyRunModeUi()
                } else {
                    markBackgroundExpectedRunning(true)
                    ensureRecordPermissionThenStart()
                }
                return@setOnClickListener
            }

            if (isAssistantRunning) {
                stopAssistant()
            } else {
                ensureRecordPermissionThenStart()
            }
        }

        manualButton.setOnClickListener {
            if (isBackgroundModeEnabled) {
                appendLog("全后台模式已启用，请通过唤醒词对话")
                return@setOnClickListener
            }

            if (!isAssistantRunning) {
                appendLog("请先启动助手")
                return@setOnClickListener
            }
            if (isProcessingTurn) {
                appendLog("当前正在处理上一轮对话")
                return@setOnClickListener
            }
            startVoiceTurn()
        }

        setWakeWordButton.setOnClickListener {
            showWakeWordDialog()
        }

        ttsTestButton.setOnClickListener {
            val text = AssistantConfig.BACKGROUND_WAKE_ACK_TEXT
            appendLog("TTS 测试: $text")
            val started = tts.speak(text) {
                runOnUiThread {
                    appendLog("TTS 播放完成")
                }
            }
            if (started) {
                appendLog("TTS 已开始播放")
            } else {
                appendLog("TTS 未就绪，已加入播报队列")
            }
        }
    }
    private fun createWakeWord(keywords: List<String>): WakeWord {
        return WakeWord(
            context = this,
            keywords = keywords,
            onWake = { onWakeDetected() },
            onStatus = { message -> runOnUiThread { appendLog(message) } }
        )
    }

    private fun showWakeWordDialog() {
        val input = EditText(this).apply {
            setText(currentWakeKeywords.joinToString("/"))
            hint = getString(R.string.wakeword_input_hint)
            setSingleLine(true)
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.wakeword_set_title)
            .setView(input)
            .setMessage(R.string.wakeword_set_desc)
            .setPositiveButton(R.string.wakeword_save) { _, _ ->
                val parsed = parseKeywords(input.text?.toString().orEmpty())
                if (parsed.isEmpty()) {
                    appendLog(getString(R.string.wakeword_invalid))
                    return@setPositiveButton
                }

                WakeWordPreferences.saveKeywords(this, parsed)
                currentWakeKeywords = parsed

                if (isBackgroundModeEnabled) {
                    if (isBackgroundAssistantRunning()) {
                        AssistantBackgroundService.restart(this)
                        appendLog("鍚庡彴鍔╂墜宸查噸鍚紝鏂扮殑鍞ら啋璇嶅凡鐢熸晥")
                    }
                } else {
                    val resumeListening = isAssistantRunning && !isProcessingTurn
                    wakeWord.release()
                    wakeWord = createWakeWord(currentWakeKeywords)
                    if (resumeListening) {
                        startWakeListening()
                    }
                }

                appendLog("鍞ら啋璇嶅凡鏇存柊: ${currentWakeKeywords.joinToString("/")}")
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun parseKeywords(raw: String): List<String> {
        return raw
            .split("/", "\n", "，", ",")
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
    }

    private fun ensureRecordPermissionThenStart() {
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

        if (granted) {
            startAssistantInternal()
        } else {
            recordPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun startAssistantInternal() {
        if (isBackgroundModeEnabled) {
            ensureOverlayPermissionIfNeeded()
            heartbeatMonitor.stop()
            markBackgroundExpectedRunning(true)
            AssistantBackgroundService.start(this)
            appendLog("后台助手已启动")
            updateStatus(getString(R.string.status_background_running))
            applyRunModeUi()
            maybeAutoHidePanel(force = true)
            return
        }

        if (isAssistantRunning) return

        isAssistantRunning = true
        isProcessingTurn = false
        heartbeatMonitor.start()

        toggleButton.text = getString(R.string.stop_assistant)
        updateStatus(getString(R.string.status_listening_wake_word))
        appendLog("助手已启动，正在监听唤醒词")
        startWakeListening()
    }

    private fun startWakeListening() {
        val started = wakeWord.startListening()
        if (!started) {
            updateStatus(getString(R.string.status_wake_failed))
            appendLog(getString(R.string.error_wake_start_failed))
        }
    }

    private fun stopAssistant() {
        if (!isAssistantRunning && !isProcessingTurn) return

        isAssistantRunning = false
        isProcessingTurn = false
        mainHandler.removeCallbacksAndMessages(null)

        wakeWord.stopListening()
        offlineSpeechRecognizer.cancel()
        recorder.cancelRecording()
        player.stop()
        tts.stop()
        heartbeatMonitor.stop()

        activeRecordingFile?.let { safeDelete(it) }
        activeRecordingFile = null

        toggleButton.text = getString(R.string.start_assistant)
        updateStatus(getString(R.string.status_stopped))
        appendLog("助手已停止")
    }

    private fun onWakeDetected() {
        runOnUiThread {
            if (!isAssistantRunning || isProcessingTurn) return@runOnUiThread
            startWakeTurnWithConnectivityAnnouncement()
        }
    }

    private fun startWakeTurnWithConnectivityAnnouncement() {
        if (!isAssistantRunning || isProcessingTurn) return

        isProcessingTurn = true
        wakeWord.stopListening()
        updateStatus(getString(R.string.status_recording))

        speakWithFallback(
            text = AssistantConfig.BACKGROUND_WAKE_ACK_TEXT,
            minDelayMs = 900L,
            maxDelayMs = 4_000L
        ) {
            announceConnectivityThenContinue()
        }
    }

    private fun announceConnectivityThenContinue() {
        val cached = heartbeatMonitor.getReachableIfFresh()
        if (cached != null) {
            handleConnectivityAfterWakeAck(cached)
            return
        }

        appendLog("杩炴帴鐘舵€佹鏌ヤ腑...")
        heartbeatMonitor.probeNow { reachable ->
            if (!isAssistantRunning || !isProcessingTurn) return@probeNow
            handleConnectivityAfterWakeAck(reachable)
        }
    }

    private fun handleConnectivityAfterWakeAck(reachable: Boolean) {
        val statusSpeech = if (reachable) {
            AssistantConfig.BACKGROUND_NETWORK_OK_TEXT
        } else {
            AssistantConfig.BACKGROUND_NETWORK_FAIL_TEXT
        }

        appendLog(if (reachable) "服务器连接正常" else "服务器连接失败")

        speakWithFallback(
            text = statusSpeech,
            minDelayMs = 900L,
            maxDelayMs = 6_000L
        ) {
            if (!isAssistantRunning || !isProcessingTurn) return@speakWithFallback

            if (reachable) {
                startOnlineTurnPrepared()
            } else {
                finishTurn(getString(R.string.status_listening_wake_word), resumeWake = true, addLog = false)
            }
        }
    }

    private fun speakWithFallback(
        text: String,
        minDelayMs: Long,
        maxDelayMs: Long,
        onDone: () -> Unit
    ) {
        val consumed = AtomicBoolean(false)
        val runOnce = {
            if (consumed.compareAndSet(false, true)) {
                onDone.invoke()
            }
        }

        tts.speak(text = text, onDone = runOnce)

        val delay = (text.length * 180L).coerceIn(minDelayMs, maxDelayMs)
        mainHandler.postDelayed(runOnce, delay)
    }

    private fun startVoiceTurn() {
        if (!isAssistantRunning || isProcessingTurn) return

        if (shouldUseOfflineMode()) {
            startOfflineTurn(getString(R.string.offline_mode_prompt))
            return
        }

        startOnlineTurn()
    }

    private fun shouldUseOfflineMode(): Boolean {
        if (AssistantConfig.OFFLINE_FORCE_MODE) {
            return true
        }

        return AssistantConfig.OFFLINE_ENABLED && !NetworkUtils.isNetworkAvailable(this)
    }

    private fun startOnlineTurn() {
        isProcessingTurn = true
        wakeWord.stopListening()
        startOnlineRecordingCore()
    }

    private fun startOnlineTurnPrepared() {
        startOnlineRecordingCore()
    }

    private fun startOnlineRecordingCore() {
        updateStatus(getString(R.string.status_recording))
        appendLog("在线模式：已唤醒，开始录音")

        val outputFile = File(cacheDir, "assistant_turn_${System.currentTimeMillis()}.m4a")
        activeRecordingFile = outputFile

        val started = recorder.startRecording(outputFile.absolutePath)
        if (!started) {
            finishTurn(getString(R.string.error_record_start_failed), resumeWake = true)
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
            finishTurn(getString(R.string.error_record_failed), resumeWake = true)
            return
        }

        updateStatus(getString(R.string.status_uploading))
        appendLog("褰曢煶缁撴潫锛屾鍦ㄨ姹傛湇鍔″櫒")

        ioExecutor.execute {
            val reply = serverApi.sendAudioTurn(recordedFile, currentSessionId)
            safeDelete(recordedFile)

            if (!isAssistantRunning) return@execute

            if (reply == null) {
                runOnUiThread {
                    appendLog(getString(R.string.offline_fallback_hint))
                    startOfflineTurn(getString(R.string.offline_mode_retry_prompt), fromOnlineFallback = true)
                }
                return@execute
            }

            currentSessionId = reply.sessionId ?: currentSessionId
            handleHomeAssistantCall(reply.homeAssistantCall)

            runOnUiThread {
                if (!isAssistantRunning) return@runOnUiThread

                val text = reply.replyText ?: getString(R.string.default_reply)
                appendLog("鍔╂墜: $text")
                playReply(reply, text)
            }
        }
    }

    private fun startOfflineTurn(prompt: String, fromOnlineFallback: Boolean = false) {
        if (!isAssistantRunning) return

        isProcessingTurn = true
        wakeWord.stopListening()

        updateStatus(getString(R.string.status_offline_listening))
        appendLog(prompt)

        offlineSpeechRecognizer.recognizeOnce(
            onFinalText = { text ->
                runOnUiThread {
                    if (!isAssistantRunning) return@runOnUiThread
                    appendLog("你(离线): $text")
                }
                processOfflineText(text)
            },
            onError = { message ->
                runOnUiThread {
                    val status = if (fromOnlineFallback) {
                        getString(R.string.error_offline_recognize_after_online_fail, message)
                    } else {
                        getString(R.string.error_offline_recognize, message)
                    }
                    finishTurn(status, resumeWake = true)
                }
            }
        )
    }

    private fun processOfflineText(text: String) {
        ioExecutor.execute {
            val reply = offlineConversationEngine.reply(text)
            handleHomeAssistantCall(reply.homeAssistantCall)

            runOnUiThread {
                if (!isAssistantRunning) return@runOnUiThread

                val replyText = reply.replyText ?: getString(R.string.default_reply)
                appendLog("鍔╂墜(绂荤嚎): $replyText")
                updateStatus(getString(R.string.status_speaking_local))
                tts.speak(replyText)

                val estimatedDelay = (replyText.length * 180L).coerceIn(1_200L, 8_000L)
                mainHandler.postDelayed(
                    {
                        finishTurn(getString(R.string.status_listening_wake_word), resumeWake = true, addLog = false)
                    },
                    estimatedDelay
                )
            }
        }
    }

    private fun handleHomeAssistantCall(call: HomeAssistantServiceCall?) {
        if (call == null) return

        val client = homeAssistantClient
        if (client == null) {
            Log.w(TAG, "鏀跺埌 Home Assistant 鎸囦护锛屼絾瀹㈡埛绔湭閰嶇疆")
            return
        }

        val success = client.callService(call)
        Log.d(TAG, "Home Assistant 璋冪敤缁撴灉: $success")
    }

    private fun playReply(reply: AssistantReply, text: String) {
        val audioUrl = reply.replyAudioUrl
        if (!audioUrl.isNullOrBlank()) {
            updateStatus(getString(R.string.status_playing_server_audio))
            player.play(audioUrl) {
                runOnUiThread {
                    finishTurn(getString(R.string.status_listening_wake_word), resumeWake = true, addLog = false)
                }
            }
            return
        }

        updateStatus(getString(R.string.status_speaking_local))
        tts.speak(text)

        val estimatedDelay = (text.length * 180L).coerceIn(1_200L, 10_000L)
        mainHandler.postDelayed(
            {
                finishTurn(getString(R.string.status_listening_wake_word), resumeWake = true, addLog = false)
            },
            estimatedDelay
        )
    }

    private fun finishTurn(status: String, resumeWake: Boolean, addLog: Boolean = true) {
        isProcessingTurn = false
        updateStatus(status)
        if (addLog) {
            appendLog(status)
        }

        if (resumeWake && isAssistantRunning) {
            mainHandler.postDelayed({
                if (isAssistantRunning && !isProcessingTurn) {
                    startWakeListening()
                }
            }, AssistantConfig.WAKE_RESTART_DELAY_MS)
        }
    }

    private fun ensureOverlayPermissionIfNeeded() {
        if (Settings.canDrawOverlays(this)) {
            return
        }

        appendLog(getString(R.string.error_overlay_permission_required))

        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "打开悬浮窗设置失败", e)
        }
    }

    private fun applyRunModeUi() {
        if (isBackgroundModeEnabled) {
            manualButton.isEnabled = false
            manualButton.alpha = 0.55f

            val running = isBackgroundAssistantRunning()
            toggleButton.text = getString(if (running) R.string.stop_assistant else R.string.start_assistant)
            updateStatus(getString(if (running) R.string.status_background_running else R.string.status_background_stopped))
            return
        }

        manualButton.isEnabled = true
        manualButton.alpha = 1f

        toggleButton.text = getString(if (isAssistantRunning) R.string.stop_assistant else R.string.start_assistant)
        if (!isAssistantRunning) {
            updateStatus(getString(R.string.status_idle))
        }
    }


    private fun maybeAutoHidePanel(force: Boolean = false) {
        if (!isBackgroundModeEnabled) return
        if (hasAutoHiddenThisLaunch) return

        val shouldHide = force ||
            (
                !keepUiVisibleForThisLaunch &&
                    AppModePreferences.isBackgroundAssistantRunningEnabled(this) &&
                    (backgroundExpectedRunning == true || isBackgroundAssistantRunning())
                )

        if (!shouldHide) return

        if (!force && !keepUiVisibleForThisLaunch) {
            Toast.makeText(
                this,
                "后台助手正在运行，界面已自动隐藏。需要调试时请从通知进入面板。",
                Toast.LENGTH_SHORT
            ).show()
        }

        hasAutoHiddenThisLaunch = true
        mainHandler.postDelayed(
            {
                if (!isFinishing && !isDestroyed) {
                    moveTaskToBack(true)
                }
            },
            BACKGROUND_AUTO_HIDE_DELAY_MS
        )
    }

    private fun isBackgroundAssistantRunning(): Boolean {
        return backgroundExpectedRunning ?: AssistantBackgroundService.isRunning()
    }

    private fun markBackgroundExpectedRunning(running: Boolean) {
        backgroundExpectedRunning = running
        mainHandler.postDelayed(
            {
                if (backgroundExpectedRunning == running) {
                    backgroundExpectedRunning = null
                    applyRunModeUi()
                }
            },
            BACKGROUND_STATE_SYNC_DELAY_MS
        )
    }

    private fun updateStatus(text: String) {
        statusText.text = text
    }

    private fun appendLog(message: String) {
        val existing = logText.text.toString()
        val lines = existing.lines().filter { it.isNotBlank() }.toMutableList()
        lines.add(message)

        val maxLines = 20
        val visible = if (lines.size > maxLines) lines.takeLast(maxLines) else lines
        logText.text = visible.joinToString("\n")
    }

    private fun safeDelete(file: File) {
        try {
            if (file.exists()) {
                file.delete()
            }
        } catch (e: Exception) {
            Log.w(TAG, "鍒犻櫎涓存椂鏂囦欢澶辫触: ${file.absolutePath}", e)
        }
    }

    override fun onDestroy() {
        stopAssistant()
        wakeWord.release()
        offlineSpeechRecognizer.release()
        tts.release()
        heartbeatMonitor.release()
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "MainActivity"
        const val EXTRA_KEEP_UI_VISIBLE = "com.example.smart_assistant_android.extra.KEEP_UI_VISIBLE"
        private const val BACKGROUND_STATE_SYNC_DELAY_MS = 1_200L
        private const val BACKGROUND_AUTO_HIDE_DELAY_MS = 300L
    }
}














