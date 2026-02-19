package com.example.smart_assistant_android

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.getFeatureConfig
import com.k2fsa.sherpa.onnx.getKeywordsFile
import com.k2fsa.sherpa.onnx.getKwsModelConfig
import java.util.Locale

/**
 * Wake-word detector powered by sherpa-onnx.
 * If sherpa cannot run on the current device, it falls back to Android SpeechRecognizer.
 */
class WakeWord(
    context: Context,
    keywords: List<String>,
    private val onWake: () -> Unit,
    private val onStatus: ((String) -> Unit)? = null
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private val customKeywords = keywords
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .distinct()

    private val customKeywordsText = customKeywords.joinToString(separator = "/")
    private val normalizedKeywords = customKeywords.map { normalizeText(it) }

    private val lock = Any()

    @Volatile
    private var shouldListen = false

    @Volatile
    private var isRecording = false

    @Volatile
    private var usingSystemFallback = false

    @Volatile
    private var systemListening = false

    private var keywordSpotter: KeywordSpotter? = null
    private var stream: OnlineStream? = null
    private var audioRecord: AudioRecord? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var recordingThread: Thread? = null
    private var availableKeywordLabels: Set<String> = emptySet()

    private val systemStartRunnable = Runnable { startSystemListeningInternal() }

    private val systemWakeListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit

        override fun onBeginningOfSpeech() = Unit

        override fun onRmsChanged(rmsdB: Float) = Unit

        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() {
            synchronized(lock) {
                systemListening = false
            }
        }

        override fun onError(error: Int) {
            synchronized(lock) {
                systemListening = false
                if (!shouldListen || !usingSystemFallback) return
            }

            val message = mapSystemError(error)
            Log.w(TAG, "System wake fallback recognition failed: $error, $message")
            report("系统唤醒识别异常：$message，自动重试")
            scheduleSystemRestart(AssistantConfig.WAKEWORD_SYSTEM_FALLBACK_RESTART_DELAY_MS)
        }

        override fun onResults(results: Bundle?) {
            handleSystemResults(results, isFinal = true)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            handleSystemResults(partialResults, isFinal = false)
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    /**
     * Start wake-word listening.
     */
    fun startListening(): Boolean {
        synchronized(lock) {
            if (isRecording || systemListening) return true

            shouldListen = true
            stopSystemFallbackLocked()

            if (startSherpaListeningLocked()) {
                return true
            }

            if (AssistantConfig.WAKEWORD_ENABLE_SYSTEM_FALLBACK) {
                // sherpa 失败后重置监听意图，避免内部流程把 shouldListen 置为 false 导致回退无法启动。
                shouldListen = true
                if (startSystemFallbackLocked()) {
                    return true
                }
            }

            shouldListen = false
            report("唤醒监听启动失败，请检查模型文件和麦克风设置")
            return false
        }
    }

    /**
     * Stop wake-word listening.
     */
    fun stopListening() {
        shouldListen = false
        stopRecognitionLoop("Stop wake listening")
        stopSystemFallback("Stop wake listening (system fallback)")
    }

    /**
     * Release all resources.
     */
    fun release() {
        shouldListen = false
        stopRecognitionLoop("Release wake resources")
        stopSystemFallback("Release system fallback resources")
        synchronized(lock) {
            keywordSpotter?.release()
            keywordSpotter = null
        }
        mainHandler.removeCallbacksAndMessages(null)
    }

    private fun startSherpaListeningLocked(): Boolean {
        if (!ensureKeywordSpotter()) {
            shouldListen = false
            return false
        }

        if (!initMicrophone()) {
            shouldListen = false
            return false
        }

        val kws = keywordSpotter ?: run {
            shouldListen = false
            releaseMicrophoneOnly()
            return false
        }

        val streamKeywords = resolveSherpaKeywords()
        val streamKeywordsText = streamKeywords.joinToString("/")

        stream = kws.createStream(streamKeywordsText)
        if (stream?.ptr == 0L && streamKeywordsText.isNotBlank()) {
            Log.w(TAG, "Failed to create stream with custom keywords=$streamKeywordsText, retry with model defaults")
            report("当前唤醒词不在词库，已回退模型内置唤醒词")
            releaseStreamOnly()
            stream = kws.createStream("")
        }

        if (stream?.ptr == 0L) {
            Log.e(TAG, "Failed to create KWS stream")
            report("创建唤醒流失败")
            shouldListen = false
            releaseMicrophoneOnly()
            return false
        }

        try {
            audioRecord?.startRecording()
            isRecording = true
            usingSystemFallback = false
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start microphone", e)
            report("启动麦克风失败，准备切换系统唤醒")
            shouldListen = false
            isRecording = false
            releaseStreamOnly()
            releaseMicrophoneOnly()
            return false
        }

        recordingThread = Thread(
            { processSamples() },
            "WakeWord-Sherpa-Kws"
        ).apply {
            isDaemon = true
            start()
        }

        Log.i(TAG, "Started sherpa wake listening, keywords=${streamKeywordsText.ifBlank { "<model-defaults>" }}")
        report("已启动 sherpa 离线唤醒")
        return true
    }

    private fun processSamples() {
        val localRecord = audioRecord ?: return
        val localStream = stream ?: return
        val kws = keywordSpotter ?: return

        val chunkSamples = (AssistantConfig.SHERPA_KWS_SAMPLE_RATE * 0.1f).toInt()
        val buffer = ShortArray(chunkSamples)
        var consecutiveReadErrors = 0

        while (shouldListen && isRecording) {
            val read = try {
                localRecord.read(buffer, 0, buffer.size)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to read microphone data", e)
                0
            }

            if (read <= 0) {
                consecutiveReadErrors += 1
                if (consecutiveReadErrors >= AssistantConfig.SHERPA_KWS_MAX_CONSECUTIVE_READ_ERRORS) {
                    Log.e(TAG, "Microphone read failed repeatedly, switch to system fallback")
                    report("麦克风读取失败，切换系统唤醒")
                    break
                }
                continue
            }
            consecutiveReadErrors = 0

            val samples = FloatArray(read) { i -> buffer[i] / 32768.0f }
            localStream.acceptWaveform(samples, AssistantConfig.SHERPA_KWS_SAMPLE_RATE)

            while (shouldListen && kws.isReady(localStream)) {
                kws.decode(localStream)
                val hitKeyword = kws.getResult(localStream).keyword.trim()

                if (hitKeyword.isNotBlank()) {
                    Log.i(TAG, "Wake keyword detected: $hitKeyword")
                    kws.reset(localStream)

                    shouldListen = false
                    onWake.invoke()
                    break
                }
            }
        }

        val shouldFallback = shouldListen && AssistantConfig.WAKEWORD_ENABLE_SYSTEM_FALLBACK
        stopRecognitionLoop("Wake listening thread ended")
        if (shouldFallback) {
            mainHandler.post {
                synchronized(lock) {
                    if (!shouldListen || isRecording || usingSystemFallback) {
                        return@synchronized
                    }
                    startSystemFallbackLocked()
                }
            }
        }
    }

    private fun ensureKeywordSpotter(): Boolean {
        if (keywordSpotter != null) {
            return true
        }

        val modelType = AssistantConfig.SHERPA_KWS_MODEL_TYPE
        val modelConfig = getKwsModelConfig(type = modelType)
        if (modelConfig == null) {
            Log.e(TAG, "Unsupported sherpa KWS model type: $modelType")
            report("不支持的 KWS 模型类型: $modelType")
            return false
        }

        val keywordsFile = getKeywordsFile(type = modelType)
        availableKeywordLabels = loadKeywordLabels(keywordsFile)

        val requiredAssets = listOf(
            modelConfig.transducer.encoder,
            modelConfig.transducer.decoder,
            modelConfig.transducer.joiner,
            modelConfig.tokens,
            keywordsFile
        )

        val missingAssets = requiredAssets.filterNot { assetExists(it) }
        if (missingAssets.isNotEmpty()) {
            Log.e(
                TAG,
                "Missing sherpa model files: ${missingAssets.joinToString()}. Please run scripts/download_sherpa_kws_model.ps1"
            )
            report("缺少唤醒模型文件，请执行 scripts/download_sherpa_kws_model.ps1")
            return false
        }

        val config = KeywordSpotterConfig(
            featConfig = getFeatureConfig(
                sampleRate = AssistantConfig.SHERPA_KWS_SAMPLE_RATE,
                featureDim = AssistantConfig.SHERPA_KWS_FEATURE_DIM
            ),
            modelConfig = modelConfig,
            keywordsFile = keywordsFile,
            maxActivePaths = AssistantConfig.SHERPA_KWS_MAX_ACTIVE_PATHS,
            keywordsScore = AssistantConfig.SHERPA_KWS_KEYWORDS_SCORE,
            keywordsThreshold = AssistantConfig.SHERPA_KWS_KEYWORDS_THRESHOLD,
            numTrailingBlanks = AssistantConfig.SHERPA_KWS_NUM_TRAILING_BLANKS
        )

        return try {
            keywordSpotter = KeywordSpotter(
                assetManager = appContext.assets,
                config = config
            )
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize sherpa KeywordSpotter", e)
            report("初始化 sherpa 唤醒失败")
            keywordSpotter = null
            false
        }
    }

    private fun resolveSherpaKeywords(): List<String> {
        if (customKeywords.isEmpty()) {
            return emptyList()
        }

        if (availableKeywordLabels.isEmpty()) {
            report("关键词词库读取失败，尝试直接使用当前唤醒词")
            return customKeywords
        }

        val supported = customKeywords.filter { availableKeywordLabels.contains(it) }
        val unsupported = customKeywords.filterNot { availableKeywordLabels.contains(it) }

        if (unsupported.isNotEmpty()) {
            report("以下唤醒词不在模型词库，将忽略：${unsupported.joinToString("/")}")
        }

        if (supported.isNotEmpty()) {
            return supported
        }

        val fallback = chooseBuiltinFallbackKeywords()
        if (fallback.isNotEmpty()) {
            report("当前唤醒词不在模型词库，已回退：${fallback.joinToString("/")}")
            return fallback
        }

        return customKeywords
    }

    private fun chooseBuiltinFallbackKeywords(): List<String> {
        val preferred = AssistantConfig.WAKEWORD_BUILTIN_FALLBACK_KEYWORDS
            .map { it.trim() }
            .filter { it.isNotBlank() && availableKeywordLabels.contains(it) }
            .distinct()

        if (preferred.isNotEmpty()) {
            return preferred
        }

        return availableKeywordLabels.firstOrNull()?.let { listOf(it) } ?: emptyList()
    }

    private fun loadKeywordLabels(keywordsFile: String): Set<String> {
        return try {
            appContext.assets.open(keywordsFile).bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.map { it.trim() }
                    .filter { it.isNotBlank() && !it.startsWith("#") }
                    .mapNotNull { line ->
                        val idx = line.lastIndexOf('@')
                        if (idx < 0 || idx == line.length - 1) {
                            null
                        } else {
                            line.substring(idx + 1).trim().takeIf { it.isNotBlank() }
                        }
                    }
                    .toSet()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load keyword labels from $keywordsFile", e)
            emptySet()
        }
    }

    private fun initMicrophone(): Boolean {
        val minBufferSize = AudioRecord.getMinBufferSize(
            AssistantConfig.SHERPA_KWS_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )

        if (minBufferSize <= 0) {
            Log.e(TAG, "Failed to get microphone buffer size: $minBufferSize")
            report("获取麦克风缓冲区失败")
            return false
        }

        return try {
            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                AssistantConfig.SHERPA_KWS_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBufferSize * 2
            )
            if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "AudioRecord init failed, state=${audioRecord?.state}")
                report("麦克风初始化失败")
                releaseMicrophoneOnly()
                return false
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create AudioRecord", e)
            report("创建麦克风录音失败")
            audioRecord = null
            false
        }
    }

    private fun stopRecognitionLoop(reason: String) {
        synchronized(lock) {
            if (!isRecording && stream == null && audioRecord == null) {
                return
            }

            Log.d(TAG, reason)

            isRecording = false

            try {
                audioRecord?.stop()
            } catch (_: Exception) {
            }

            releaseMicrophoneOnly()
            releaseStreamOnly()

            val worker = recordingThread
            recordingThread = null
            if (worker != null && worker != Thread.currentThread()) {
                try {
                    worker.join(200)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun startSystemFallbackLocked(): Boolean {
        if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
            Log.e(TAG, "System speech recognizer is unavailable")
            report("系统语音识别不可用，无法启用回退唤醒")
            return false
        }

        try {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(appContext).apply {
                setRecognitionListener(systemWakeListener)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create system speech recognizer", e)
            report("创建系统唤醒回退失败")
            speechRecognizer = null
            return false
        }

        usingSystemFallback = true
        systemListening = false
        report("已切换系统唤醒回退（模拟器推荐）")
        scheduleSystemRestart(0L)
        return true
    }

    private fun startSystemListeningInternal() {
        synchronized(lock) {
            if (!shouldListen || !usingSystemFallback || systemListening) {
                return
            }

            val recognizer = speechRecognizer ?: return

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.SIMPLIFIED_CHINESE.toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, AssistantConfig.WAKEWORD_SYSTEM_FALLBACK_PREFER_OFFLINE)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1_000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 700L)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
            }

            try {
                systemListening = true
                recognizer.startListening(intent)
            } catch (e: Exception) {
                systemListening = false
                Log.e(TAG, "Failed to start system wake fallback", e)
                report("系统唤醒回退启动失败，正在重试")
                scheduleSystemRestart(AssistantConfig.WAKEWORD_SYSTEM_FALLBACK_RESTART_DELAY_MS)
            }
        }
    }

    private fun handleSystemResults(results: Bundle?, isFinal: Boolean) {
        val hit = findMatchedKeyword(results)
        if (hit != null) {
            synchronized(lock) {
                if (!shouldListen || !usingSystemFallback) {
                    return
                }
                shouldListen = false
                systemListening = false
            }
            report("检测到唤醒词（系统回退）: $hit")
            stopSystemFallback("System fallback hit")
            onWake.invoke()
            return
        }

        if (isFinal) {
            synchronized(lock) {
                systemListening = false
                if (!shouldListen || !usingSystemFallback) {
                    return
                }
            }
            scheduleSystemRestart(AssistantConfig.WAKEWORD_SYSTEM_FALLBACK_RESTART_DELAY_MS)
        }
    }

    private fun scheduleSystemRestart(delayMs: Long) {
        synchronized(lock) {
            if (!shouldListen || !usingSystemFallback) {
                return
            }
            mainHandler.removeCallbacks(systemStartRunnable)
            mainHandler.postDelayed(systemStartRunnable, delayMs)
        }
    }

    private fun stopSystemFallback(reason: String) {
        synchronized(lock) {
            stopSystemFallbackLocked(reason)
        }
    }

    private fun stopSystemFallbackLocked(reason: String? = null) {
        if (!usingSystemFallback && !systemListening && speechRecognizer == null) {
            return
        }

        if (!reason.isNullOrBlank()) {
            Log.d(TAG, reason)
        }

        usingSystemFallback = false
        systemListening = false
        mainHandler.removeCallbacks(systemStartRunnable)

        try {
            speechRecognizer?.cancel()
        } catch (_: Exception) {
        }
        try {
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        }
        speechRecognizer = null
    }

    private fun findMatchedKeyword(results: Bundle?): String? {
        val candidates = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
        if (candidates.isEmpty()) return null

        for (candidate in candidates) {
            val normalized = normalizeText(candidate)
            if (normalized.isBlank()) continue
            for (i in normalizedKeywords.indices) {
                val target = normalizedKeywords[i]
                if (target.isNotBlank() && normalized.contains(target)) {
                    return customKeywords[i]
                }
            }
        }
        return null
    }

    private fun normalizeText(raw: String): String {
        return raw.lowercase(Locale.SIMPLIFIED_CHINESE).replace(NORMALIZE_REGEX, "")
    }

    private fun mapSystemError(error: Int): String {
        return when (error) {
            SpeechRecognizer.ERROR_AUDIO -> "音频输入异常"
            SpeechRecognizer.ERROR_CLIENT -> "客户端错误"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "缺少权限"
            SpeechRecognizer.ERROR_NETWORK -> "网络错误"
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "网络超时"
            SpeechRecognizer.ERROR_NO_MATCH -> "未命中唤醒词"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "识别器忙"
            SpeechRecognizer.ERROR_SERVER -> "服务端错误"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "语音超时"
            else -> "未知错误($error)"
        }
    }

    private fun report(message: String) {
        onStatus?.invoke(message)
    }

    private fun releaseMicrophoneOnly() {
        try {
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null
    }

    private fun releaseStreamOnly() {
        try {
            stream?.release()
        } catch (_: Exception) {
        }
        stream = null
    }

    private fun assetExists(path: String): Boolean {
        return try {
            appContext.assets.open(path).use { }
            true
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        private const val TAG = "WakeWord"
        private val NORMALIZE_REGEX = Regex("[\\s\\p{Punct}，。！？、；：‘’“”（）【】《》]+")
    }
}
