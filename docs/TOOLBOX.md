# 自制工具（Toolbox）

Moss 里的「自制工具」不是一个写代码的地方，而是**让 App 内 Agent 把一句话变成一张可交互的卡片页**。工具本身是纯数据（一份 JSON），页面由原生 Compose 渲染器画出来——所以装上的工具打开就有动画、有计时、能勾选，不需要下载、不需要联网、也不会执行任何第三方代码。

适用范围：计时、清单、打卡、记录、流程引导这一类「有结构的小应用」。写真代码、接外部 API、抓网页这类请求会被拒绝。

---

## 1. 一句话创建

在助手页说：

> 帮我做个训练计划，每个动作 4 组，组间 90 秒计时

App 内 Agent 的动作序列（固定三步，**不会跳步**）：

| 步骤 | 工具 | 是否落盘 | 是否有确认卡 |
| --- | --- | --- | --- |
| 1 | `toolbox_create` | 否，只校验 | 无 |
| 2 | `toolbox_install` | 是 | **有**，用户点确认才写 |
| 3 | `toolbox_item_add` | 是（只加内容条目） | 无 |

- `toolbox_create` 返回 `ok=false` 时带上结构化错误码，Agent 按错误改 JSON 重试，最多 2 次；仍失败就如实说没做成，不虚报。
- 想给**已装好**的工具「再加一个动作 / 再加一道菜」，只调 `toolbox_item_add`，不重建、不升版本。

> 这三个工具是 **App 内 Agent** 的，不在本机 MCP 端点里。外部 Agent 通过 MCP 能驱动眼镜显示，但不能替用户创建工具（写权限只留给屏幕前的人）。

---

## 2. 工具长什么样

一份工具 = `module.json`（结构与页面）+ `items.json`（内容条目）+ 运行状态。

```
files/tools/<toolId>/
  module.json     工具定义（安装时去掉 seedItems）
  items.json      内容条目（必须在包根，不在 data/）
  kv.json         运行状态：勾选、计数、组别打勾
  runs.json       动作调用流水（log / timer）
  meta.json       安装时间、来源
  manifest.json   包清单
  backup/v{n-1}/  每次升级前的上一版
```

### 2.1 顶层字段

| 字段 | 说明 |
| --- | --- |
| `schemaVersion` | 固定 `1` |
| `id` | 小写字母数字横线，`[a-z0-9][a-z0-9-]{0,31}` |
| `name` | 工具名（台前 tile 与桌面快捷方式用） |
| `subtitle` | 副标题，可选 |
| `accent` | `primary` 或留空 |
| `version` | 整数，每次改结构 +1 |
| `caps` | 声明用到的能力，决定台前图标与提示 |
| `screens` | 页面表，键是页面 id，`home` 必须是首屏 |

### 2.2 block（12 种，一期全支持）

| type | 作用 | 关键字段 |
| --- | --- | --- |
| `text` | 一段说明 | `label` |
| `card` | 详情卡 | `label` |
| `list` | 条目列表，来源是 items | `source` `filter` `action` `screen` |
| `checklist` | 勾选清单 | `keys` |
| `stepper` | 步进/循环引导 | `keys` |
| `timer` | 单个倒计时 | `timerId` `seconds` `label` `notifyOnComplete` |
| `progress` | 进度条 | `keys` `max` |
| `image` | 图片 | `source` |
| `button` | 动作按钮 | `label` `action` |
| `kv` | 键值信息行 | `keys` |
| `input` | 输入框 | `maxLength` `kind` |
| `sets` | **组别**：N 组打勾 + 每组计时 | `target` `max` `seconds` `label` |

`sets` 的约束：`target` 必填（写进 kv 的键前缀）；`max` 在 1–12 之间，越界报 `V5_SETS_RANGE`；`seconds` 在 1–7200 之间，越界报 `V5_TIMER_RANGE`。渲染出来是整卡头部「N / M 组」+ 逐行打勾，行内显示「计时 1:30」并起计时，状态写进 `kv.json` 的 `<itemId>.set.<n>`。

### 2.3 cap（6 种）与 action（4 种）

`caps`：`list` `checklist` `timer` `log` `reminder` `glass_display`

`action`：`open`（跳页面）、`timer.start`、`timer.stop`、`log`（记一条流水）

`caps` 只是声明，用来在台前给正确的字形（⏱ / 💧 / ✅ / 📋 / 🔔 / 🧩）；真正决定行为的是 block。

### 2.4 一个能跑的最小示例

