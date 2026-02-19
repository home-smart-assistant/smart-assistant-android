package com.example.smart_assistant_android

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import java.io.File

/**
 * 录音模块：负责采集麦克风音频并保存为本地文件。
 */
class Recorder(private val context: Context) {
    private var recorder: MediaRecorder? = null
    private var outputFile: File? = null

    /**
     * 开始录音并写入到指定文件。
     * 返回 true 表示录音已启动。
     */
    fun startRecording(outputPath: String): Boolean {
        if (recorder != null) return false

        outputFile = File(outputPath)
        outputFile?.parentFile?.mkdirs()

        val instance = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }

        recorder = instance
        return try {
            instance.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioSamplingRate(16_000)
                setAudioEncodingBitRate(64_000)
                setOutputFile(outputFile?.absolutePath)
                prepare()
                start()
            }
            Log.d(TAG, "开始录音: $outputPath")
            true
        } catch (e: Exception) {
            Log.e(TAG, "录音启动失败", e)
            safeReleaseRecorder()
            false
        }
    }

    /**
     * 停止录音并释放资源。
     * @return 录音文件绝对路径，失败时返回 null。
     */
    fun stopRecording(): String? {
        val localRecorder = recorder ?: return null
        localRecorder.apply {
            try {
                stop()
                Log.d(TAG, "录音结束")
            } catch (e: Exception) {
                Log.e(TAG, "录音停止异常", e)
            } finally {
                release()
            }
        }

        val path = outputFile?.absolutePath
        recorder = null
        outputFile = null
        return path
    }

    /**
     * 中断录音并删除临时文件。
     */
    fun cancelRecording() {
        try {
            recorder?.stop()
        } catch (_: Exception) {
        } finally {
            recorder?.release()
            recorder = null
        }

        outputFile?.delete()
        outputFile = null
    }

    private fun safeReleaseRecorder() {
        try {
            recorder?.release()
        } catch (_: Exception) {
        }
        recorder = null
        outputFile = null
    }

    companion object {
        private const val TAG = "Recorder"
    }
}
