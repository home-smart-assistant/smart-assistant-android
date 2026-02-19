package com.example.smart_assistant_android

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 离线对话引擎：基于规则完成本地意图解析和回复。
 */
class OfflineConversationEngine {

    fun reply(userText: String): AssistantReply {
        val normalized = normalize(userText)

        if (normalized.isBlank()) {
            return AssistantReply(replyText = "我没有听清楚，请再说一遍。")
        }

        if (containsAny(normalized, listOf("你好", "在吗", "你在"))) {
            return AssistantReply(replyText = "我在。当前是离线模式，你可以让我控制灯光、空调或问时间。")
        }

        if (containsAny(normalized, listOf("几点", "时间", "现在几"))) {
            val formatter = SimpleDateFormat("HH:mm", Locale.getDefault())
            return AssistantReply(replyText = "现在时间是 ${formatter.format(Date())}。")
        }

        if (containsAny(normalized, listOf("今天几号", "日期", "几月几号"))) {
            val formatter = SimpleDateFormat("yyyy年MM月dd日", Locale.getDefault())
            return AssistantReply(replyText = "今天是 ${formatter.format(Date())}。")
        }

        if (containsAny(normalized, listOf("开灯", "打开灯", "把灯打开"))) {
            val entityId = resolveLightEntityId(normalized)
            return AssistantReply(
                replyText = "好的，正在打开灯。",
                homeAssistantCall = HomeAssistantServiceCall(
                    domain = "light",
                    service = "turn_on",
                    data = mapOf("entity_id" to entityId)
                )
            )
        }

        if (containsAny(normalized, listOf("关灯", "关闭灯", "把灯关"))) {
            val entityId = resolveLightEntityId(normalized)
            return AssistantReply(
                replyText = "好的，正在关闭灯。",
                homeAssistantCall = HomeAssistantServiceCall(
                    domain = "light",
                    service = "turn_off",
                    data = mapOf("entity_id" to entityId)
                )
            )
        }

        if (containsAny(normalized, listOf("打开空调", "空调打开", "开空调"))) {
            return AssistantReply(
                replyText = "好的，正在打开空调。",
                homeAssistantCall = HomeAssistantServiceCall(
                    domain = "climate",
                    service = "turn_on",
                    data = mapOf("entity_id" to AssistantConfig.OFFLINE_DEFAULT_CLIMATE_ENTITY_ID)
                )
            )
        }

        if (containsAny(normalized, listOf("关闭空调", "关空调", "空调关闭"))) {
            return AssistantReply(
                replyText = "好的，正在关闭空调。",
                homeAssistantCall = HomeAssistantServiceCall(
                    domain = "climate",
                    service = "turn_off",
                    data = mapOf("entity_id" to AssistantConfig.OFFLINE_DEFAULT_CLIMATE_ENTITY_ID)
                )
            )
        }

        val targetTemp = extractTemperature(normalized)
        if (containsAny(normalized, listOf("空调", "温度")) && targetTemp != null) {
            return AssistantReply(
                replyText = "好的，空调温度设置为${targetTemp}度。",
                homeAssistantCall = HomeAssistantServiceCall(
                    domain = "climate",
                    service = "set_temperature",
                    data = mapOf(
                        "entity_id" to AssistantConfig.OFFLINE_DEFAULT_CLIMATE_ENTITY_ID,
                        "temperature" to targetTemp
                    )
                )
            )
        }

        if (containsAny(normalized, listOf("谢谢", "多谢"))) {
            return AssistantReply(replyText = "不客气。")
        }

        return AssistantReply(replyText = "离线模式下我还不能理解这句话。你可以试试：开灯、关灯、设置空调温度、问时间。")
    }

    private fun resolveLightEntityId(text: String): String {
        return when {
            text.contains("客厅") -> AssistantConfig.OFFLINE_LIVING_ROOM_LIGHT_ENTITY_ID
            text.contains("卧室") -> AssistantConfig.OFFLINE_BEDROOM_LIGHT_ENTITY_ID
            text.contains("书房") -> AssistantConfig.OFFLINE_STUDY_LIGHT_ENTITY_ID
            else -> AssistantConfig.OFFLINE_DEFAULT_LIGHT_ENTITY_ID
        }
    }

    private fun extractTemperature(text: String): Int? {
        val regex = Regex("(1[6-9]|2[0-9]|30)")
        val match = regex.find(text) ?: return null
        return match.value.toIntOrNull()
    }

    private fun containsAny(text: String, patterns: List<String>): Boolean {
        return patterns.any { text.contains(it) }
    }

    private fun normalize(text: String): String {
        return text.lowercase(Locale.ROOT)
            .replace("\\s+".toRegex(), "")
            .replace("[，,。.!！？?]".toRegex(), "")
    }
}
