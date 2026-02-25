package com.example.smart_assistant_android

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.getFeatureConfig
import com.k2fsa.sherpa.onnx.getKwsModelConfig
import kotlin.math.sqrt

/**
 * Wake-word detector powered by sherpa-onnx.
 * Current strategy is strict finite-vocabulary offline KWS only.
 */
class WakeWord(
    context: Context,
    keywords: List<String>,
    private val onWake: () -> Unit,
    private val onStatus: ((String) -> Unit)? = null
) {
    private val appContext = context.applicationContext
    private val customKeywords = keywords
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .distinct()

    private val lock = Any()

    @Volatile
    private var shouldListen = false

    @Volatile
    private var isRecording = false

    private var keywordSpotter: KeywordSpotter? = null
    private var stream: OnlineStream? = null
    private var audioRecord: AudioRecord? = null
    private var recordingThread: Thread? = null

    // Diagnostics counters for troubleshooting wake failures.
    private var readChunks: Long = 0
    private var decodeCalls: Long = 0
    private var readyLoops: Long = 0
    private var lastRms: Float = 0f
    private var lastDiagAtMs: Long = 0L

    fun startListening(): Boolean {
        synchronized(lock) {
            if (isRecording) return true

            shouldListen = true
            resetDiagnostics()

            report("唤醒诊断: 启动监听，配置词=${customKeywords.joinToString("/")}")
            Log.i(TAG, "startListening keywords=$customKeywords")

            if (!ensureKeywordSpotter()) {
                shouldListen = false
                return false
            }

            val resolved = WakeWordKeywordCatalog.resolveSupportedStreamKeywords(appContext, customKeywords)
            Log.i(
                TAG,
                "catalog resolution loaded=${resolved.catalogLoaded}, size=${resolved.catalogSize}, supportedLabels=${resolved.supportedLabels}, unsupportedLabels=${resolved.unsupportedLabels}, streamKeywords=${resolved.streamKeywords}"
            )

            if (!resolved.catalogLoaded) {
                shouldListen = false
                report("离线词库读取失败，无法启动唤醒监听")
                return false
            }

            if (resolved.unsupportedLabels.isNotEmpty()) {
                shouldListen = false
                report("以下唤醒词不在离线词库：${resolved.unsupportedLabels.joinToString("/")}")
                return false
            }

            if (resolved.streamKeywords.isEmpty()) {
                shouldListen = false
                report("未配置可用唤醒词，请先在设置中选择支持词")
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

            val streamKeywordsText = resolved.streamKeywords.joinToString("/")
            stream = kws.createStream(streamKeywordsText)
            Log.i(TAG, "createStream keywords='$streamKeywordsText', ptr=${stream?.ptr}")

            if (stream?.ptr == 0L) {
                Log.e(TAG, "Failed to create KWS stream")
                report("创建唤醒流失败，当前关键词编码不可用")
                shouldListen = false
                releaseMicrophoneOnly()
                return false
            }

            try {
                audioRecord?.startRecording()
                isRecording = true
                report("唤醒诊断: 麦克风启动成功，开始解码")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start microphone", e)
                report("启动麦克风失败")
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

            Log.i(TAG, "Started strict sherpa wake listening, labels=${resolved.supportedLabels}, streamKeywords=$streamKeywordsText")
            report("已启动离线唤醒：${resolved.supportedLabels.joinToString("/")}")
            return true
        }
    }

    fun stopListening() {
        shouldListen = false
        stopRecognitionLoop("Stop wake listening")
    }

    fun release() {
        shouldListen = false
        stopRecognitionLoop("Release wake resources")
        synchronized(lock) {
            keywordSpotter?.release()
            keywordSpotter = null
        }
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
                Log.w(TAG, "AudioRecord read error=$read, consecutive=$consecutiveReadErrors")
                if (consecutiveReadErrors >= AssistantConfig.SHERPA_KWS_MAX_CONSECUTIVE_READ_ERRORS) {
                    Log.e(TAG, "Microphone read failed repeatedly")
                    report("麦克风读取失败，唤醒监听已停止")
                    break
                }
                continue
            }
            consecutiveReadErrors = 0
            readChunks += 1

            val samples = FloatArray(read)
            var energy = 0.0
            for (i in 0 until read) {
                val value = buffer[i] / 32768.0f
                samples[i] = value
                energy += (value * value).toDouble()
            }
            lastRms = sqrt((energy / read).toFloat())

            localStream.acceptWaveform(samples, AssistantConfig.SHERPA_KWS_SAMPLE_RATE)

            while (shouldListen && kws.isReady(localStream)) {
                readyLoops += 1
                kws.decode(localStream)
                decodeCalls += 1
                val hitKeyword = kws.getResult(localStream).keyword.trim()

                if (hitKeyword.isNotBlank()) {
                    Log.i(TAG, "Wake keyword detected: $hitKeyword")
                    report("检测到唤醒词：$hitKeyword")
                    kws.reset(localStream)
                    shouldListen = false
                    onWake.invoke()
                    break
                }
            }

            emitDiagnosticIfNeeded()
        }

        stopRecognitionLoop("Wake listening thread ended")
    }

    private fun emitDiagnosticIfNeeded() {
        val now = System.currentTimeMillis()
        if (now - lastDiagAtMs < DIAG_INTERVAL_MS) {
            return
        }
        lastDiagAtMs = now

        val message = "唤醒诊断: read=$readChunks ready=$readyLoops decode=$decodeCalls rms=${"%.4f".format(lastRms)}"
        Log.i(TAG, message)
        report(message)
    }

    private fun ensureKeywordSpotter(): Boolean {
        if (keywordSpotter != null) {
            return true
        }

        val modelType = AssistantConfig.SHERPA_KWS_MODEL_TYPE
        val modelConfig = getKwsModelConfig(type = modelType)
        if (modelConfig == null) {
            Log.e(TAG, "Unsupported sherpa KWS model type: $modelType")
            report("不支持的 KWS 模型类型：$modelType")
            return false
        }

        val keywordsFile = WakeWordKeywordCatalog.resolveKeywordsAssetPath(modelType)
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

        Log.i(
            TAG,
            "KWS config: modelType=$modelType, keywordsFile=$keywordsFile, score=${AssistantConfig.SHERPA_KWS_KEYWORDS_SCORE}, threshold=${AssistantConfig.SHERPA_KWS_KEYWORDS_THRESHOLD}, trailingBlanks=${AssistantConfig.SHERPA_KWS_NUM_TRAILING_BLANKS}"
        )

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

        val candidateSources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )

        for (source in candidateSources) {
            try {
                audioRecord = AudioRecord(
                    source,
                    AssistantConfig.SHERPA_KWS_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBufferSize * 2
                )
                if (audioRecord?.state == AudioRecord.STATE_INITIALIZED) {
                    Log.i(
                        TAG,
                        "AudioRecord initialized: source=${audioSourceName(source)}, sampleRate=${AssistantConfig.SHERPA_KWS_SAMPLE_RATE}, minBuffer=$minBufferSize, actualBuffer=${minBufferSize * 2}"
                    )
                    return true
                }

                Log.w(TAG, "AudioRecord init failed for source=${audioSourceName(source)}, state=${audioRecord?.state}")
                releaseMicrophoneOnly()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to create AudioRecord with source=${audioSourceName(source)}", e)
                releaseMicrophoneOnly()
            }
        }

        report("麦克风初始化失败")
        return false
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

            report("唤醒诊断: 停止监听 read=$readChunks ready=$readyLoops decode=$decodeCalls rms=${"%.4f".format(lastRms)}")
        }
    }

    private fun resetDiagnostics() {
        readChunks = 0
        decodeCalls = 0
        readyLoops = 0
        lastRms = 0f
        lastDiagAtMs = 0L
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
        private const val DIAG_INTERVAL_MS = 2_000L

        private fun audioSourceName(source: Int): String {
            return when (source) {
                MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
                MediaRecorder.AudioSource.MIC -> "MIC"
                else -> source.toString()
            }
        }
    }
}
