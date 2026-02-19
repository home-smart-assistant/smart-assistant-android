package com.example.smart_assistant_android

/**
 * 服务器单轮回复。
 */
data class AssistantReply(
    val sessionId: String? = null,
    val replyText: String? = null,
    val replyAudioUrl: String? = null,
    val homeAssistantCall: HomeAssistantServiceCall? = null
)

/**
 * Home Assistant 服务调用结构。
 */
data class HomeAssistantServiceCall(
    val domain: String,
    val service: String,
    val data: Map<String, Any?> = emptyMap()
)
