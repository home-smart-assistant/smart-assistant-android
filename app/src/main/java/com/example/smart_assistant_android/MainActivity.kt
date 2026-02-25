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
    private lateinit var setServerEndpointButton: Button
    private lateinit var setWakeWordButton: Button
    private lateinit var showWakewordCatalogButton: Button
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
    private var currentServerBaseUrl: String = AssistantConfig.SERVER_BASE_URL
    private var currentWakeToken: String? = null
    private var isConversationModeActive = false
    private var lastConversationActivityAt = 0L
    private val conversationIdleTimeoutRunnable = Runnable { onConversationIdleTimeout() }
    private var keepUiVisibleForThisLaunch = false
    private var hasAutoHiddenThisLaunch = false
    private lateinit var deviceId: String
    private val homeId: String = DeviceIdentity.homeId()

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
        setServerEndpointButton = findViewById(R.id.btnSetServerEndpoint)
        setWakeWordButton = findViewById(R.id.btnSetWakeWord)
        showWakewordCatalogButton = findViewById(R.id.btnShowWakewordCatalog)
        backgroundModeSwitch = findViewById(R.id.switchBackgroundMode)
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
        heartbeatMonitor = createHeartbeatMonitor(serverApi)

        offlineSpeechRecognizer = OfflineSpeechRecognizer(this)
        offlineConversationEngine = OfflineConversationEngine()

        if (AssistantConfig.HOME_ASSISTANT_ENABLED && AssistantConfig.HOME_ASSISTANT_TOKEN.isNotBlank()) {
            homeAssistantClient = HomeAssistantClient(
                baseUrl = AssistantConfig.HOME_ASSISTANT_BASE_URL,
                accessToken = AssistantConfig.HOME_ASSISTANT_TOKEN
            )
        }

        appendLog("当前唤醒词: ${currentWakeKeywords.joinToString("/")}")
        appendLog("后端地址: $currentServerBaseUrl")
        val catalogSize = WakeWordKeywordCatalog.listAllKeywords(this).size
        appendLog(if (catalogSize > 0) "离线词库: $catalogSize 个词" else "离线词库读取失败")
        appendLog("Home ID: $homeId")
        appendLog("Device ID: $deviceId")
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

        showWakewordCatalogButton.setOnClickListener {
            showSupportedCharactersDialog()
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

        setServerEndpointButton.setOnClickListener {
            showServerEndpointDialog()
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

    private fun createHeartbeatMonitor(api: ServerApi): BackendHeartbeatMonitor {
        return BackendHeartbeatMonitor(
            serverApi = api,
            onStatusChanged = { reachable ->
                runOnUiThread {
                    if (isAssistantRunning && !isBackgroundModeEnabled) {
                        appendLog(if (reachable) "心跳: 服务器在线" else "心跳: 服务器离线")
                    }
                }
            }
        )
    }

    private fun enterConversationMode() {
        if (!isConversationModeActive) {
            isConversationModeActive = true
            appendLog("已进入对话模式")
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
            appendLog(logMessage)
        }
    }

    private fun speakConversationIdleExitThenResume() {
        if (!isAssistantRunning || isProcessingTurn) return

        isProcessingTurn = true
        wakeWord.stopListening()
        val speech = AssistantConfig.CONVERSATION_IDLE_EXIT_TEXT
        appendLog(speech)
        speakWithFallback(
            text = speech,
            minDelayMs = 900L,
            maxDelayMs = 4_000L
        ) {
            if (!isAssistantRunning) return@speakWithFallback
            exitConversationMode("超过30秒没有对话，已退出对话模式")
            finishTurn(getString(R.string.status_listening_wake_word), resumeWake = true, addLog = false)
        }
    }

    private fun showServerEndpointDialog() {
        val input = EditText(this).apply {
            setText(currentServerBaseUrl)
            hint = "http://10.0.2.2:8080"
            setSingleLine(true)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("设置后端地址")
            .setView(input)
            .setMessage("用于连接 smart_assistant_gateway。模拟器建议使用 http://10.0.2.2:8080")
            .setPositiveButton("保存", null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val raw = input.text?.toString().orEmpty()
                val normalized = ServerEndpointPreferences.normalizeBaseUrl(raw)
                if (normalized == null) {
                    val message = "地址无效，请输入 http(s)://ip:port"
                    input.error = message
                    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }

                input.error = null
                applyServerBaseUrl(normalized)
                Toast.makeText(this, "后端地址已保存", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
        }

        dialog.show()
    }

    private fun applyServerBaseUrl(baseUrl: String) {
        val normalized = ServerEndpointPreferences.saveBaseUrl(this, baseUrl)
        if (normalized == currentServerBaseUrl) {
            appendLog("后端地址未变化: $normalized")
            return
        }

        currentServerBaseUrl = normalized
        exitConversationMode()
        releaseWakeOwnershipAsync()

        heartbeatMonitor.release()
        serverApi = ServerApi(
            baseUrl = currentServerBaseUrl,
            turnPath = AssistantConfig.ASSISTANT_TURN_PATH
        )
        heartbeatMonitor = createHeartbeatMonitor(serverApi)
        if (isAssistantRunning && !isBackgroundModeEnabled) {
            heartbeatMonitor.start()
        }

        appendLog("后端地址已更新: $currentServerBaseUrl")
        if (isBackgroundModeEnabled && isBackgroundAssistantRunning()) {
            markBackgroundExpectedRunning(true)
            AssistantBackgroundService.restart(this)
            appendLog("后台助手已重启，新的后端地址已生效")
        }
    }

    private fun showWakeWordDialog() {
        val input = EditText(this).apply {
            setText(currentWakeKeywords.joinToString("/"))
            hint = getString(R.string.wakeword_input_hint)
            setSingleLine(true)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.wakeword_set_title)
            .setView(input)
            .setMessage(R.string.wakeword_set_desc)
            .setPositiveButton(R.string.wakeword_save, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val parsed = parseKeywords(input.text?.toString().orEmpty())
                if (parsed.isEmpty()) {
                    val message = getString(R.string.wakeword_invalid)
                    input.error = message
                    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                    appendLog(message)
                    return@setOnClickListener
                }

                val validation = WakeWordKeywordCatalog.validate(this, parsed)
                if (!validation.catalogLoaded) {
                    val message = "离线词库读取失败，无法保存唤醒词"
                    input.error = message
                    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                    appendLog(message)
                    return@setOnClickListener
                }

                if (validation.unsupportedKeywords.isNotEmpty()) {
                    val unsupportedWords = validation.unsupportedKeywords.joinToString("/")
                    val unsupportedChars = WakeWordKeywordCatalog.extractUnsupportedCharacters(this, parsed)
                    val message = if (unsupportedChars.isNotEmpty()) {
                        "以下唤醒词不支持：$unsupportedWords；不支持字：${unsupportedChars.joinToString(" ")}"
                    } else {
                        "以下唤醒词不支持：$unsupportedWords"
                    }
                    input.error = message
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                    appendLog(message)
                    val preview = WakeWordKeywordCatalog.previewSupportedCharacters(this, limit = 24)
                    if (preview.isNotEmpty()) {
                        appendLog("支持字示例：${preview.joinToString(" ")}")
                    }
                    return@setOnClickListener
                }

                if (validation.supportedKeywords.isEmpty()) {
                    val message = getString(R.string.wakeword_invalid)
                    input.error = message
                    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                    appendLog(message)
                    return@setOnClickListener
                }

                input.error = null
                applyWakeKeywords(validation.supportedKeywords)
                appendLog("唤醒词已更新: ${currentWakeKeywords.joinToString("/")}")
                Toast.makeText(this, "唤醒词已保存", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
        }

        dialog.show()
    }

    private fun showSupportedCharactersDialog() {
        val chars = WakeWordKeywordCatalog.listSupportedCharacters(this)
        if (chars.isEmpty()) {
            val message = getString(R.string.wakeword_catalog_empty)
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            appendLog(message)
            return
        }

        val title = "支持字清单（${chars.size}）"
        val display = chars.chunked(16).joinToString("\n") { it.joinToString(" ") }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(display)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun parseKeywords(raw: String): List<String> {
        return raw
            .split("/", "\n", "，", ",")
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
    }

    private fun applyWakeKeywords(keywords: List<String>) {
        WakeWordPreferences.saveKeywords(this, keywords)
        currentWakeKeywords = keywords

        if (isBackgroundModeEnabled) {
            if (isBackgroundAssistantRunning()) {
                AssistantBackgroundService.restart(this)
                appendLog("后台助手已重启，新的唤醒词已生效")
            }
            return
        }

        val resumeListening = isAssistantRunning && !isProcessingTurn
        wakeWord.release()
        wakeWord = createWakeWord(currentWakeKeywords)
        if (resumeListening) {
            startWakeListening()
        }
    }

    private fun normalizeWakeKeywordsForRuntime(raw: List<String>, source: String): List<String> {
        val validation = WakeWordKeywordCatalog.validate(this, raw)
        if (!validation.catalogLoaded) {
            appendLog("$source：离线词库读取失败，保持当前唤醒词配置")
            return raw
        }

        if (validation.unsupportedKeywords.isNotEmpty()) {
            appendLog("$source：已忽略不支持词 ${validation.unsupportedKeywords.joinToString("/")}")
        }

        if (validation.supportedKeywords.isNotEmpty()) {
            return validation.supportedKeywords
        }

        val fallback = WakeWordKeywordCatalog.chooseFallbackKeywords(this, AssistantConfig.WAKE_KEYWORDS)
        if (fallback.isNotEmpty()) {
            appendLog("$source：已回退默认唤醒词 ${fallback.joinToString("/")}")
            return fallback
        }

        appendLog("$source：未找到可用唤醒词")
        return raw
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

        exitConversationMode()
        releaseWakeOwnershipAsync()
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
            if (!AssistantConfig.WAKE_ARBITRATION_ENABLED) {
                startWakeTurnWithConnectivityAnnouncement(prepared = false)
                return@runOnUiThread
            }
            claimWakeThenStartTurn()
        }
    }

    private fun claimWakeThenStartTurn() {
        if (!isAssistantRunning || isProcessingTurn) return

        isProcessingTurn = true
        wakeWord.stopListening()
        updateStatus("检测到唤醒，设备仲裁中...")
        appendLog("检测到唤醒，正在申请响应权")

        ioExecutor.execute {
            val claim = serverApi.claimWake(
                homeId = homeId,
                deviceId = deviceId,
                timeoutMs = AssistantConfig.WAKE_ARBITRATION_TIMEOUT_MS
            )
            runOnUiThread {
                if (!isAssistantRunning) return@runOnUiThread

                if (claim?.granted == true && !claim.wakeToken.isNullOrBlank()) {
                    currentWakeToken = claim.wakeToken
                    appendLog("设备仲裁通过，开始响应")
                    startWakeTurnWithConnectivityAnnouncement(prepared = true)
                    return@runOnUiThread
                }

                currentWakeToken = null
                if (claim?.ownerDeviceId != null) {
                    appendLog("其他设备(${claim.ownerDeviceId})已接管本轮响应")
                } else {
                    appendLog("设备仲裁失败: ${claim?.reason ?: "服务不可用"}")
                }

                val shouldFallbackLocal = shouldFallbackToLocal(claim)
                Log.i(
                    TAG,
                    "Wake fallback decision: claimNull=${claim == null}, enabled=${AssistantConfig.WAKE_LOCAL_FALLBACK_ON_ARBITRATION_FAILURE}, primaryOnly=${AssistantConfig.WAKE_LOCAL_FALLBACK_PRIMARY_DEVICE_ONLY}, deviceId=$deviceId, primaryDeviceId=${AssistantConfig.WAKE_LOCAL_FALLBACK_PRIMARY_DEVICE_ID}, apply=$shouldFallbackLocal"
                )
                if (shouldFallbackLocal) {
                    appendLog("仲裁超时/不可用，主设备降级为本机响应")
                    startWakeTurnWithConnectivityAnnouncement(prepared = true)
                    return@runOnUiThread
                }
                if (claim == null && AssistantConfig.WAKE_LOCAL_FALLBACK_PRIMARY_DEVICE_ONLY) {
                    appendLog("仲裁不可用，且当前设备不是主降级设备")
                }

                exitConversationMode()
                finishTurn(getString(R.string.status_listening_wake_word), resumeWake = true, addLog = false)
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

    private fun startWakeTurnWithConnectivityAnnouncement(prepared: Boolean) {
        if (!isAssistantRunning) return
        if (!prepared && isProcessingTurn) return

        if (!prepared) {
            isProcessingTurn = true
            wakeWord.stopListening()
        }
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

        appendLog("连接状态检查中...")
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
                enterConversationMode()
                startOnlineTurnPrepared()
            } else {
                exitConversationMode()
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
        markConversationActivity()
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
        appendLog("录音结束，正在请求服务器")

        ioExecutor.execute {
            val reply = serverApi.sendAudioTurn(
                audioFile = recordedFile,
                sessionId = currentSessionId,
                homeId = homeId,
                deviceId = deviceId,
                wakeToken = currentWakeToken
            )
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
            markConversationActivity()

            runOnUiThread {
                if (!isAssistantRunning) return@runOnUiThread

                val text = reply.replyText ?: getString(R.string.default_reply)
                appendLog("助手: $text")
                playReply(reply, text)
            }
        }
    }

    private fun startOfflineTurn(prompt: String, fromOnlineFallback: Boolean = false) {
        if (!isAssistantRunning) return

        isProcessingTurn = true
        wakeWord.stopListening()
        markConversationActivity()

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
                appendLog("助手(离线): $replyText")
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
            Log.w(TAG, "收到 Home Assistant 指令，但客户端未配置")
            return
        }

        val success = client.callService(call)
        Log.d(TAG, "Home Assistant 调用结果: $success")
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
        releaseWakeOwnershipAsync()
        if (isConversationModeActive) {
            scheduleConversationIdleTimeout()
        }

        if (resumeWake && isAssistantRunning) {
            mainHandler.postDelayed({
                if (isAssistantRunning && !isProcessingTurn) {
                    startWakeListening()
                }
            }, AssistantConfig.WAKE_RESTART_DELAY_MS)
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
            Log.w(TAG, "删除临时文件失败: ${file.absolutePath}", e)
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














