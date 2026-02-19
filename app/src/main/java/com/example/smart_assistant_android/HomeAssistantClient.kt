package com.example.smart_assistant_android

import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Home Assistant REST API 客户端。
 */
class HomeAssistantClient(
    private val baseUrl: String,
    private val accessToken: String
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    /**
     * 调用 Home Assistant 服务：/api/services/{domain}/{service}
     */
    fun callService(call: HomeAssistantServiceCall): Boolean {
        val url = "${baseUrl.trimEnd('/')}/api/services/${call.domain}/${call.service}"

        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $accessToken")
            .addHeader("Content-Type", "application/json")
            .post(toJson(call.data).toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                val success = response.isSuccessful
                if (!success) {
                    Log.e(TAG, "Home Assistant 调用失败 code=${response.code}")
                }
                success
            }
        } catch (e: IOException) {
            Log.e(TAG, "Home Assistant 网络请求异常", e)
            false
        }
    }

    private fun toJson(map: Map<String, Any?>): JSONObject {
        val json = JSONObject()
        for ((key, value) in map) {
            json.put(key, toJsonValue(value))
        }
        return json
    }

    private fun toJsonValue(value: Any?): Any? {
        return when (value) {
            null -> JSONObject.NULL
            is Map<*, *> -> {
                val child = JSONObject()
                value.forEach { (k, v) ->
                    if (k is String) {
                        child.put(k, toJsonValue(v))
                    }
                }
                child
            }
            is Iterable<*> -> {
                val array = JSONArray()
                value.forEach { array.put(toJsonValue(it)) }
                array
            }
            else -> value
        }
    }

    companion object {
        private const val TAG = "HomeAssistantClient"
    }
}
