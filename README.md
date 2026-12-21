# Moss（OpenLens）· 雷鸟 iO 旁听助手

把雷鸟 iO 智能眼镜接到本机 AI：镜片滚动字幕、导航/歌词 HUD、语音唤醒对话、固件升级、设备设置，以及一个只监听本机的 MCP 端点，让任何外部 Agent 直接驱动眼镜。

本项目源自作者此前的 Android 实验工程 **OpenRayneo**（未单独公开发布），沿用其蓝牙/SPP 连接层、协议编解码与基础界面代码；1.x 版本沿用其包名 `com.openrayneo.android`，**2.0 起改为 `com.moss.lens`**（与 1.x 老包并存、互不覆盖，数据目录不互通）。自 2026-12-17 首个公开版本起，仓库由本项目独立演进，产品名 **Moss**。本仓库新增的是本机 Agent、语音链路、镜屏仲裁、设备设置与自建固件扩展。

> 同名的 [OpenRayneo](https://github.com/Tobi1chi/OpenRayneo) 仓库是**另一件东西**——macOS 蓝牙桥（Swift），不是本工程的安卓底座，代码也不相通。
>
> 当前版本 `2.0.2-moss`（versionCode 52）。Debug 包名 `com.moss.lens.debug`。**2.0 换了包名**：与 1.x 老包 `com.openrayneo.android.lens` 并存、互不覆盖，但数据不互通——装 2.0 等于全新安装，建议先卸载 1.x（两者同时开后台常驻会抢同一个 MCP 端口）。
>
> ⚠️ **动手前先读 [风险声明](#风险声明)**：仓库与 APK 里都带着自建固件包（原厂 1.0.8.13 + Moss 扩展），**一次真机都没刷过**；刷机可能变砖且掉保修，录音转写需自行合规。

## 下载安装（免打包）

不想装 Android SDK 和 Gradle 的，直接取预编译包：

**https://github.com/X-EVA/moss-io-lens/releases/latest**

| 项 | 值 |
| --- | --- |
| 文件 | `moss-2.0.2-moss.apk`（约 101.8 MiB，含内置固件包） |
| 版本 | `2.0.2-moss`（versionCode 52） |
| 包名 | `com.moss.lens.debug`（2.0 新包名；1.x 为 `com.openrayneo.android.lens`） |
| 最低系统 | Android 12（compileSdk 36） |
| 架构 | arm64-v8a |
| SHA-256 | `3a035398a6836cc3a482072758b4965ccb340f363246157bc3fc1b8e20e66c7d` |

```bash
# 校验
sha256sum moss-2.0.2-moss.apk
# 安装（手机开 USB 调试）
adb install -r moss-2.0.2-moss.apk
```

三点必须说清楚：

1. **这是 debug 签名包**。可以直接装、可以直接用，但**不能覆盖安装官方原版 App**（签名不同），也不能用于上架。自己出正式包请按下面的「构建」自签名。
2. **107 MB 里大半是调试版未压缩的 dex（约 62 MB）、arm64 原生库（约 30 MB，onnxruntime + sherpa-onnx）和内置固件包（11 MB）**。自己开 R8 编译能小很多，这里优先保证「下载就能装、装了就能跑」。
3. **APK 里没有任何 API Key、Token 或语音大模型**。模型 Key 要你在 App 里自己填，识别/说话人/分段三个模型要自己下（见「装好之后要自己做的三件事」）。

## 能做什么

- **镜屏字幕**：语音识别结果按增量后缀推送到镜片，避免重复叠字；540×220 页面常驻刷新。
- **导航 + 歌词 HUD**：从本机 3081 数据源渲染到镜片或 0x14 提词器页，路口箭头、剩余距离、当前句与下一句。
- **语音对话**：Silero VAD 断句 → GTCRN 降噪 → SenseVoice 终稿 / 流式 Zipformer 或 Paraformer 中间态 → 本机 Agent 或自带模型 API 回答 → 语音与字幕回推。一轮回答输出完、20 秒内没有新内容也没碰屏幕，语音面板自己收起。
- **设备设置**：亮度、显示高度/距离、抬头唤醒角度、自动休眠、头控、旋钮、语音唤醒词、语言、隐私开关、单位，全部走官方 0x0F 协议。
- **固件**：官方 OTA（0x09）、版本查询、包体预检；设置 → 固件升级里可选包、本地预检（不连眼镜也能跑）、确认后推给眼镜（页首就是风险声明，推送前必须勾选确认）。**APK 内置一份自建包**，点「使用内置包」即可，不用自己找包。Moss 自建扩展用 0xF0 自定义握手查询固件版本与能力位。包本体与说明见 [firmware/](firmware/)。
- **对外接口**：本机 MCP 端点（`127.0.0.1:3090/mcp`）暴露 32 个工具，外部 Agent 读一份文档即可操作眼镜。
- **自带模型**：任何 OpenAI 兼容的 `base_url + model + key` 都能填进来，支持备用链；Key 用 Android Keystore 加密保存在本机。
- **自制工具**：一句话做一个自己的小应用（计时、打卡、清单、训练计划…）。工具是声明式 JSON，原生渲染，不执行第三方代码；可手动加条目、可钉到手机桌面、可被 `moss://tool/<id>` 唤起。见 [docs/TOOLBOX.md](docs/TOOLBOX.md)。
- **记忆**：说一句「记住…」就存进长期记忆；每轮对话按小时归档，随时回看。
- **后台常驻**：前台服务 + `START_STICKY`，划掉任务卡、锁屏、切后台之后 Agent / MCP / 眼镜连接 / 工具计时继续跑；默认开，设置 → 后台运行 可关，并可一键加入电池优化白名单。
- **界面**：莫奈柔光一套令牌，浅色/深色双主题；四个 Tab（助手 / 眼镜 / 记忆 / 设置），二级页共用同一个顶栏。返回是逐层回退：模块页、功能全景、眼镜设置、工具页、语音面板都先回上一级，非「眼镜」Tab 先回首页，只有停在「眼镜」页且没有浮层时才退出 App。

## 界面

截图全部来自 `lens34` 模拟器（Android 14），**没有连接真机**——所以图里「未连接」「待真机」的标注是真实状态，不是文档偷懒。

| 眼镜页（浅色） | 眼镜页（深色） |
|---|---|
| ![眼镜页浅色](docs/screens/glasses-light.png) | ![眼镜页深色](docs/screens/glasses-dark.png) |

眼镜页自上而下只回答两个问题：「连上了吗」和「把它调一下」。亮度滑块松手才下发（300ms 合并），画面高度/距离写入后由眼镜回读确认。

| 模块宫格（浅色） | 模块宫格（深色） |
|---|---|
| ![宫格浅色](docs/screens/grid-light.png) | ![宫格深色](docs/screens/grid-dark.png) |

宫格固定八项：导航 / 全天智记 / AI笔记 / 录音 / 实时翻译 / 天气 / 通知 / 音乐。**提词器不在其中**（见风险声明），日程与邮件归「更多模块」。已接通的四项点一下走真实工具，结果翻成一句人话；没接通的标「待接」，不摆假按钮。

| 助手页 | 记忆页 |
|---|---|
| ![助手页](docs/screens/assistant.png) | ![记忆页](docs/screens/memory-light.png) |

| 设置页（浅色） | 设置页（深色） |
|---|---|
| ![设置页浅色](docs/screens/settings-light.png) | ![设置页深色](docs/screens/settings-dark.png) |

设置页里的 MCP Token 默认只显示末四位，完整串走「复制 URL + Token」。

| 眼镜设置 | 固件升级（浅色 / 深色） |
|---|---|
| ![眼镜设置](docs/screens/device-settings.png) | ![固件升级浅色](docs/screens/firmware-light.png) ![固件升级深色](docs/screens/firmware-dark.png) |

固件页第一屏就是完整风险声明，不折叠、不用滚动；未勾选或眼镜未连接时「确认推送」不可用。

## 自制工具（Toolbox）

说一句「帮我做个训练计划，每个动作 4 组，组间 90 秒计时」，App 内 Agent 会产出一份声明式 JSON（`module.json`），校验通过后落盘安装，然后由原生 Compose 渲染器画成页面。工具是**数据不是代码**：装上的工具能勾选、能计时、能加条目，但不会执行任何外部代码，也不联网。

| 组别 + 条目标签 | 从列表直接加一条 |
|---|---|
| ![组别](docs/screens/toolbox-sets.png) | ![加一条](docs/screens/toolbox-add.png) |

| 全部工具面板（每行可钉桌面） | 钉到桌面（每个工具一种字形） |
|---|---|
| ![面板](docs/screens/toolbox-sheet.png) | ![字形](docs/screens/toolbox-icon.png) |

要点：

- **12 种 block / 6 种 cap / 4 种 action**，从纯文本到「N 组打勾 + 每组计时」都有原生实现；schema 版本 `1`。
- **两条写通道**：Agent 用 `toolbox_item_add` 加内容（不锁、不弹确认卡）；用户手动加的条目 `locked=true`，Agent 的合并会跳过，改不回来。
- **筛选自动打标签**：列表带 `filter: day=tue` 时，从该列表新增的条目会自动带上 `day=tue`，加完就在当前列表里。
- **装到桌面**：工具页或工具面板一键钉桌面，图标按工具字形现画；深链 `moss://tool/<id>` 冷启动直达。
- 完整 schema、条目上限、错误码、已知边界都写在 [docs/TOOLBOX.md](docs/TOOLBOX.md)。

## 装好之后要自己做的三件事

APK 里不带大模型，也故意不做首次启动的弹窗引导——说明写在文档里，装的人自己选要不要，应用本身不背着这些负担。

1. **按需下载语音模型**：设置 → 语音模型。识别（SenseVoice，240 MB）、说话人（CAM++，28 MB）、分段（pyannote，6 MB）各自一个按钮，可下载可删除；人声检测与降噪两件小模型随包内置。不装识别模型就只有云端转写，不装 CAM++ 就只分段不认人，其它功能不受影响。
2. **填模型 API**：设置 → 模型 API，填任意 OpenAI 兼容的 `base_url / model / key`，可加备用链。Key 用 Android Keystore 存在本机，不上传。
3. **（可选）接管 Agent**：设置 → MCP 接入，复制 `URL + Token`，把地址给你的外部 Agent。接法见 [docs/AGENT-INTEGRATION.md](docs/AGENT-INTEGRATION.md)。

配对眼镜走应用内现有的五步引导（蓝牙配对没法在文档里完成），其余设置项在“设置 → 眼镜设置”里，与官方 App 一一对应。

## 后台运行（常驻）

旁听助手不是“打开才干活”的应用：Agent 回复、本机 MCP 入口、眼镜连接、工具计时都需要在锁屏、切后台、甚至划掉任务卡之后继续跑。所以它默认是一个**前台服务**。

| 项 | 行为 |
| --- | --- |
| 默认状态 | 打开 App 即起前台服务，通知栏常驻一条「Moss」通知 |
| 划掉任务卡 | 界面消失，服务继续；`START_STICKY`，被系统杀掉会自己回来 |
| 切后台 / 锁屏 | 眼镜连接、MCP `127.0.0.1:3090`、Agent 轮次、工具计时继续 |
| 关掉常驻 | 设置 → 后台运行 → 后台常驻；关掉后只在界面存活期间工作，切后台可能被回收 |
| 电池优化 | 设置 → 后台运行 → 加入白名单（走 `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`），减少 Doze 掐轮次 |
| 想彻底停 | 通知栏那条 Moss 通知上的「停止服务」，或用设置里的开关 |

实现上：服务在 `BridgeService`，前台类型是 `connectedDevice`（有附近设备权限时）或 `specialUse`（没给蓝牙权限时的待机模式）；只绑定不启动的旧行为已经去掉，因为那种模式下界面一被回收服务就散。

各家 ROM 的省电策略不统一：小米 / OPPO / vivo 这类还需要在系统设置里额外允许「自启动」「后台运行」，否则服务仍可能被清理。

## 自建固件包（firmware/）

仓库里和 APK 里各带一份同一份包：**Moss 自建固件 1.0.8.13-r111**（原厂 1.0.8.13 整包，`nuttx_ap.bin` 换成含 Glassly r111 完整 CFW 模块的版本）。

| 项 | 值 |
| --- | --- |
| 文件 | [`firmware/moss-firmware-1.0.8.13-r111.zip`](firmware/moss-firmware-1.0.8.13-r111.zip) |
| 体积 | 11,400,541 B（约 10.9 MiB） |
| SHA-256 | `24e898f0888e6a15e671e5ae433b93de18e8b6026d05987a320fe4a251492617` |
| 结构 | Strix OS OTA 包：根目录 `OtaFileInfo.json` + `nuttx_ap.bin` / `nuttx_bth.bin` / `nuttx_apc1.bin` / `nuttx_ota.bin` / `hifi.bin` / 各 `nand_*` 分区镜像 |
| 主镜像 | `nuttx_ap.bin` 9,501,696 B，MD5 `81ee20f6d8c2355b7dd9aab1ad8b615c`，SHA-256 `7d9a7ce1…d279bc8` |
| 与原厂的关系 | **其余 22 个文件与原厂 1.0.8.13 逐字节一致**（包内共 23 个文件 + 清单）；清单只改了 `nuttx_ap.bin` 的 `Size` / `Md5` 两项 |
| 模块 | Glassly CFW，**119,960 字节**，身份串 `GLASSLYCFW-IO/111`（上游 [tetramo-labs/glassly-cfw](https://github.com/tetramo-labs/glassly-cfw)，MIT，见 [firmware/THIRD-PARTY-NOTICES.md](firmware/THIRD-PARTY-NOTICES.md)） |
| 构建 | 原厂整包替换 `nuttx_ap.bin` 后重算清单打包。**r111 模块本身的构建过程未在本仓库留档**——`lens-native` 的 `patches/` 无 1.0.8.13 符号表，仓库里的补丁清单是从成品反推的。明细见 [firmware/README.md](firmware/README.md) |
| 台架 | Renode smoke test 11 项全 PASS（配对 / IDENT / DIAG / PAGE / RASTER 双眼像素 1.0 / 手势）；**真机一次没刷过** |

**两种用法，效果完全一样：**

1. **App 内置**（推荐给测试者）：设置 → 固件升级 → 「使用内置包」→ 「本地预检」（只校包，不连眼镜）→ 「开始推送」→ 勾选风险确认。包从 APK assets 解到应用私有目录，之后走的是和手动选包同一条代码路径。
2. **自己选包**：把 zip 拷到手机，页面上「选择其他固件包」导入。

传完不会自动装完：眼镜自己重启进校验页，别关蓝牙、别离开眼镜。

| 内置包入口 | 推送前确认 | 本地预检（不连眼镜） |
| --- | --- | --- |
| ![内置包](docs/screens/firmware-builtin.png) | ![确认弹窗](docs/screens/firmware-confirm.png) | ![本地预检](docs/screens/firmware-probe.png) |

### 2.0 改了什么

**包名换了（breaking）**：`com.openrayneo.android` → `com.moss.lens`，debug 后缀 `.lens` → `.debug`，对外包名从 `com.openrayneo.android.lens` 变成 `com.moss.lens.debug`。

- 与 1.x 老包**并存、互不覆盖**，但数据目录不互通：7 个 SharedPreferences、`brain_memory.jsonl`、录音全部在新包里是空的——装 2.0 等于全新安装，需要重新填 Key、重新授权、重新下语音模型。
- **建议先卸载 1.x**：两个包都开后台常驻会抢同一个 MCP 端口（3090），2.0 会起不来（设置页会写明原因）。
- 保持不动：发给眼镜 / PC helper / DSH 的协议字段（`appId=com.openrayneo.bridge`、`appName`、`vendor`、`owner`、`createdFor`、`clientInfo`）、Keystore alias、release 签名密钥——这些是对外契约，改了会连带眼镜侧和外部工具一起坏。

修掉的缺陷：

| 症状 | 原因 | 改法 |
| --- | --- | --- |
| 进 App 后滑屏返回直接回桌面 | 首页（眼镜页）没有兜底 `BackHandler`；启动屏那 0.8 秒同样裸奔 | 首页改成 2 秒内再按一次才退出，Toast 提示；启动屏期间同样拦截 |
| release 包下自己的常驻通知会被再投一次到镜屏 | `NotifyHub` 把自己的包名写死成 debug 包名 | `NotifyListener` 连上时填实际包名 |
| 拿到 logcat 就能冒充本机 Agent | `LocalAgentServer` 启动时把 Bearer 令牌明文打进日志 | 只留后 4 位 |
| 1.x 与 2.0 并存时外部 Agent 连不上，且看不出为什么 | MCP 绑端口失败只写日志 | 失败原因挂到设置页 MCP 卡片 |

用户可见的产品名（界面文案、眼镜待机标题、日志 tag）统一从 OpenRayneo 改成 Moss。

验证：155 单测 0 失败；lint 0 Error / 82 Warning / 5 Hint；模拟器上与 1.x 并存安装、启动无崩溃；返回键逐页走查（固件页→设置页、助手页→眼镜页、记忆页→眼镜页、首页双击才退）；MCP 鉴权契约（无 token 401 / GET 405 / 错路径 404）；切后台与锁屏后 MCP 仍在监听；固件页内置包预检通过（23 文件 / 19,965,046 B / 目标 1.0.8.13），163 B 假包被拦在准备阶段。

其中 16 项是**假眼镜回路测试**（`FakeGlasses`）：把蓝牙换成内存管道，其余走真实路径——真实内置固件包、真实帧编码、真实分片与文件 IO，由一个 0x09 协议对端按 preflight 顺序应答、主动索要版本/清单/分片、收齐后核对 MD5。

- 守规矩的对端（7 项）：23 个文件逐字节到达对端、preflight 顺序、zip 直装、同 MD5 keep 不传、preflight 失败不发任何固件字节、对端报错中止。
- 不守规矩的对端（9 项）：首片重传、倒序索要、超上限/清单外/负偏移索要（都被拒绝且一个固件字节没发）、每片谎报进度、preflight 中途报错、重复发安装信号、传输中途断线、取消后收帧。

它验证的是 **App 发出去的每一帧、每一个字节都对**。

**仍然没有设备验证的是眼镜那一侧**：真实写入、重新上电后能否起来、DSP 加载。软件侧已经测到头，固件能不能真刷进去仍需有人拿眼镜试。

### 2.0.1：Glassly DIAG 全量解析

2.0 只解了 DIAG 的 `source` / `uiModule` / `tick` 三个字段，其余全躺在 `raw` 里，
而且 `GlasslyLink.onFrame` 收到 DIAG 直接 `return`——固件诊断一个字节都读不出来。
2.0.1 把这条线补完：

- `GlasslyWire.Diag` 按 lens-native `PROTOCOL.md` 解全 182 字节：基础块 39 B
  （entry / ctx / regRc / sendRc / timer / 堆四项 / storeKiB），
  以及 scene、head、sensors、neck、mic、micModes、link、dsp 八个追加块。
  追加块按长度逐个放开，旧 revision 的短包照样能解析，缺的块属性为 `null`。
- `GlasslyLink` 收到 DIAG 记入 `lastDiag` 并回调 `onDiag`，**不进应答队列**——
  DIAG 永远不会满足正在等待 ACK / PAGE / IDENT 的 `awaitReply`。
- MCP 工具 `glassly_status` 在有 DIAG 时附带 `diag` 对象，App 日志打一行摘要。
- 线格式与字段语义写进 [docs/PROTOCOL.md §5](docs/PROTOCOL.md)。

验证：159 单测 0 失败（新增 4 项 DIAG 用例：182 字节全块解码、旧 revision 短包、
每个块恰好在其 revision 边界出现、20 字节包不被认成 DIAG）；
lint 0 Error / 82 Warning / 5 Hint，与基线一致。

r111 台架实测样本（182 B）：`entry 0x1978e478`、`regRc 0`、`sendRc 0`、
`dsp frames 0 / clock 6912 / sent 4 / taken 4 / asked 0 / user 20 / level 19`。
**真机仍未验证**——DIAG 的解析结果只在台架与单测里核对过。

### 2.0.2：合并 PR #2 的独立审查修复

2.0.1 发布后收到一份独立审查（[PR #2](https://github.com/X-EVA/moss-io-lens/pull/2)，23 文件 / +1282 −110 / 8 提交），
2.0.2 原样合入。审查只修**能在 JVM 上复现或能用单测钉住**的问题，其余只列不改。

| # | 问题 | 后果 | 修法 |
| --- | --- | --- | --- |
| 1 | `GlasslyLink.close()` 置了一个只进不出的 `closed` 标记 | 镜屏关一次就再也开不了，固件页的身份探测跟着失效，直到服务重启 | `close()` 只结束当前会话；IDENT 带连接序号，只认当前这条连接上问到的 |
| 2 | **「完成」没有证据** | 内置包与原厂同为 1.0.8.13，眼镜一个字节都没要、直接报「开始安装」，重连后回报同一版本号，App 显示 `completed` | 同版本且没有一段数据成功写出 → `failed`；`completed` 后另给结论 `proof`：内置包必须以 `GLASSLYCFW-IO/111` 应答才算 `confirmed`，没应答是 `contradicted`，还没问到是 `pending`；结论绑定到**刷的那副眼镜** |
| 3 | 装的时间一长就报「安装结果未知」 | 升级会话等重启 240 秒，自动重连三次（约一分钟）后就不再找眼镜 | type9 时定 15 分钟截止时刻，升级会话与自动重连共用；链路抖动不续期；取消升级同时撤销延长 |
| 4 | 外部 Agent 可绕过手机上的风险确认直接推固件 | 拿到 MCP 令牌就能调 `firmware_push`，固件页「读风险、打勾」全被跳过 | 外部推送须先在固件页对**同一个包**点「允许外部推送一次」（绑 SHA-256、10 分钟、用一次或断开即失效）；`toolbox_*` 在入口拒绝。App 自己的推送不受影响 |
| 5 | `LocalAsr.finish()` 多减一次计数 | 还在解码的最后一句被当成已结束丢掉 | 修计数；`ConversationController` 里原有的「收尾两次」一并加判断 |
| 6 | 固件准备共用缓存目录 | 服务重建时旧的解压可能写进新会话已校验的文件 | 每次准备用独立缓存目录 |
| 7 | `MossFirmware` 探测 | 旧连接的探测结果写给新连接；`busy` 会卡死 | 按连接区分；`busy` 不再卡死 |
| 8 | 固件页 | 换包后仍显示上一个包的结论；`1.0.8.130` 被当成 `1.0.8.13`；确认框不能滚动 | 按完整版本号比较、换包清结论、确认框可滚动 |

**独立复核**（在未修改的 `9de136e` 上跑 PR 的新测试）：`GlasslyLinkTest` 3 个用例中 **2 个失败**
（`aClosedLinkServesTheNextSession`、`closingASessionForgetsWhatTheLastGlassesSaid`）——
镜屏关闭后无法再开是真实缺陷，不是恒真测试。

验证：182 单测 0 失败（基线 159，新增 23 项）；lint 0 Error / 82 Warning / 5 Hint。

**仍然没有解决、需要知悉的**（PR 原文照录）：

- type9 之后、真正重启之前的一次链路抖动：眼镜不回报启动次数，手机分不出抖动和重启，会话会提前结束。要根治需要固件侧给一个启动计数。
- 跨版本刷入（眼镜不在 1.0.8.13 上）：安装器要做分区迁移，这条路径没有任何台架或真机证据，现在只在确认框里提示。
- `FakeGlasses` 与 App 共用同一个 `ProtocolCodec`：编解码若两边一起错，模拟测试发现不了。
- `BridgeService` / `ConnectionSupervisor` / `GlasslyController` 的接线依赖 Android 类，仓库没有 Robolectric，只有走查。
- `OtaController.cancel()` 不通知眼镜，眼镜可能停在传输页。
- **真机安装、真机启动、长期稳定性：都没有验证。**

## 构建

前置：JDK 17、Android SDK 36（build-tools 36.0.0）、NDK 可选。

```bash
# 1. 取 sherpa-onnx AAR 与两件内置小模型（VAD 644 KB、GTCRN 536 KB）
bash scripts/prepare-android-voice.sh

# 2. 编译
./gradlew :app:assembleDebug        # 产物 app/build/outputs/apk/debug/app-debug.apk
```

识别、说话人、分段三个大模型不进 APK，装好后在应用里按需下载。脚本只负责能编译的最小集合，`OPENRAYNEO_VOICE_MODELS_ONLY=1` 可跳过重新拉 AAR。

`local.properties` 里的 `sdk.dir`、签名材料与 Key 一律不入库。

## 目录

```
app/src/main/java/com/openrayneo/android/
  BridgeService.kt          连接状态机、显示仲裁、工具注册、MCP 接线
  GlasslyWire/Link/Controller.kt  业务通道 0xF0 的分片、序号与页面绘制
  GlassesDisplay.kt         镜屏 20×5 网格与像素页
  GlassesVoiceTransport.kt  0x0D 语音上下行（增量字幕）
  LocalAsr.kt / SpeechDenoiser.kt / ConversationASR.kt  语音链路
  GlassesDeviceSettings.kt  0x0F 设备设置
  OtaController.kt          0x09 固件升级（客户端，UI 在 newui/FirmwareScreen.kt）
  MossFirmware.kt           0xF0 0x7E 自建固件握手（版本/能力位）
  McpServer.kt              本机 MCP（JSON-RPC over HTTP，Bearer 鉴权）
  GlassesArtwork.kt         产品展示（单张静态图，无实时渲染）
  VoiceModelStore.kt        语音模型的按需下载、删除与路径解析
  local/toolbox/            自制工具引擎：schema 校验、落盘、增量合并、深链与桌面快捷方式
  newui/                    Moss 视觉层
    theme/                  莫奈令牌（浅/深两套）与主题包装
    kit/                    基础组件：柔光底、卡片、状态胶囊、二级页顶栏
    shell/                  四个 Tab 的壳（浮动 dock / 宽屏左侧栏）
    pages/                  助手 / 眼镜 / 记忆 / 设置四个一级页
    DeviceSettingsScreen.kt 眼镜设置（0x0F）
    FirmwareScreen.kt       固件升级（0x09，含风险门禁）
    CapabilityScreen.kt     功能全景（工具清单与真实调用）
    TalkSheet.kt            底部麦克风浮层（回答输出完 20 秒自动收起）
docs/                        接入文档、API 说明、工具清单、协议摘要、界面截图
docs/screens/                界面截图（模拟器，未连接真机）
```

## 文档

- [docs/AGENT-INTEGRATION.md](docs/AGENT-INTEGRATION.md)：给别的 Agent 看的接入说明（连接、鉴权、调用示例、推荐流程）。
- [docs/TOOLS.md](docs/TOOLS.md)：32 个 MCP 工具的清单与参数要点。
- [docs/TOOLBOX.md](docs/TOOLBOX.md)：自制工具（block / cap / action、条目上限、错误码、双写通道、深链与桌面快捷方式）。
- [docs/API.md](docs/API.md)：自带模型 API、语音模型、本机接口一览。
- [docs/PROTOCOL.md](docs/PROTOCOL.md)：帧格式、各业务通道用途、0xF0 Moss 扩展规范。

## 隐私

- 模型 Key 只存在本机 Keystore，不上传、不入库；换机需重填。
- 语音识别默认全离线；只有你配置的模型接口会收到转写文本。
- MCP 只绑定 `127.0.0.1`，需要 Bearer Token；跨设备请用 `adb forward` 自行打隧道。

## 风险声明

**先看清楚再动手，本项目没有任何担保。**

- **固件包是自建且未验证的。** 仓库与 APK 里都分发自建固件包（原厂 1.0.8.13 整包，`nuttx_ap.bin` 含 Glassly r111 模块），它是从原厂镜像改出来的，**没有在真机上刷过一次**。台架（Renode）上验到的是「能启动、Glassly 通道能应答、像素页能渲染」，但台架**不建模**刷写后的重启、recovery installer 与 OTA 校验——那部分只能真机验。刷它很可能变砖、掉保修、甚至进不去恢复模式，官方没有公开回滚通道，能不能刷回原厂包本项目不保证。包体、校验值与来源见 [firmware/README.md](firmware/README.md)。
- **刷写后果自负。** App 在推送前会弹窗要求勾选确认，点下「确认推送」之后，设备损坏、数据丢失、保修失效及由此产生的任何后果，全部由刷写者承担，与本项目作者无关。
- **协议是逆向得来的。** 帧格式、通道号、`0xF0` 扩展都来自对 1.0.8.13 的静态分析与抓包，官方一次 OTA 就可能让全部假设失效。不要把它当成稳定接口依赖。
- **旁听与录音的合规责任在使用者。** 会议、课堂、通话的录音与转写，各地法律对"告知/同意"的要求不同；录制他人语音前请自行取得同意，不要把本工具用于取证、监控或任何未经许可的窃听场景。
- **转写结果有误差。** SenseVoice 是通用模型，人名、术语、方言、强噪声下都会错，**不能**作为医疗、法律、财务等决策依据。
- **数据流向由你的配置决定。** 默认全离线；一旦填入云端模型接口，转写文本会发往你指定的服务商，隐私边界随之外移，这部分风险与本项目无关。
- **商标与外观。** "雷鸟""RayNeo"及产品外观归雷鸟创新所有，本项目与雷鸟无隶属、无授权、无支持关系，界面里的产品图仅用于识别设备型号。

本项目以 Apache-2.0 提供，按"现状"分发，不附带任何明示或默示担保；因使用本项目造成的设备损坏、数据丢失、法律纠纷或其他损失，作者不承担责任。**不认同以上任一条，请不要使用。**

## 许可证与致谢

本仓库代码以 Apache-2.0 发布，见 [LICENSE](LICENSE) 与 [NOTICE](NOTICE)。包名与部分连接层代码源自作者此前的 Android 工程 OpenRayneo（未单独公开），版权与许可是同一版权人，见 NOTICE 的「代码来源」；语音链路依赖 sherpa-onnx、Silero VAD、SenseVoice、GTCRN、campplus 等开源模型，界面里的产品图 `rayneo_io_hero.png` 仅用于本项目的产品展示，不代表雷鸟官方授权。

本项目与雷鸟创新（RayNeo）无隶属关系，固件改动仅供个人研究，刷写风险自担。


