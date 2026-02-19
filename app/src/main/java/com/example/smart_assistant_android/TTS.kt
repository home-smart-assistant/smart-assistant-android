package com.example.smart_assistant_android

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.util.Log
import com.k2fsa.sherpa.onnx.GeneratedAudio
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * sherpa-onnx 离线 TTS。
 */
class TTS(private val context: Context) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val generationId = AtomicInteger(0)
    private val lock = Any()

    @Volatile
    private var ready = false

    @Volatile
    private var released = false

    private var offlineTts: OfflineTts? = null
    private var audioTrack: AudioTrack? = null
    private var pendingSpeak: PendingSpeak? = null

    fun initialize() {
        if (released) return

        synchronized(lock) {
            if (offlineTts != null || ready) return
        }

        ioExecutor.execute {
            initIfNeeded()
        }
    }

    fun isReady(): Boolean = ready

    /**
     * 播报文本。
     * @return true 表示播报任务已开始；false 表示尚未就绪（已暂存）或参数无效。
     */
    fun speak(
        text: String,
        queueMode: Int = TextToSpeech.QUEUE_FLUSH,
        onDone: (() -> Unit)? = null
    ): Boolean {
        if (released || text.isBlank()) {
            return false
        }

        if (!ready) {
            pendingSpeak = PendingSpeak(text = text, onDone = onDone)
            initialize()
            Log.w(TAG, "sherpa TTS 未就绪，已缓存本次播报")
            return false
        }

        if (queueMode == TextToSpeech.QUEUE_FLUSH) {
            stopAudioPlaybackInternal()
        }

        val request = PendingSpeak(text = text, onDone = onDone)
        startSpeakInternal(request)
        return true
    }

    fun stop() {
        pendingSpeak = null
        stopAudioPlaybackInternal()
    }

    fun release() {
        released = true
        pendingSpeak = null
        stopAudioPlaybackInternal()

        val localTts = synchronized(lock) {
            val t = offlineTts
            offlineTts = null
            t
        }

        try {
            localTts?.release()
        } catch (_: Exception) {
        }

        ready = false
        ioExecutor.shutdownNow()
    }

    private fun initIfNeeded() {
        if (released) return

        synchronized(lock) {
            if (offlineTts != null || ready) return
        }

        val modelDir = AssistantConfig.SHERPA_TTS_MODEL_DIR
        val modelPath = resolveModelPath(modelDir)
        val tokensPath = resolveTokensPath(modelDir)

        if (modelPath.isNullOrBlank() || tokensPath.isNullOrBlank()) {
            Log.e(TAG, "缺少 sherpa TTS 模型文件，model=$modelPath, tokens=$tokensPath")
            return
        }

        val lexiconPath = resolveLexiconPath(modelDir)
        val dataDir = resolveOptionalDir(modelDir, "espeak-ng-data")
        val dictDir = resolveOptionalDir(modelDir, "dict")

        try {
            val vitsConfig = OfflineTtsVitsModelConfig(
                model = modelPath,
                lexicon = lexiconPath,
                tokens = tokensPath,
                dataDir = dataDir,
                dictDir = dictDir,
                noiseScale = AssistantConfig.SHERPA_TTS_NOISE_SCALE,
                noiseScaleW = AssistantConfig.SHERPA_TTS_NOISE_SCALE_W,
                lengthScale = AssistantConfig.SHERPA_TTS_LENGTH_SCALE
            )

            val modelConfig = OfflineTtsModelConfig().apply {
                vits = vitsConfig
                numThreads = AssistantConfig.SHERPA_TTS_NUM_THREADS
                debug = false
                provider = "cpu"
            }

            val config = OfflineTtsConfig().apply {
                model = modelConfig
                maxNumSentences = 1
                silenceScale = 0.2f
            }

            val tts = OfflineTts(appContext.assets, config)
            synchronized(lock) {
                offlineTts = tts
                ready = true
            }

            Log.i(TAG, "sherpa TTS 初始化完成")

            val pending = pendingSpeak
            pendingSpeak = null
            if (pending != null) {
                startSpeakInternal(pending)
            }
        } catch (e: Exception) {
            Log.e(TAG, "sherpa TTS 初始化失败", e)
            ready = false
        }
    }

    private fun startSpeakInternal(request: PendingSpeak) {
        val token = generationId.incrementAndGet()

        ioExecutor.execute {
            val localTts = offlineTts
            if (localTts == null || released) {
                dispatchDone(request.onDone)
                return@execute
            }

            val generated = try {
                localTts.generate(
                    request.text,
                    AssistantConfig.SHERPA_TTS_SPEAKER_ID,
                    AssistantConfig.SHERPA_TTS_SPEED
                )
            } catch (e: Exception) {
                Log.e(TAG, "sherpa TTS 合成失败", e)
                dispatchDone(request.onDone)
                return@execute
            }

            if (released || token != generationId.get()) {
                return@execute
            }

            playGeneratedAudio(generated, token, request.onDone)
        }
    }

    private fun playGeneratedAudio(audio: GeneratedAudio, token: Int, onDone: (() -> Unit)?) {
        val originalSamples = audio.samples
        val sampleRate = audio.sampleRate

        if (originalSamples.isEmpty() || sampleRate <= 0) {
            Log.w(TAG, "TTS 生成结果为空，sampleRate=$sampleRate, samples=${originalSamples.size}")
            dispatchDone(onDone)
            return
        }

        val samples = prepareSamples(originalSamples, sampleRate)

        val output = createAudioOutput(sampleRate, samples.size)
        if (output == null) {
            Log.e(TAG, "创建 AudioTrack 失败，sampleRate=$sampleRate, samples=${samples.size}")
            dispatchDone(onDone)
            return
        }

        val track = output.track
        synchronized(lock) {
            if (released || token != generationId.get()) {
                try {
                    track.release()
                } catch (_: Exception) {
                }
                return
            }
            audioTrack = track
        }

        try {
            track.play()

            when (output.encoding) {
                AudioFormat.ENCODING_PCM_FLOAT -> writePcmFloat(track, samples, token)
                AudioFormat.ENCODING_PCM_16BIT -> writePcm16(track, samples, token)
                else -> Log.e(TAG, "未知编码: ${output.encoding}")
            }

            // 给 AudioTrack 一点排空时间，避免短音频在 stop 前被截断。
            if (!released && token == generationId.get()) {
                val durationMs = ((samples.size * 1000L) / sampleRate).coerceAtLeast(120L)
                SystemClock.sleep(durationMs + PLAYBACK_DRAIN_PADDING_MS)
            }
        } catch (e: Exception) {
            Log.e(TAG, "sherpa TTS 播放失败", e)
        } finally {
            try {
                track.stop()
            } catch (_: Exception) {
            }
            try {
                track.release()
            } catch (_: Exception) {
            }
            synchronized(lock) {
                if (audioTrack === track) {
                    audioTrack = null
                }
            }
        }

        if (!released && token == generationId.get()) {
            dispatchDone(onDone)
        }
    }

    private fun writePcmFloat(track: AudioTrack, samples: FloatArray, token: Int) {
        var offset = 0
        while (offset < samples.size && !released && token == generationId.get()) {
            val written = track.write(samples, offset, samples.size - offset, AudioTrack.WRITE_BLOCKING)
            if (written <= 0) {
                Log.w(TAG, "PCM_FLOAT 写入中断，written=$written")
                break
            }
            offset += written
        }
    }

    private fun writePcm16(track: AudioTrack, samples: FloatArray, token: Int) {
        val chunk = ShortArray(2048)
        var offset = 0

        while (offset < samples.size && !released && token == generationId.get()) {
            val size = minOf(chunk.size, samples.size - offset)
            for (i in 0 until size) {
                val v = samples[offset + i].coerceIn(-1f, 1f)
                chunk[i] = (v * Short.MAX_VALUE).toInt().toShort()
            }

            val written = track.write(chunk, 0, size, AudioTrack.WRITE_BLOCKING)
            if (written <= 0) {
                Log.w(TAG, "PCM_16BIT 写入中断，written=$written")
                break
            }
            offset += written
        }
    }

    private fun prepareSamples(samples: FloatArray, sampleRate: Int): FloatArray {
        val stats = analyze(samples)
        Log.i(
            TAG,
            "TTS audio stats: rate=$sampleRate, samples=${samples.size}, peak=${formatFloat(stats.peak)}, rms=${formatFloat(stats.rms)}"
        )

        if (stats.peak <= SILENCE_PEAK_THRESHOLD) {
            Log.w(TAG, "TTS 音频接近静音，peak=${stats.peak}")
            return samples
        }

        if (stats.peak >= MIN_AUDIBLE_PEAK) {
            return samples
        }

        val gain = (TARGET_PEAK / stats.peak).coerceIn(1.0f, MAX_GAIN)
        if (gain <= 1.05f) {
            return samples
        }

        val boosted = FloatArray(samples.size)
        for (i in samples.indices) {
            boosted[i] = (samples[i] * gain).coerceIn(-1f, 1f)
        }

        val boostedStats = analyze(boosted)
        Log.w(
            TAG,
            "TTS 增益补偿: gain=${formatFloat(gain)}, peak ${formatFloat(stats.peak)} -> ${formatFloat(boostedStats.peak)}"
        )
        return boosted
    }

    private fun analyze(samples: FloatArray): AudioStats {
        var peak = 0f
        var sum = 0.0

        for (v in samples) {
            val a = abs(v)
            if (a > peak) peak = a
            sum += (v * v).toDouble()
        }

        val rms = if (samples.isNotEmpty()) sqrt(sum / samples.size).toFloat() else 0f
        return AudioStats(peak = peak, rms = rms)
    }

    private fun formatFloat(v: Float): String {
        return String.format(Locale.US, "%.6f", v)
    }

    private fun createAudioOutput(sampleRate: Int, sampleCount: Int): AudioOutput? {
        val floatTrack = createAudioTrack(sampleRate, sampleCount, AudioFormat.ENCODING_PCM_FLOAT)
        if (floatTrack != null) {
            return AudioOutput(floatTrack, AudioFormat.ENCODING_PCM_FLOAT)
        }

        Log.w(TAG, "PCM_FLOAT 不可用，回退到 PCM_16BIT")
        val pcm16Track = createAudioTrack(sampleRate, sampleCount, AudioFormat.ENCODING_PCM_16BIT)
        if (pcm16Track != null) {
            return AudioOutput(pcm16Track, AudioFormat.ENCODING_PCM_16BIT)
        }

        return null
    }

    private fun createAudioTrack(sampleRate: Int, sampleCount: Int, encoding: Int): AudioTrack? {
        val minBuffer = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            encoding
        )
        if (minBuffer <= 0) {
            Log.e(TAG, "AudioTrack buffer 计算失败，encoding=$encoding, minBuffer=$minBuffer")
            return null
        }

        val bytesPerSample = if (encoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
        val targetBuffer = maxOf(minBuffer, sampleCount * bytesPerSample)

        return try {
            val track = AudioTrack(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
                AudioFormat.Builder()
                    .setEncoding(encoding)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
                targetBuffer,
                AudioTrack.MODE_STREAM,
                AudioManager.AUDIO_SESSION_ID_GENERATE
            )

            if (track.state != AudioTrack.STATE_INITIALIZED) {
                try {
                    track.release()
                } catch (_: Exception) {
                }
                Log.e(TAG, "AudioTrack 初始化失败，encoding=$encoding")
                null
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    track.setVolume(1.0f)
                } else {
                    @Suppress("DEPRECATION")
                    track.setStereoVolume(1.0f, 1.0f)
                }
                track
            }
        } catch (e: Exception) {
            Log.e(TAG, "创建 AudioTrack 异常，encoding=$encoding", e)
            null
        }
    }

    private fun stopAudioPlaybackInternal() {
        generationId.incrementAndGet()
        synchronized(lock) {
            try {
                audioTrack?.pause()
            } catch (_: Exception) {
            }
            try {
                audioTrack?.flush()
            } catch (_: Exception) {
            }
            try {
                audioTrack?.stop()
            } catch (_: Exception) {
            }
            try {
                audioTrack?.release()
            } catch (_: Exception) {
            }
            audioTrack = null
        }
    }

    private fun resolveModelPath(modelDir: String): String? {
        val preferred = "$modelDir/${AssistantConfig.SHERPA_TTS_MODEL_FILE}"
        if (assetExists(preferred)) {
            return preferred
        }

        val firstOnnx = appContext.assets.list(modelDir)
            ?.firstOrNull { it.endsWith(".onnx", ignoreCase = true) }
            ?: return null

        return "$modelDir/$firstOnnx"
    }

    private fun resolveTokensPath(modelDir: String): String? {
        val preferred = "$modelDir/${AssistantConfig.SHERPA_TTS_TOKENS_FILE}"
        if (assetExists(preferred)) {
            return preferred
        }

        val tokenFile = appContext.assets.list(modelDir)
            ?.firstOrNull { it.equals("tokens.txt", ignoreCase = true) }
            ?: return null

        return "$modelDir/$tokenFile"
    }

    private fun resolveLexiconPath(modelDir: String): String {
        val preferred = "$modelDir/${AssistantConfig.SHERPA_TTS_LEXICON_FILE}"
        if (assetExists(preferred)) {
            return preferred
        }

        val lexicon = appContext.assets.list(modelDir)
            ?.firstOrNull { it.contains("lexicon", ignoreCase = true) && it.endsWith(".txt", ignoreCase = true) }

        return if (lexicon != null) "$modelDir/$lexicon" else ""
    }

    private fun resolveOptionalDir(modelDir: String, name: String): String {
        val full = "$modelDir/$name"
        return if (assetDirExists(full)) full else ""
    }

    private fun assetExists(path: String): Boolean {
        return try {
            appContext.assets.open(path).use { }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun assetDirExists(path: String): Boolean {
        return try {
            val entries = appContext.assets.list(path)
            !entries.isNullOrEmpty()
        } catch (_: Exception) {
            false
        }
    }

    private fun dispatchDone(onDone: (() -> Unit)?) {
        if (onDone == null) return
        mainHandler.post { onDone.invoke() }
    }

    private data class PendingSpeak(
        val text: String,
        val onDone: (() -> Unit)?
    )

    private data class AudioOutput(
        val track: AudioTrack,
        val encoding: Int
    )

    private data class AudioStats(
        val peak: Float,
        val rms: Float
    )

    companion object {
        private const val TAG = "TTS"

        private const val SILENCE_PEAK_THRESHOLD = 0.0001f
        private const val MIN_AUDIBLE_PEAK = 0.08f
        private const val TARGET_PEAK = 0.55f
        private const val MAX_GAIN = 10.0f

        private const val PLAYBACK_DRAIN_PADDING_MS = 120L
    }
}
