# sherpa-onnx 唤醒词接入说明

当前项目的唤醒词检测已经切换为 sherpa-onnx `KeywordSpotter`。

## 默认唤醒词
- `你好牛牛`

可在 App 内点击 `设置唤醒词` 按钮进行修改，支持多个唤醒词（用 `/` 分隔）。

## 首次运行前准备模型文件
在项目根目录执行：

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\download_sherpa_kws_model.ps1
```

脚本会精准拷贝以下 5 个必需文件到 assets，不会整包拷贝：
- `encoder-epoch-12-avg-2-chunk-16-left-64.onnx`
- `decoder-epoch-12-avg-2-chunk-16-left-64.onnx`
- `joiner-epoch-12-avg-2-chunk-16-left-64.onnx`
- `tokens.txt`
- `keywords.txt`

目标目录：
- `app/src/main/assets/sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01`

## 关键依赖
- `com.github.k2-fsa:sherpa-onnx:v1.12.24`

## 说明
- 如果模型文件缺失，`WakeWord` 会打印错误日志并无法启动唤醒监听。
- 设备需要录音权限。