```json
{
  "schemaVersion": 1,
  "id": "agent-demo",
  "name": "训练计划",
  "subtitle": "今天练背 · 每组 90 秒",
  "accent": "primary",
  "version": 3,
  "caps": ["list", "checklist", "timer", "log"],
  "screens": {
    "home": {
      "title": "今天练什么",
      "blocks": [
        { "id": "b_intro", "type": "text", "label": "点一个动作看细节，组间用 90 秒计时。" },
        { "id": "b_list", "type": "list", "source": "items", "action": "open", "screen": "detail" },
        { "id": "b_list_tue", "type": "list", "source": "items", "filter": "day=tue", "action": "open", "screen": "detail" }
      ]
    },
    "detail": {
      "title": "动作",
      "blocks": [
        { "id": "d_kv", "type": "kv", "keys": ["meta"] },
        { "id": "d_sets", "type": "sets", "target": "selected.state.done", "label": "组别", "max": 4, "seconds": 90 },
        { "id": "d_log", "type": "button", "label": "标记完成", "action": "log" }
      ]
    }
  }
}
```

---

## 3. 内容条目（items）

```json
{ "id": "u-1", "title": "硬拉", "meta": "4 组 × 8 次 · 60kg", "tags": ["day=tue"] }
```

| 字段 | 约束 |
| --- | --- |
| `id` | `[a-z0-9][a-z0-9-]{0,31}`，非法报 `I1_ID_INVALID` |
| `title` | 必填，≤ 40 字（`I2_TITLE_EMPTY` / `I2_TITLE_LONG`） |
| `meta` | ≤ 60 字（`I3_META_LONG`） |
| `tags` | ≤ 8 个、每个 ≤ 24 字（`I4_TAGS_LIMIT` / `I4_TAG_LONG`） |

规模上限：活跃条目 ≤ 500，含墓碑物理条目 ≤ 600，墓碑 ≤ 100。

**筛选与标签**：列表 block 写 `filter: "day=tue"` 时只显示带 `day=tue` 标签的条目。从这种列表点「＋ 加一条」新增条目，App 会自动把 `day=tue` 写进 `tags` 并在弹窗里提示「会带上标签：day=tue」，新条目当场就能出现在当前列表里。

---

## 4. 两条写通道，互不打架

| 谁写 | 标记 | 后果 |
| --- | --- | --- |
| Agent（`toolbox_item_add`） | `updatedBy=agent` | 不锁；下次 agent 再合并可以更新 |
| 用户手写 | `locked=true`、`updatedBy=user` | **Agent 的 merge 会跳过它**，永远不会被覆盖 |

- 用户在工具页点行尾「⋯」改条目：改完这条就归用户（`rev+1`、加锁），弹窗里会写「Agent 加的条目，改完就归你」。
- 用户点「删除」：写墓碑（`deletedBy=user`），Agent 复活不了。
- 手动新增的条目 id 自动编号 `u-1 / u-2 …`（跳过墓碑占用的号）。

---

## 5. 装到桌面：快捷方式与深链

- **钉桌面**：工具页头部「钉桌面」，或「我的工具」面板每行的第一个图标。
- **图标**：每个工具按自己的字形现画（深底圆 + 暖粉内圆 + 字形），桌面上 💧 和 ⏱ 一眼分得开。
- **深链**：`moss://tool/<toolId>`

```bash
adb shell am start -a android.intent.action.VIEW -d "moss://tool/agent-demo"
```

冷启动直达该工具页，按返回落在助手页，不经过眼镜页。

**两个要提前知道的行为**（都是 Launcher 的，不归 App 管）：

1. Launcher 把每次钉存成独立条目，同一个工具再钉会**多一个图标**而不是替换。所以 App 侧加了判断：已钉就不发请求，只提示「已经在桌面上了，要换图标先删桌面上那个」。
2. Launcher 按 shortcutId 缓存图标。老版本用 App 图标钉过的快捷方式，升级后图标不会自己变——**在桌面删掉旧图标，重新钉一次**才是新字形。

---

## 6. 一期不做的

- 组别计时不自动串行：每组手动点，不做「一组结束自动进下一组」。
- 运行状态不跨天分桶：勾选记录不由日期重置。
- 不推眼镜：工具只跑在手机端，不往镜片推页面。
- 不执行外部代码、不联网取数：工具是声明式数据，没有代码执行面。
- 精确闹钟走系统 `AlarmManager`，Android 14 起默认不授予，一期只做前台计时。