# Android 架构与配置

## 技术栈
- Android (Kotlin)
- sherpa-onnx（离线 KWS + 离线 TTS）
- OkHttp（Gateway 通信）
- Foreground Service（后台常驻）

## 架构
- 唤醒层：`WakeWord` 本地离线监听唤醒词
- 仲裁层：唤醒后向 Gateway 发起 `/v1/wake/claim`
- 对话层：录音 -> `/api/assistant/turn` -> 播报
- 会话层：超时退出后自动回到唤醒监听

## 关键配置
配置文件：`app/src/main/java/com/example/smart_assistant_android/AssistantConfig.kt`

- 网关连接
  - `SERVER_BASE_URL`
  - `ASSISTANT_TURN_PATH`
- 多设备仲裁
  - `WAKE_ARBITRATION_ENABLED`
  - `WAKE_ARBITRATION_REQUIRED`
  - `WAKE_ARBITRATION_TIMEOUT_MS`
  - `WAKE_LOCAL_FALLBACK_*`
- 会话与超时
  - `CONVERSATION_IDLE_TIMEOUT_MS`
  - `CONVERSATION_IDLE_EXIT_TEXT`
- 语音配置
  - `WAKE_KEYWORDS`
  - `SHERPA_KWS_*`
  - `SHERPA_TTS_*`

## 地址配置说明
- 可在 App 内“设置后端地址”覆盖 `SERVER_BASE_URL`
- 模拟器建议使用 `http://10.0.2.2:8080`
- 真机建议使用局域网地址，例如 `http://192.168.x.x:8080`

## 相关文档
- `docs/wakeword-sherpa-onnx.md`
- `docs/tts-sherpa-onnx.md`
