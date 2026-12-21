# 协议摘要

只记录本应用实际用到、并且已经实测过的部分。字段级细节以 `ProtocolCodec.kt`、`GlasslyWire.kt` 为准；本文档是这些实现的可读摘要，不作为协议权威。

## 1. 帧格式

```
AA 55 | len(2, BE) | seq(2, BE) | flags(1) | protocol(1) | payload… | CRC16(2, BE)
```

- `AA 55` 上行、`55 AA` 下行（应答帧用 `55 AA`）；解析时两种魔数都接受。
- `len` 是 `seq…payload` 的字节数；CRC16-CCITT（多项式 0x1021、初值 0）覆盖同一段。
- `flags` 高位携带 ACK/分片信息，`protocolHeaderOffset(flags)` 决定 protocol 字段的偏移，不能写死成第 5 字节。

## 2. 业务通道

| protocol | 用途 | 主要实现 |
| --- | --- | --- |
| `0x09` | 固件升级与版本回报（type1 = 版本） | `OtaController.kt` |
| `0x0D` | 语音上下行：唤醒帧、ASR 分段、TTS 回推 | `GlassesVoiceTransport.kt` |
| `0x0F` | 设备设置（亮度、显示、唤醒、头控、旋钮、语言、隐私、单位） | `GlassesDeviceSettings.kt` |
| `0x10` | 配对与鉴权：17/20/24/25 注册与质询 | `BridgeService`、`Pairing` |
| `0x11` | 8×5 文本网格页 | `GlassesDisplay.kt` |
| `0x14` | 提词器页（常驻文本，不受 5 s 预览计时影响） | `TeleprompterLibrary` |
| `0x15` | 通知条 | `GlassesDisplay.notification()` |
| `0xF0` | Glassly 像素页（540×220 页面 + 自定义扩展） | `glassly/*`、`MossFirmware.kt` |

镜屏是单页资源：同一时刻只有一个所有者，`GlassesDisplay` 负责仲裁（主区 / 通知条 / 让位）。

## 3. 0xF0 分片页面

`GlasslyWire` 在 140 ms 节流下把一帧 540×220 RGBA 切成块，用递增序号发 `PAGE_OPEN` / `RASTER`，页面不关闭就重绘，避免「关页-开页」导致的闪烁。语音字幕走增量后缀：只发相对上次的新增字符，遇到非单调的 partial 帧直接丢弃，等 final 全文替换。

## 4. Moss 自定义扩展（0xF0 内 `0x7E` 前缀）

官方固件不认这个前缀，会静默忽略；因此可以安全地在原厂设备上探测。

请求（App → 眼镜）：

```
7E 'M' 'O' 'S' 'S' | proto(1) | 0x01 | TLV…
  TLV: tag(1) len(1) value
    0x11 app_version   ("1.3.0-moss")
    0x12 app_code      (u32 LE)
```

应答（眼镜 → App）：

```
7E 'M' 'O' 'S' 'S' | proto(1) | 0x81 | TLV…
    0x01 edition        字符串，例如 "Moss 扩展"
    0x02 firmware_ver   字符串
    0x03 build          字符串
    0x05 capabilities   u32 LE 位图
```

能力位：

| 位 | 含义 |
| --- | --- |
| 0 | Glassly 像素页 |
| 1 | 蓝牙 HID（音量 / 翻页 / 快门）— **暂缓，等社区方案开源后接入** |
| 2 | 自启恢复 |
| 3 | 自定义 OTA |
| 4 | 扩展协议 |

兼容规则：

- 原厂固件：1.8 s 内无应答 → `kind=stock`，界面只显示官方版本。
- 阶段 1 自建固件：对任意 `0x7E` 载荷回 ASCII `OURS-OK` → `kind=stage1`，不解析版本。
- 阶段 2 及以后：回上面的 TLV → `kind=moss`，按 `proto` 与能力位决定功能开关。
- **Glassly CFW（r111 及以后）**：不认 `0x7E` 前缀，会静默忽略。因此 `0x7E` 探测超时后
  追加一路 Glassly `QUERY`（只读、幂等），认到 `IDENT` → `kind=glassly`。
  此时 `capabilities` 保持 0：`IDENT` 的 `flags` 是 Glassly 特性集，**不是** Moss 位图，
  不能按 `MossCaps` 解释。镜屏本身走 `glassly/*`，与这条探测互不干扰。

App 侧实现：`MossFirmware.kt`；MCP 工具：`moss_firmware`。

