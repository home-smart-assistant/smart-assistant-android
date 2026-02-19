package com.example.smart_assistant_android

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.util.Log
import java.io.IOException

/**
 * 播放模块：播放服务器返回音频，或本地音频文件。
 */
class Player {
    private var mediaPlayer: MediaPlayer? = null

    /**
     * 播放音频来源（本地路径或 URL）。
     */
    fun play(source: String, onComplete: (() -> Unit)? = null) {
        stop()

        mediaPlayer = MediaPlayer().apply {
            try {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(source)
                setOnPreparedListener { it.start() }
                setOnCompletionListener {
                    onComplete?.invoke()
                    stop()
                }
                setOnErrorListener { _, what, extra ->
                    Log.e(TAG, "播放失败 what=$what extra=$extra")
                    stop()
                    true
                }
                prepareAsync()
                Log.d(TAG, "开始准备播放: $source")
            } catch (e: IOException) {
                Log.e(TAG, "播放初始化失败", e)
                stop()
            }
        }
    }

    /**
     * 停止播放并释放资源。
     */
    fun stop() {
        mediaPlayer?.apply {
            try {
                stop()
            } catch (_: Exception) {
            }
            release()
        }
        mediaPlayer = null
    }

    companion object {
        private const val TAG = "Player"
    }
}
