# TTS（sherpa-onnx）模块说明

## 技术栈
- `com.github.k2-fsa:sherpa-onnx:v1.12.24`
- sherpa-onnx `OfflineTts`

## 架构
- 本地离线合成，不依赖网络
- 在应用启动期初始化 TTS 引擎
- 对话回复文本直接进入本地播报

## 关键配置
配置文件：`app/src/main/java/com/example/smart_assistant_android/AssistantConfig.kt`

- `SHERPA_TTS_MODEL_DIR`
- `SHERPA_TTS_MODEL_FILE`
- `SHERPA_TTS_TOKENS_FILE`
- `SHERPA_TTS_LEXICON_FILE`
- `SHERPA_TTS_NUM_THREADS`
- `SHERPA_TTS_SPEAKER_ID`
- `SHERPA_TTS_SPEED`

## 模型与资源
- 模型目录：`app/src/main/assets/sherpa-onnx-vits-zh-ll`
- 必需文件：`model.onnx`、`tokens.txt`、`lexicon.txt`

## 模型准备
在项目根目录执行：

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\download_sherpa_tts_model.ps1
```
