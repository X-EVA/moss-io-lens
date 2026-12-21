# 给其他 Agent 的接入说明

这份文档写给「另一个 Agent」而不是人。读完应能自己完成：发现 Moss 端点 → 鉴权 → 列工具 → 驱动雷鸟 iO。示例是可直接跑的 HTTP/JSON-RPC，不依赖任何 SDK。

## 1. 端点

Moss 在手机内部跑一个只监听本机的 MCP 服务：

| 项 | 值 |
| --- | --- |
| 地址 | `http://127.0.0.1:3090/mcp`（手机上）；跨设备用 `adb forward tcp:13090 tcp:3090` 后走 `http://127.0.0.1:13090/mcp` |
| 方法 | `POST`，`Content-Type: application/json` |
| 鉴权 | `Authorization: Bearer <token>`，token 在 App「设置 → 对外接口」里复制 |
| 协议 | MCP over HTTP，方法：`initialize`、`notifications/initialized`、`ping`、`tools/list`、`tools/call` |
| 体量 | 请求体上限 64 KB；只接受本机回环连接 |

Token 每次安装重新生成，别硬编码。取法：手机 App → 设置 → 「复制 URL + Token」。没带或带错 Token 一律 `401`。

服务端不强校验握手顺序：跳过 `initialize` 直接 `tools/list` 也能用。但按上面的顺序走兼容性最好，别的 MCP 客户端默认就是这么发的。

## 2. 最小可用序列

```bash
TOKEN=<粘贴 token>
ADDR=http://127.0.0.1:13090/mcp

# 1) 握手
curl -s $ADDR -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d '{
  "jsonrpc":"2.0","id":1,"method":"initialize",
  "params":{"protocolVersion":"2024-11-05","clientInfo":{"name":"my-agent","version":"0.1"}}}'

# 2) 握手完成通知（无 id，服务端返回 202 空响应）
curl -s $ADDR -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d '{
  "jsonrpc":"2.0","method":"notifications/initialized"}'

# 3) 列工具
curl -s $ADDR -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d '{
  "jsonrpc":"2.0","id":2,"method":"tools/list"}'

# 4) 调工具
curl -s $ADDR -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d '{
  "jsonrpc":"2.0","id":3,"method":"tools/call",
  "params":{"name":"device_state","arguments":{}}}'
```

`tools/call` 返回 `{"content":[{"type":"text","text":"<JSON 字符串>"}]}`，业务字段在那个 JSON 字符串里，先解析再判断。

Python 版：

```python
import json, urllib.request

class Moss:
    def __init__(self, url, token, timeout=30):
        self.url, self.token, self.timeout, self.n = url, token, timeout, 0

    def rpc(self, method, params=None):
        self.n += 1
        body = json.dumps({"jsonrpc": "2.0", "id": self.n, "method": method,
                           "params": params or {}}).encode()
        req = urllib.request.Request(self.url, body, {
            "Authorization": f"Bearer {self.token}",
            "Content-Type": "application/json",
        })
        with urllib.request.urlopen(req, timeout=self.timeout) as r:
            return json.loads(r.read())

    def call(self, name, **args):
        out = self.rpc("tools/call", {"name": name, "arguments": args})
        text = out["result"]["content"][0]["text"]
        return json.loads(text)
```

## 3. 先问状态，再动手

任何动作前先 `device_state`。返回里关键字段：

- `link`：`FULL` 才能推显示、读设置、升级固件；`BLE_ONLY` 只能做低带宽操作；`DISCONNECTED` 时所有设备工具会失败。
- `display`：当前镜屏页面描述；`nav` / `lyric` / `song`：最近一次快照。
- `mossFirmware`：`kind=stock|stage1|moss`、`protocolVersion`、`capabilities`。原厂固件没有 Moss 扩展，`moss_firmware` 会返回 `stock`，这不是错误。

推荐判定：

