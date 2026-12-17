# 接口一览（自带模型 / 语音 / 对外）

Moss 没有硬编码的服务商。三处接口都可以换成自己的：模型 API、语音模型、对外 MCP。

## 1. 模型 API（OpenAI 兼容）

入口：设置 → 模型 API → 配置。字段：

| 字段 | 说明 |
| --- | --- |
| `baseUrl` | 兼容 `/v1/chat/completions` 的地址，例如 `https://integrate.api.nvidia.com/v1`、`https://api.deepseek.com/v1`、自建网关 |
| `model` | 模型名，例如 `qwen/qwen4-35b-a3b`、`deepseek-chat` |
| `apiKey` | 明文只在输入框出现一次，保存时用 Android Keystore（AES）加密落到 `SharedPreferences("settings")` 的 `data` 字段 |
| `modelFallbacks` | 备用模型链，主模型 4xx/超时后顺延；逗号分隔 |

配置页可以「测试连通性」再保存。请求形态按 OpenAI Chat Completions：`messages` 里带系统提示（含记忆）、少量历史、当前问题；只把**文字**发出去，不上传音频、图片、屏幕。

换服务商不需要改代码；换手机需要重填 Key（Keystore 不跨设备）。

## 2. 语音链路（全离线）

| 环节 | 实现 | 位置 |
| --- | --- | --- |
| 断句 | Silero VAD（`silero-vad.onnx`） | `LocalAsr.kt` |
| 降噪 | GTCRN（`gtcrn_simple.onnx`，sherpa-onnx `OnlineSpeechDenoiser`） | `SpeechDenoiser.kt` |
| 中间态 | 流式 Paraformer（优先）或 streaming Zipformer | `LocalAsr.kt` |
| 终稿 | SenseVoice-Small int8 | `LocalAsr.kt` |
| 说话人 | campplus-zh-16k（可选） | 同上 |

模型目录 `filesDir/voice-models/`，由应用内「设置 → 语音模型」按需下载，也可以手动放：

```
…/files/voice-models/
  model.int8.onnx  tokens.txt                     # SenseVoice 终稿（下载）
  campplus-zh-16k.onnx                            # CAM++ 说话人（下载）
  segmentation.onnx                               # pyannote 分段（下载）
  stream/encoder.int8.onnx decoder.int8.onnx joiner.int8.onnx tokens.txt   # Zipformer
  stream/paraformer/{encoder.int8.onnx,decoder.int8.onnx,tokens.txt}       # 可选，存在即优先
```

`silero-vad.onnx` 与 `gtcrn_simple.onnx` 随 APK 内置，不需要下载。全缺失时语音识别功能自行降级为不可用，其他功能不受影响。

## 3. 对外接口

| 接口 | 地址 | 用途 |
| --- | --- | --- |
| MCP | `127.0.0.1:3090/mcp`（Bearer 鉴权） | 给外部 Agent 的 32 个工具，见 [AGENT-INTEGRATION.md](AGENT-INTEGRATION.md) |
| 本机 Agent | 应用内 `LocalAgentServer` | App 自己的对话链路，走同一套工具与显示仲裁 |
| 镜屏数据源 | 本机 3081（DSH 侧提供） | 导航/歌词快照，缺省时自动回退系统 MediaSession |

MCP 只绑回环，跨设备用：

```bash
adb forward tcp:13090 tcp:3090
curl -H "Authorization: Bearer <token>" -H 'Content-Type: application/json' \
     -d '{"jsonrpc":"2.0","id":1,"method":"tools/list"}' http://127.0.0.1:13090/mcp
```

## 4. 不做的事

- 不代管第三方账号 Cookie，不做网页抓取登录态。
- 不通过 MCP 暴露 Key、Token 之外的凭据，也不提供「读取全部设置」的工具。
- 不提供云端中转：所有请求从手机直出到你填的地址。