package com.example.smart_assistant_android

import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File

/**
 * 上传模块：将本地音频文件以 multipart/form-data 发送到服务器。
 */
class Uploader(private val serverUrl: String) {
    private val client = OkHttpClient()

    /**
     * 上传音频文件。
     * @return true 表示上传成功。
     */
    fun uploadAudio(filePath: String): Boolean {
        val file = File(filePath)
        if (!file.exists()) {
            Log.e(TAG, "文件不存在: $filePath")
            return false
        }

        val requestBody = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("audio", file.name, file.asRequestBody("audio/mp4".toMediaType()))
            .build()

        val request = Request.Builder()
            .url(serverUrl)
            .post(requestBody)
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                val success = response.isSuccessful
                Log.d(TAG, "上传结果: success=$success, code=${response.code}")
                success
            }
        } catch (e: Exception) {
            Log.e(TAG, "上传失败", e)
            false
        }
    }

    companion object {
        private const val TAG = "Uploader"
    }
}
