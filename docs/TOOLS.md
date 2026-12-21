# 工具清单

`tools/list` 是唯一权威来源（当前 32 个），本表用于快速判断「有没有现成工具」。所有工具都走同一个 MCP 端点，参数以 schema 为准。

前置条件：**FULL** = 需要眼镜完整连接（蓝牙 + RFCOMM 通道）；**本地** = 未连接也能跑，只做本地渲染/落盘。

| 工具 | 作用 | 参数 | 前置 |
| --- | --- | --- | --- |
| `nav_current` | 读取当前导航：转向、剩余距离、路名（来自手机导航插件，无导航时 status=IDLE） | `` | — |
| `lyrics_current` | 读取当前歌曲与歌词当前行 | `` | — |
| `music_current` | 读取正在播放的音乐：应用、歌名、歌手、专辑、进度、是否在播（来自系统 MediaSession，覆盖网易云/QQ音乐/Spotify 等） | `` | — |
| `music_control` | 控制正在播放的音乐：action = play / pause / toggle / next / prev | `action`* | — |
| `weather_now` | 按手机当前定位读实时天气：温度、天气描述、位置（Open-Meteo，不需要选城市也不需要连眼镜） | `` | — |
| `weather_pin` | 把某个城市设为天气城市并推到眼镜首页：取数、缓存、开启自动刷新（需要眼镜完整连接） | `city`* | FULL |
| `weather_push` | 把已缓存的天气卡重推到眼镜首页（需要眼镜完整连接） | `` | FULL |
| `firmware_push` | 推送固件。默认读取应用外部目录下的 firmware.zip。内置包自动识别版本，其他包需提供 version。可传预检返回的 sha256 锁定包内容。**必须先由用户在手机「固件升级」页对同一个包点「允许外部推送一次」**（10 分钟内有效，用一次即失效，眼镜断开也失效），否则返回 `FIRMWARE_CONFIRM_REQUIRED`；批准的包与 sha256 不一致返回 `FIRMWARE_CONFIRM_MISMATCH` | `path` `version` `sha256` `manifest_field` `slice_mode` `package_type` | FULL |
| `firmware_status` | 查询进度。installing 表示等待重启（最长 15 分钟），verifying 表示重连后核对版本，completed 表示系统版本和校验状态已确认。completed 不等于新固件已生效：`sameVersion=true` 时版本号证明不了什么，以 `proof`（confirmed / contradicted / pending / version_only / unproven）和 `outcome` 为准。`proof` 只认刷的那副眼镜在这次升级之后的应答，换一副眼镜连上不会改它；`served` 是成功写出给眼镜的分片字节数（`sent` 是交给链路的） | `` | — |
| `firmware_version` | 向眼镜查当前固件版本（0x09 type1），返回 OsVersion、应用版本与 Moss 扩展状态 | `` | FULL |
| `moss_firmware` | 检测 Moss 固件扩展（0xF0 0x7E）：返回自定义版本、协议版本与能力位；需眼镜完整连接 | `` | FULL |
| `firmware_cancel` | 停止本地会话。进入安装后仅停止等待确认，无法取消眼镜上的安装 | `` | — |
| `firmware_probe` | 校验包结构、清单、大小和逐项 MD5，返回整包 sha256，不发送任何帧 | `path` | — |
| `device_state` | 读取眼镜连接状态、当前显示页与导航/歌词快照 | `` | — |
| `display_line` | 在眼镜镜屏推送一行文本（走本应用显示仲裁器） | `text`* | FULL |
| `display_status` | 查询镜屏页是否打开、处于哪个页面 | `` | FULL |
| `memory_save` | 写入长期记忆（用户说记住某事时） | `text`* | — |
| `memory_search` | 检索长期记忆与历史记录 | `query`* | — |
| `todo_local_add` | 在手机本地添加待办（离线可用，不写眼镜） | `text`* `due` | — |
| `todo_local_list` | 列出手机本地未完成待办 | `limit` | — |
| `todo_local_done` | 把手机本地待办标记完成；id 可省，直接给 text 按内容匹配 | `id` `text` | — |
| `calendar_today` | 读手机系统日历今天的日程（需日历读权限） | `` | — |
| `calendar_search` | 按标题关键词搜索手机系统日历未来若干天 | `query` `days` | — |
| `calendar_add` | 在手机系统日历新建日程（需日历写权限，与现在相差超过400天会拒绝） | `title`* `start_time`* `end_time` `location` | — |
| `reminder_scan` | 立刻扫一遍日历提醒（20/5 分钟两档）并投进通知条 | `` | — |
| `reminder_status` | 提醒后台循环状态：是否在跑、跑了几轮、累计投了几条 | `` | — |
| `reminder_debug` | 用假事件验证提醒规则（inMinutes 表示多少分钟后开始） | `events` | — |
| `ticker_rotate` | 按 6 秒一格轮播通知条：歌词 + 最近通知排队，返回这一格该显示谁 | `lyric` `limit` `slotMs` | — |
| `notify_recent` | 读取本机最近捕获的通知（已过 6条/分钟限流与去重），含丢弃原因 | `limit` | — |
| `notify_clear` | 清空通知收件箱与计数器 | `` | — |
| `display_preview` | 把一帧渲染成 540x220 PNG（存到应用外部目录），不推眼镜，用于验版式 | `nav` `action` `distance` `road` `lyric` `next` `voice` `ticker` `name` | — |
| `display_frame` | 算镜屏仲裁结果（主区/通知条/遮蔽），不发帧 | `nav` `lyrics` `voice` `notify` | — |

带星号的参数为必填。返回值统一是字符串形式的结果，常见形态见 [AGENT-INTEGRATION.md](AGENT-INTEGRATION.md)。

> 自制工具的 `toolbox_create` / `toolbox_install` / `toolbox_item_add` **不在**这张表里：它们只属于 App 内 Agent，不通过 MCP 暴露。外部 Agent 想唤起已装的工具，用深链 `moss://tool/<id>`，见 [TOOLBOX.md](TOOLBOX.md)。

## 条件速查

- 需要连接（FULL）：display_line、display_status、weather_pin、weather_push、firmware_push、firmware_version、moss_firmware
- 未连接也能跑：display_preview、display_frame、firmware_probe、firmware_status、firmware_cancel，以及其余全部本地工具
- 只读可轮询：device_state、nav_current、lyrics_current、music_current、display_status、firmware_status、reminder_status、notify_recent、todo_local_list
