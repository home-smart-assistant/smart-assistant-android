# sherpa-onnx 离线 TTS 接入说明

当前项目的语音合成已使用 sherpa-onnx 离线 TTS。

## 默认模型
- `sherpa-onnx-vits-zh-ll`

模型目录（assets）：
- `app/src/main/assets/sherpa-onnx-vits-zh-ll`

## 首次运行前准备模型文件
在项目根目录执行：

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\download_sherpa_tts_model.ps1
```

脚本会精准拷贝模型运行必需文件，不会把开源工程源码拷贝进项目。

## 可调参数
在 `app/src/main/java/com/example/smart_assistant_android/AssistantConfig.kt` 中：
- `SHERPA_TTS_MODEL_DIR`
- `SHERPA_TTS_NUM_THREADS`
- `SHERPA_TTS_SPEAKER_ID`
- `SHERPA_TTS_SPEED`

## 注意事项
- 首次启动时会初始化 TTS，若模型缺失会在日志中报错。
- 后台模式下，唤醒后会先播报“在的主人”，随后再进行联网检测。
