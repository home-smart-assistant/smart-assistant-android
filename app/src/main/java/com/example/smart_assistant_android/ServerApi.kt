package com.example.smart_assistant_android

import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * 服务器接口：负责将语音/文本发送到后台，并解析统一回复。
 */
class ServerApi(
    private val baseUrl: String,
    private val turnPath: String = "/api/assistant/turn"
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(40, TimeUnit.SECONDS)
        .build()

    /**
     * 检查是否能和后台服务建立网络连接（socket 级别）。
     */
    fun canCommunicate(timeoutMs: Int = 2_500): Boolean {
        return try {
            val parsed = URL(baseUrl)
            val host = parsed.host
            val port = when {
                parsed.port > 0 -> parsed.port
                parsed.protocol.equals("https", ignoreCase = true) -> 443
                else -> 80
            }

            java.net.Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
            }
            true
        } catch (e: UnknownHostException) {
            Log.w(TAG, "Server host unreachable: ${e.message}")
            false
        } catch (e: Exception) {
            Log.w(TAG, "Cannot communicate with server", e)
            false
        }
    }

    /**
     * 上传一轮语音并获取回复。
     */
    fun sendAudioTurn(audioFile: File, sessionId: String?): AssistantReply? {
        if (!audioFile.exists()) {
            Log.e(TAG, "音频文件不存在: ${audioFile.absolutePath}")
            return null
        }

        val formBuilder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("audio", audioFile.name, audioFile.asRequestBody("audio/mp4".toMediaType()))

        if (!sessionId.isNullOrBlank()) {
            formBuilder.addFormDataPart("session_id", sessionId)
        }

        val request = Request.Builder()
            .url(buildUrl(turnPath))
            .post(formBuilder.build())
            .build()

        return executeReplyRequest(request)
    }

    /**
     * 发送文本并获取回复（调试或降级路径）。
     */
    fun sendTextTurn(text: String, sessionId: String?): AssistantReply? {
        val payload = JSONObject().apply {
            put("text", text)
            if (!sessionId.isNullOrBlank()) {
                put("session_id", sessionId)
            }
        }

        val request = Request.Builder()
            .url(buildUrl("/api/assistant/text-turn"))
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        return executeReplyRequest(request)
    }

    private fun executeReplyRequest(request: Request): AssistantReply? {
        return try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    Log.e(TAG, "请求失败 code=${response.code}, body=$body")
                    return null
                }

                if (body.isBlank()) {
                    return AssistantReply()
                }

                parseAssistantReply(body)
            }
        } catch (e: IOException) {
            Log.e(TAG, "网络请求异常", e)
            null
        } catch (e: Exception) {
            Log.e(TAG, "解析回复异常", e)
            null
        }
    }

    private fun parseAssistantReply(json: String): AssistantReply {
        val root = JSONObject(json)

        val sessionId = firstNonBlank(
            root.optStringOrNull("session_id"),
            root.optStringOrNull("sessionId")
        )

        val replyText = firstNonBlank(
            root.optStringOrNull("reply_text"),
            root.optStringOrNull("replyText"),
            root.optStringOrNull("text"),
            root.optStringOrNull("answer")
        )

        val replyAudioUrl = firstNonBlank(
            root.optStringOrNull("reply_audio_url"),
            root.optStringOrNull("replyAudioUrl"),
            root.optStringOrNull("audio_url"),
            root.optStringOrNull("audioUrl")
        )

        val homeAssistantCall = parseHomeAssistantCall(root)

        return AssistantReply(
            sessionId = sessionId,
            replyText = replyText,
            replyAudioUrl = replyAudioUrl,
            homeAssistantCall = homeAssistantCall
        )
    }

    private fun parseHomeAssistantCall(root: JSONObject): HomeAssistantServiceCall? {
        val obj = root.optJSONObject("home_assistant")
            ?: root.optJSONObject("homeAssistant")
            ?: return null

        val domain = firstNonBlank(obj.optStringOrNull("domain"), obj.optStringOrNull("service_domain"))
            ?: return null
        val service = firstNonBlank(obj.optStringOrNull("service"), obj.optStringOrNull("service_name"))
            ?: return null

        val dataObj = obj.optJSONObject("data") ?: JSONObject()
        val data = mutableMapOf<String, Any?>()
        dataObj.keys().forEach { key ->
            data[key] = jsonValueToAny(dataObj.get(key))
        }

        return HomeAssistantServiceCall(domain = domain, service = service, data = data)
    }

    private fun jsonValueToAny(value: Any?): Any? {
        return when (value) {
            is JSONObject -> {
                val map = mutableMapOf<String, Any?>()
                value.keys().forEach { key -> map[key] = jsonValueToAny(value.get(key)) }
                map
            }
            is JSONArray -> {
                val list = mutableListOf<Any?>()
                for (i in 0 until value.length()) {
                    list.add(jsonValueToAny(value.get(i)))
                }
                list
            }
            JSONObject.NULL -> null
            else -> value
        }
    }

    private fun JSONObject.optStringOrNull(key: String): String? {
        return optString(key).takeIf { it.isNotBlank() }
    }

    private fun firstNonBlank(vararg values: String?): String? {
        for (value in values) {
            if (!value.isNullOrBlank()) {
                return value
            }
        }
        return null
    }

    private fun buildUrl(path: String): String {
        if (path.startsWith("http://") || path.startsWith("https://")) {
            return path
        }

        val base = baseUrl.trimEnd('/')
        val suffix = if (path.startsWith('/')) path else "/$path"
        return "$base$suffix"
    }

    companion object {
        private const val TAG = "ServerApi"
    }
}
