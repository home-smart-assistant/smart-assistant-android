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
 * Server API wrapper for turns and wake arbitration.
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
     * Socket-level connectivity check.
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
     * Upload one audio turn and get assistant reply.
     */
    fun sendAudioTurn(
        audioFile: File,
        sessionId: String?,
        homeId: String? = null,
        deviceId: String? = null,
        wakeToken: String? = null
    ): AssistantReply? {
        if (!audioFile.exists()) {
            Log.e(TAG, "Audio file does not exist: ${audioFile.absolutePath}")
            return null
        }

        val formBuilder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("audio", audioFile.name, audioFile.asRequestBody("audio/mp4".toMediaType()))

        if (!sessionId.isNullOrBlank()) {
            formBuilder.addFormDataPart("session_id", sessionId)
        }
        if (!homeId.isNullOrBlank()) {
            formBuilder.addFormDataPart("home_id", homeId)
        }
        if (!deviceId.isNullOrBlank()) {
            formBuilder.addFormDataPart("device_id", deviceId)
        }
        if (!wakeToken.isNullOrBlank()) {
            formBuilder.addFormDataPart("wake_token", wakeToken)
        }

        val request = Request.Builder()
            .url(buildUrl(turnPath))
            .post(formBuilder.build())
            .build()

        return executeReplyRequest(request)
    }

    /**
     * Send text turn and get assistant reply.
     */
    fun sendTextTurn(
        text: String,
        sessionId: String?,
        homeId: String? = null,
        deviceId: String? = null,
        wakeToken: String? = null
    ): AssistantReply? {
        val payload = JSONObject().apply {
            put("text", text)
            if (!sessionId.isNullOrBlank()) {
                put("session_id", sessionId)
            }
            if (!homeId.isNullOrBlank()) {
                put("home_id", homeId)
            }
            if (!deviceId.isNullOrBlank()) {
                put("device_id", deviceId)
            }
            if (!wakeToken.isNullOrBlank()) {
                put("wake_token", wakeToken)
            }
        }

        val request = Request.Builder()
            .url(buildUrl("/api/assistant/text-turn"))
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        return executeReplyRequest(request)
    }

    fun claimWake(homeId: String, deviceId: String, timeoutMs: Int? = null): WakeClaimResult? {
        val payload = JSONObject().apply {
            put("home_id", homeId)
            put("device_id", deviceId)
        }

        val request = Request.Builder()
            .url(buildUrl("/v1/wake/claim"))
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        val root = executeJsonRequest(request, timeoutMs = timeoutMs) ?: return null
        return WakeClaimResult(
            granted = root.optBoolean("granted", false),
            wakeToken = root.optStringOrNull("wake_token"),
            ownerDeviceId = root.optStringOrNull("owner_device_id"),
            reason = root.optStringOrNull("reason"),
            expiresInMs = root.optIntOrNull("expires_in_ms")
        )
    }

    fun releaseWake(homeId: String, deviceId: String, wakeToken: String): Boolean {
        val payload = JSONObject().apply {
            put("home_id", homeId)
            put("device_id", deviceId)
            put("wake_token", wakeToken)
        }

        val request = Request.Builder()
            .url(buildUrl("/v1/wake/release"))
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        val root = executeJsonRequest(request) ?: return false
        return root.optBoolean("released", false)
    }

    private fun executeReplyRequest(request: Request): AssistantReply? {
        return try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    Log.e(TAG, "Request failed code=${response.code}, body=$body")
                    return null
                }

                if (body.isBlank()) {
                    return AssistantReply()
                }

                parseAssistantReply(body)
            }
        } catch (e: IOException) {
            Log.e(TAG, "Network request error", e)
            null
        } catch (e: Exception) {
            Log.e(TAG, "Reply parse error", e)
            null
        }
    }

    private fun executeJsonRequest(request: Request, timeoutMs: Int? = null): JSONObject? {
        return try {
            val requestClient = if (timeoutMs != null && timeoutMs > 0) {
                client.newBuilder()
                    .connectTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                    .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                    .writeTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                    .callTimeout((timeoutMs + 200L), TimeUnit.MILLISECONDS)
                    .build()
            } else {
                client
            }

            requestClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    Log.e(TAG, "JSON request failed code=${response.code}, body=$body")
                    return null
                }
                if (body.isBlank()) {
                    return JSONObject()
                }
                JSONObject(body)
            }
        } catch (e: IOException) {
            Log.e(TAG, "JSON network request error", e)
            null
        } catch (e: Exception) {
            Log.e(TAG, "JSON parse error", e)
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

    private fun JSONObject.optIntOrNull(key: String): Int? {
        return if (has(key) && !isNull(key)) optInt(key) else null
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
