package com.example.smart_assistant_android

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import java.util.Locale

/**
 * 单轮离线语音识别。
 * 优先走系统离线识别能力，失败时返回错误。
 */
class OfflineSpeechRecognizer(private val context: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())

    private var recognizer: SpeechRecognizer? = null
    private var listening = false
    private var onFinalText: ((String) -> Unit)? = null
    private var onError: ((String) -> Unit)? = null

    fun recognizeOnce(
        timeoutMs: Long = AssistantConfig.OFFLINE_RECOGNIZE_TIMEOUT_MS,
        onFinalText: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        this.onFinalText = onFinalText
        this.onError = onError

        mainHandler.post {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                onError("设备不支持语音识别")
                return@post
            }

            releaseRecognizerInternal()
            recognizer = SpeechRecognizer.createSpeechRecognizer(context.applicationContext).apply {
                setRecognitionListener(listener)
            }

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.SIMPLIFIED_CHINESE.toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 800L)
            }

            try {
                listening = true
                recognizer?.startListening(intent)
                mainHandler.postDelayed({
                    if (listening) {
                        fail("离线识别超时")
                    }
                }, timeoutMs)
            } catch (e: Exception) {
                Log.e(TAG, "离线识别启动失败", e)
                fail("离线识别启动失败")
            }
        }
    }

    fun cancel() {
        mainHandler.post {
            failInternal(message = null)
        }
    }

    fun release() {
        mainHandler.post {
            failInternal(message = null)
            releaseRecognizerInternal()
        }
        mainHandler.removeCallbacksAndMessages(null)
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit

        override fun onBeginningOfSpeech() = Unit

        override fun onRmsChanged(rmsdB: Float) = Unit

        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() {
            listening = false
        }

        override fun onError(error: Int) {
            val message = when (error) {
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "离线识别不可用，请检查离线语言包"
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "没有检测到语音输入"
                SpeechRecognizer.ERROR_NO_MATCH -> "未识别到有效指令"
                else -> "离线识别错误: $error"
            }
            fail(message)
        }

        override fun onResults(results: Bundle?) {
            listening = false
            val texts = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val text = texts?.firstOrNull()?.trim().orEmpty()
            if (text.isBlank()) {
                fail("未识别到有效内容")
                return
            }

            val callback = onFinalText
            clearCallbacks()
            releaseRecognizerInternal()
            callback?.invoke(text)
        }

        override fun onPartialResults(partialResults: Bundle?) = Unit

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private fun fail(message: String) {
        mainHandler.post {
            failInternal(message)
        }
    }

    private fun failInternal(message: String?) {
        if (listening) {
            try {
                recognizer?.cancel()
            } catch (_: Exception) {
            }
        }
        listening = false

        val callback = onError
        clearCallbacks()
        releaseRecognizerInternal()
        if (!message.isNullOrBlank()) {
            callback?.invoke(message)
        }
    }

    private fun clearCallbacks() {
        onFinalText = null
        onError = null
    }

    private fun releaseRecognizerInternal() {
        try {
            recognizer?.cancel()
        } catch (_: Exception) {
        }
        recognizer?.destroy()
        recognizer = null
    }

    companion object {
        private const val TAG = "OfflineSpeechRecognizer"
    }
}