```text
if link != "FULL": 提示用户连接眼镜，别重试设备工具
elif mossFirmware.kind == "stock": 只用官方工具，别发 0xF0 自定义命令
else: 可以按 capabilities 使用扩展能力
```

## 4. 常用流程

**推一句话上镜片**

```python
m.call("display_line", text="会议 10:30 开始")
```

走显示仲裁器：正在导航或语音会话时可能被让位，返回里会说明结果；失败就退化成通知条，别抢。

**对话式回答**

```python
m.call("display_line", text=answer[:120])
```

镜片只放一行，长文本会滚动；需要整段结构用 `music_current`、`nav_current` 之类先取上下文，再自行组织。

**定时轮询（推荐 5–15 s）**

```python
import time
while True:
    s = m.call("device_state")
    if s["link"] == "FULL" and s.get("nav", {}).get("status") == "active":
        m.call("display_line", text=s["nav"]["text"])
    time.sleep(8)
```

**记忆与待办**

```python
m.call("memory_save", text="停车位 B2-118")
m.call("memory_search", query="停车")
m.call("todo_local_add", text="周五交材料")
m.call("todo_local_list")
```

**音乐**

```python
m.call("music_current")
m.call("music_control", action="next")   # play / pause / toggle / next / prev
```

**固件**

```python
m.call("firmware_version")     # 官方 0x09 版本 + 本应用版本 + Moss 扩展状态
path = "/sdcard/Android/data/com.moss.lens.debug/files/firmware.zip"
probe = m.call("firmware_probe", path=path)
if probe["stage"] != "ready":
    raise RuntimeError(probe.get("error") or "固件包未通过预检")
# 用户核对包来源和实际版本号并明确同意后，才可执行下面的推送。
# 同意要落在手机上：用户在「固件升级」页选同一个包，点「允许外部推送一次」（10 分钟内有效、只管一次，眼镜断开即失效）。
# 没有这一步，firmware_push 返回 FIRMWARE_CONFIRM_REQUIRED，不会向眼镜发任何升级帧。
# m.call("firmware_push", path=path, version=target_version, sha256=probe["sha256"])
m.call("firmware_status")
```

**唤起用户的自制工具（深链，不走 MCP）**

```bash
adb shell am start -a android.intent.action.VIEW -d "moss://tool/agent-demo"
```

工具由 App 内 Agent 创建（`toolbox_create` / `toolbox_install` / `toolbox_item_add`），**这三个工具不在 MCP 端点里**：外部 Agent 能读状态、能推显示，但不能替用户建工具、也不能改工具内容。要唤起已装的工具，只能发这条深链；工具 id 不对会落回助手页，不会报错。schema 见 [TOOLBOX.md](TOOLBOX.md)。

## 5. 约束与坑

- **只监听回环**：不经 `adb forward` 或本机进程访问不到；不要尝试改成对外监听。
- **一次一个显示所有者**：镜屏是单页资源，导航/语音/通知会互相让位。连续 `display_line` 请 ≥1.5 s 间隔，否则会被节流丢弃。
- **工具会失败，不要盲重试**：`link` 不是 `FULL` 时直接失败是设计行为；连续失败三次就停下问用户。
- **固件工具不可逆**：`firmware_push` 中途断电可能让眼镜停在传输页，需要重进升级模式恢复。没有用户明确同意不要调用；App 也会拦：外部调用必须先有用户在手机固件页给的一次性许可。
- **不要读 Key**：模型 API Key 不通过 MCP 暴露，也没有对应工具。
- **返回是字符串**：`tools/call` 的 `text` 是 JSON 字符串，直接当对象用会报错。
- **自制工具不在 MCP 里**：`toolbox_*` 是本机 App 内 Agent 的私有工具，`tools/list` 不会出现。别去猜参数，也别试图通过 MCP 建工具——只发 `moss://tool/<id>` 深链。

## 6. 工具全表

见 [TOOLS.md](TOOLS.md)。工具名和参数以 `tools/list` 的实时结果为准，文档只解释意图。