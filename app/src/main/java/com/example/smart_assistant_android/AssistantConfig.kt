package com.example.smart_assistant_android

/**
 * 项目配置。
 * 低性能安卓面板建议把 STT/LLM/TTS/设备意图识别放在后台服务完成。
 */
object AssistantConfig {
    // 后台服务地址（建议内网固定 IP 或域名）
    const val SERVER_BASE_URL = "http://192.168.1.100:8080"

    // 单轮语音对话接口路径
    const val ASSISTANT_TURN_PATH = "/api/assistant/turn"

    // 多设备共享的家庭标识（同一家庭设备需保持一致）
    const val WAKE_HOME_ID = "home-default"

    // 唤醒仲裁
    const val WAKE_ARBITRATION_ENABLED = true
    const val WAKE_ARBITRATION_REQUIRED = true
    const val WAKE_ARBITRATION_TIMEOUT_MS = 250
    const val WAKE_LOCAL_FALLBACK_ON_ARBITRATION_FAILURE = true
    const val WAKE_LOCAL_FALLBACK_PRIMARY_DEVICE_ONLY = true
    // Set this value only on one device in the home to avoid duplicate fallback responses.
    const val WAKE_LOCAL_FALLBACK_PRIMARY_DEVICE_ID = "android-06cd63d0cb982866"

    // 默认唤醒词（可在 App 内设置）
    val WAKE_KEYWORDS = listOf("你好牛牛")

    // sherpa-onnx 关键词唤醒配置
    // 0 = sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01 (中文)
    const val SHERPA_KWS_MODEL_TYPE = 0
    const val SHERPA_KWS_SAMPLE_RATE = 16_000
    const val SHERPA_KWS_FEATURE_DIM = 80
    // Wake recall tuning: improve hit rate for short Chinese wake words such as "你好牛牛".
    const val SHERPA_KWS_MAX_ACTIVE_PATHS = 8
    const val SHERPA_KWS_KEYWORDS_SCORE = 2.0f
    const val SHERPA_KWS_KEYWORDS_THRESHOLD = 0.05f
    const val SHERPA_KWS_NUM_TRAILING_BLANKS = 0
    const val SHERPA_KWS_MAX_CONSECUTIVE_READ_ERRORS = 30

    // 唤醒策略：仅使用 sherpa-onnx 离线 KWS（有限词库）
    const val WAKEWORD_STRICT_CATALOG_ONLY = true

    // sherpa-onnx 离线 TTS（默认中文轻量模型）
    const val SHERPA_TTS_MODEL_DIR = "sherpa-onnx-vits-zh-ll"
    const val SHERPA_TTS_MODEL_FILE = "model.onnx"
    const val SHERPA_TTS_TOKENS_FILE = "tokens.txt"
    const val SHERPA_TTS_LEXICON_FILE = "lexicon.txt"
    const val SHERPA_TTS_NUM_THREADS = 2
    const val SHERPA_TTS_SPEAKER_ID = 0
    const val SHERPA_TTS_SPEED = 1.0f
    const val SHERPA_TTS_NOISE_SCALE = 0.667f
    const val SHERPA_TTS_NOISE_SCALE_W = 0.8f
    const val SHERPA_TTS_LENGTH_SCALE = 1.0f

    // 单轮录音时长（毫秒）
    const val RECORD_DURATION_MS = 6_000L

    // 每轮结束后重新进入唤醒监听的延迟
    const val WAKE_RESTART_DELAY_MS = 500L

    // 后台模式
    const val DEFAULT_BACKGROUND_MODE_ENABLED = false
    const val BACKGROUND_WAKE_ACK_TEXT = "在的主人"
    const val BACKGROUND_NETWORK_FAIL_TEXT = "抱歉，网络连接失败，请检查"
    const val BACKGROUND_NETWORK_OK_TEXT = "有什么可以帮您的"
    const val BACKGROUND_WAKE_ACK_DELAY_MS = 900L
    const val CONVERSATION_IDLE_TIMEOUT_MS = 30_000L
    const val CONVERSATION_IDLE_EXIT_TEXT = "我先退下了"
    const val BACKGROUND_SERVER_CHECK_TIMEOUT_MS = 2_500
    const val SERVER_HEARTBEAT_INTERVAL_MS = 5_000L
    const val SERVER_HEARTBEAT_STALE_MS = 12_000L
    const val SERVER_HEARTBEAT_TIMEOUT_MS = 1_500

    // 离线对话配置
    const val OFFLINE_ENABLED = true
    const val OFFLINE_FORCE_MODE = false
    const val OFFLINE_RECOGNIZE_TIMEOUT_MS = 8_000L

    // 离线家居控制默认实体（请按你的 Home Assistant 实体 ID 修改）
    const val OFFLINE_DEFAULT_LIGHT_ENTITY_ID = "light.living_room"
    const val OFFLINE_LIVING_ROOM_LIGHT_ENTITY_ID = "light.living_room"
    const val OFFLINE_BEDROOM_LIGHT_ENTITY_ID = "light.bedroom"
    const val OFFLINE_STUDY_LIGHT_ENTITY_ID = "light.study"
    const val OFFLINE_DEFAULT_CLIMATE_ENTITY_ID = "climate.living_room_ac"

    // Home Assistant 配置
    const val HOME_ASSISTANT_ENABLED = false
    const val HOME_ASSISTANT_BASE_URL = "http://homeassistant.local:8123"
    const val HOME_ASSISTANT_TOKEN = ""
}
