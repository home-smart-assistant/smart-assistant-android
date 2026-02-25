# WakeWord（sherpa-onnx）模块说明

## 技术栈
- `com.github.k2-fsa:sherpa-onnx:v1.12.24`
- Android `AudioRecord`

## 架构
- 仅使用离线 KWS，不依赖云端唤醒词服务
- 启动时先做词库校验，再创建 sherpa `KeywordSpotter` 流
- 命中后回调上层进入仲裁与对话流程

## 关键配置
配置文件：`app/src/main/java/com/example/smart_assistant_android/AssistantConfig.kt`

- `WAKE_KEYWORDS`
- `WAKEWORD_STRICT_CATALOG_ONLY`
- `SHERPA_KWS_MODEL_TYPE`
- `SHERPA_KWS_KEYWORDS_SCORE`
- `SHERPA_KWS_KEYWORDS_THRESHOLD`
- `SHERPA_KWS_NUM_TRAILING_BLANKS`

## 模型与资源
- 模型目录：`app/src/main/assets/sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01`
- 必需文件：
  - `encoder-epoch-12-avg-2-chunk-16-left-64.onnx`
  - `decoder-epoch-12-avg-2-chunk-16-left-64.onnx`
  - `joiner-epoch-12-avg-2-chunk-16-left-64.onnx`
  - `tokens.txt`
  - `keywords.txt`

## 模型准备
在项目根目录执行：

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\download_sherpa_kws_model.ps1
```