## 5. Glassly 控制通道与 DIAG

控制帧（App → 眼镜）：`QUERY=1` / `PAGE_OPEN=2` / `PAGE_CLOSE=3` / `KEEPALIVE=4`。
应答（眼镜 → App）：`IDENT=0x11` / `DIAG=0x15` / `GESTURE=0x07`，另有 `ACK` / `NACK` / `PAGE`。

### DIAG（`0x15`）线格式

固件诊断应答。r111 发 **182 字节**；旧 revision 更短，App 按长度逐块放开——
基础头 21 字节即可解析，堆块需 39 字节，其后每块按上表的结束偏移判定，缺则属性为 `null`。

基础块（39 B）：

| 偏移 | 长度 | 字段 | 说明 |
| --- | --- | --- | --- |
| 0 | 1 | kind | 固定 `0x15` |
| 1 | 1 | source | 1 = RNLink RX 回调直发；2 = 由 LVGL 消息处理线程排队发出（证明线程跳转成立） |
| 2 | 4 | entry | 模块 RAM 入口地址，r111 = `0x1978e478` |
| 6 | 4 | ctx | 注册时传入的上下文指针 |
| 10 | 1 | uiModule | UI 模块句柄 |
| 11 | 1 | regRc | 注册返回码（i8） |
| 12 | 1 | sendRc | 发送返回码（i8） |
| 13 | 4 | timer | 定时器计数 |
| 17 | 4 | tick | 系统 tick |
| 21 | 4 | arena | 堆总量 |
| 25 | 4 | free | 空闲字节 |
| 29 | 4 | largest | 最大连续空闲块 |
| 33 | 4 | inuse | 已用字节 |
| 37 | 2 | storeKiB | 存储池 KiB |

追加块（按 revision 递增）：

| 偏移 | 长度 | 块 | 起始 revision | 布局 |
| --- | --- | --- | --- | --- |
| 39 | 12 | scene | 11 | `renders u32` `copies u32` `lastMs u16` `maxMs u16` |
| 51 | 7 | head | 13 | `events u32` `direction u8` `angle u8` `config u8`（0 未设 / 1 原厂生效 / 2 无监听 / 3、4 写入失败） |
| 58 | 6 | sensors | 16 | `pitch i16` `cfwHeadEvents u16` `set u8`（1 罗盘 / 2 头部 / 4 IMU）`rc i8` |
| 64 | 13 | neck | 17 | `probe` `pendingSuspend` `started` `resumed` `initialized` `handlers` `thresholdPending` `bound` `smState` 各 u8，`threshold f32` |
| 77 | 4 | mic | 102 | `mic u8` `rxMostUsed u8` `rxDropped u16` |
| 81 | 52 | micModes | 106 | 麦克风模式状态，App 只保留原始字节 |
| 133 | 34 | link | 107 | `interval` `latency` `timeout` `reports` `asked` `asks` `mtu` u16×7；`txPhy` `rxPhy` `rate` `boundFrames` `bits` `purged` u8×6；`q0Now` `q0Max` `q1Now` u16×3；`dropped u32`；`crownRemainder i16`；`crownDetentsDropped u16` |
| 167 | 15 | dsp | 108 | `captureFrames u32` `clock u32` `sent u16` `taken u16` `asked u8` `user u8` `level u8` |

`link.rate` = `0xFF` 表示当前没有生效的码率档位（`toJson()` 里写成 `"none"`）。

App 侧：`GlasslyWire.Diag`——基础字段 + 每个追加块一个可空属性，`toJson()` 供 MCP 用。
`GlasslyLink.onFrame` 收到 DIAG 记入 `lastDiag` 并回调 `onDiag`，**不进应答队列**：
DIAG 永远不会满足正在等待 ACK / PAGE / IDENT 的 `awaitReply`。
MCP 工具 `glassly_status` 在有 DIAG 时附带 `diag` 对象。

r111 台架实测（182 B）：`entry 0x1978e478`、`regRc 0`、`sendRc 0`、
`dsp frames 0 / clock 6912 / sent 4 / taken 4 / asked 0 / user 20 / level 19`。

## 6. 安全边界

- 不碰 BOOT2 / 验证块；OTA 只走应用层分片传输，写完先不 confirm，保留回滚。
- 提词器（0x14）与回滚机制共用底层字节，任何改动都不触碰该区域。
- 固件版本号、能力位都来自设备回报，不在代码里假设。