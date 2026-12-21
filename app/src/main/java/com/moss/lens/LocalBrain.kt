// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import android.os.Handler
import android.os.Looper
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * LocalBrain — the small in-process agent loop (形态 A).
 *
 * Talks to any OpenAI-compatible endpoint (NVIDIA NIM / Qwen / DeepSeek / self-hosted),
 * runs a bounded tool loop against the App's whitelisted tools, and enforces the rules
 * from the Brain v1 acceptance review:
 *
 *  1. hard deadline per turn — [OkHttpClient.callTimeout], not just a between-rounds check;
 *  2. conversation memory — last [MAX_HISTORY_TURNS] turns are resent, and survive restarts;
 *  3. mutating tools need a human "allow" in the Assistant UI before they touch the device;
 *  4. display/voice are NOT downgraded to notifications — unsupported means unsupported;
 *  5. every turn leaves a trace (IN / round / OK / FAIL) so silence can never be unexplained.
 *
 * It runs on its OWN single background thread — it must NOT call the 8766 HTTP /v1/tools/call
 * (that server has a 3-thread pool with 5s main-thread latches: self-calling deadlocks).
 * Tool calls go in-process via [callTool] → BridgeService.executeTool.
 */
internal class LocalBrain(
    private val settings: AppSettings,
    private val callTool: (String, JSONObject, (Result<JSONObject>) -> Unit) -> Unit,
    private val changed: () -> Unit,
    private val historyFile: File?,
    private val state: () -> JSONObject = { JSONObject() },
    private val notes: () -> String = { "" },
) {
    companion object {
        const val DEFAULT_BASE = "https://integrate.api.nvidia.com/v1"
        const val DEFAULT_MODEL = "qwen/qwen4-35b-a3b"
        /**
         * Same-key fallbacks, cheapest first. Probed 2026-12-15 with the real tools payload:
         * nemotron first byte 1.25s, minimax 2.36s, while the primary qwen4-35b and glm-5.3 timed
         * out entirely ("DEGRADED"/hung backend) and kimi returned 503.
         */
        val NIM_FALLBACKS = listOf(
            "nvidia/nemotron-3.5-lightning-30b-a3b",
            "minimaxai/minimax-m3.1-flash",
            "z-ai/glm-5.3-flash",
        )
        const val MAX_MODEL_SWITCHES = 2
        /** How long a parked model stays on the bench before we offer it the next question. */
        const val PARK_MS = 10 * 60 * 1000L
        /** HTTP codes that mean "this model is not serving" rather than "this request is wrong". */
        val SWITCH_ON = setOf(410, 425, 429, 500, 502, 503, 504)
        const val SYSTEM_PROMPT = """你是雷鸟眼镜的旁听助手。用简洁中文回答用户问题。
可用工具通过 function calling 调用；需要眼镜状态/导航/歌词/待办/日程时先调用工具再回答。
硬约束：只输出 text 内容，不输出思考过程；不要声称已经画屏或操作了设备，除非工具调用成功返回。
工具返回以 TOOL_ERROR: 开头表示失败，以 TOOL_DENIED: 开头表示被拒绝——这两种情况都必须如实告诉用户失败了，禁止说"已完成"。
对无法确定的事直接说明，不要编造。
用户说「记住/记一下/remember XXX」时必须调用 memory_save 写入长期记忆，然后原样复述记住的内容；不要说"我没有记忆功能"。
会话历史本身就是短期记忆，问到"我刚才说了什么"直接用历史回答。\n语言：用户用什么语言问，就用同一种语言整段回答，不要中英混排（除非用户要求翻译）。"""

        /**
         * 能力卡：模型没有"技能加载器"，它唯一能读到的说明就是系统提示。
         * 因此把「有什么、怎么组合、做不到什么」压成一张卡注入 system，而不是指望工具描述自己讲清楚。
         * 只写会影响行为的东西：工具清单、调用顺序、失败怎么说、哪些事根本没有工具。
         */
        const val CAPABILITY_CARD = """

【能做什么】
- 待办（手机本地，离线可用）：todo_local_add 加｜todo_local_list 列｜todo_local_done 标完成（可传 text 按内容匹配）
- 日程（手机系统日历）：calendar_today 今天｜calendar_search 搜索｜calendar_add 新建（需 Unix 秒）
- 通知：notify_recent 读最近通知
- 镜屏：display_preview 渲染一帧存图｜ticker_rotate 算通知条这一格显示谁
- 记忆：memory_save 写入｜memory_search 检索
- 天气：weather_now 读手机定位的实时天气（不依赖眼镜）｜weather_pin 把某城市设为天气城市并推到眼镜首页｜weather_push 重推已有卡片
- 音乐：music_current 读正在播放的曲目｜music_control 播放/暂停/切歌（对手机上的网易云、QQ音乐等任意播放器都生效）
- 眼镜侧：todo_read｜todo_add｜schedule_read｜schedule_add（读写眼镜上的待办/日程）
- 眼镜侧只读三项 nav_current｜lyrics_current｜device_state：**不要用它们查状态**，快照里已有；也不要引用它们的报错原文回答用户

【怎么用】
1. 用户要"记一下/加个待办/安排日程"，直接调工具，让用户在确认卡上点允许；不要先反问"要不要我帮你加"。
2. 要改某条已有条目却不确定 id：先 list，再操作，最多三步。
3. 工具返回 TOOL_ERROR / TOOL_DENIED 就照原样解释失败原因，不要美化，不要猜成功。
4. 没有任何工具的事（删待办、改日程、清空通知、推屏到镜片、眼镜外放）直接说做不到，并给出替代（例如"可以标记完成"或"我可以帮你记一条新的"）。
5. system 末尾有一段【当前状态】，里面是刚才从手机里读出来的真实数据：待办条目与 id、今天日程、眼镜连接、导航、歌词、天气、在放的歌。用户问这些，直接用那段回答，**不要再调 device_state / nav_current / lyrics_current / todo_local_list / weather_now / music_current 去重复查一遍**（查了也是同样的数据，还多花一轮）。问天气而状态里没有 weather 字段时才调 weather_now；问"放什么歌"而状态里没有 song 时才调 music_current。
6. 用户说"停一下/暂停/下一首/继续放"这类控制，直接调 music_control，不要只口头答应。用户说"把天气换成某城市"调 weather_pin（会弹确认卡）。"眼镜首页显示什么天气"类问题用状态里的 weather 回答，不要调 weather_push。
7. 只有三种情况才调工具：①快照明确写了"读取失败/读不到"；②用户要看快照没覆盖的范围（更多待办、别的日期、搜索）；③用户要改数据。快照里没有的东西一律不许凭空说存在或不存在。
8. 用户说"做个XX工具/帮我做一个能…的应用"（计时/清单/打卡/记录类）：先调 toolbox_create 传 module JSON 校验；它返回 ok=true 就把 preview 摘要告诉用户并调 toolbox_install（会弹确认卡）；返回 ok=false 就按 errors 修正后重新调 toolbox_create，最多重试 2 次，仍失败就如实说没做成、建议从模板起步。用户要给**已装好的**工具"再加一个动作/再加一道菜/再加一个习惯"：直接调 toolbox_item_add（只加内容、不重建、不弹确认卡），不要重跑 install。绝不口头说"做好了"却没调工具。提词器、固件、写代码类请求一律拒绝，不生成工具。"""
        // P0 whitelist — only these tools are exposed to the model (50+ tools全发会爆预算).
        val TOOL_WHITELIST = setOf(
            "nav_current", "lyrics_current", "device_state", "device_read",
            "todo_read", "schedule_read", "memory_search", "memory_save", "record_query",
            "display.push", "display_clear", "show_notification",
            "todo_add", "schedule_add", "voice.speak",
            // 迁移批次：手机本地能力，不依赖眼镜
            "todo_local_add", "todo_local_list", "todo_local_done",
            "calendar_today", "calendar_search", "calendar_add", "display_frame", "display_preview", "notify_recent", "notify_clear", "reminder_scan", "reminder_status", "reminder_debug", "ticker_rotate",
            // 应用级替换：天气走固件 dashboard，音乐走系统 MediaSession（覆盖任意播放器）
            "weather_now", "weather_pin", "weather_push", "music_current", "music_control",
            // M3：自制工具生成链路（create 只读校验，install 落盘需确认）
            "toolbox_create", "toolbox_install", "toolbox_item_add",
        )
        // Tools that mutate device state: the user must allow each call (ToolConfirmGate).
        val MUTATING = setOf("todo_add", "schedule_add", "display_clear", "todo_local_add", "calendar_add", "weather_pin", "toolbox_install")
        // Tools the App deliberately refuses to let the model drive directly.
        // display.push would bypass the display arbiter; voice.speak has no TTS channel yet.
        val REFUSED = mapOf(
            "display.push" to "REFUSED: 画屏必须走显示仲裁器(region/priority/ttl)，核心不得直写像素",
            "voice.speak" to "REFUSED: 眼镜外放通道尚未接入，不要声称已播放",
        )
        const val MAX_TOOL_CALLS = 6
        const val VOICE_TIMEOUT_MS = 45_000L
        const val TASK_TIMEOUT_MS = 180_000L
        const val CONFIRM_TIMEOUT_MS = 30_000L
        const val MAX_HISTORY_TURNS = 8
        const val MAX_HISTORY_CHARS = 4_000
        /** Re-warm the gateway connection after this much idle time (keeps TTFB at ~0.4s). */
        const val WARM_TTL_MS = 60_000L
    }

    data class Reply(
        val answer: String,
        val status: String,      // OK | PARTIAL | TIMEOUT | NO_TEXT_2X | UNREACHABLE | CANCELLED | ERROR
        val errorCode: String = "",
        val provider: String = "",
        val ttfbMs: Long = 0,
        val totalMs: Long = 0,
        val toolCount: Int = 0,
    )

    private data class Turn(val question: String, val answer: String, val at: Long)

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "local-brain").apply { isDaemon = true } }
    // readTimeout is NOT the deadline any more: each turn builds a client with callTimeout = the
    // per-turn budget, so a slow model can never hold a voice turn for 120s.
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(200, TimeUnit.SECONDS).build()
    @Volatile private var currentCall: Call? = null
    @Volatile private var gen = 0
    @Volatile var running = false; private set
    @Volatile var lastStatus = "本地 Agent 就绪"; private set

    // Conversation memory: written/read only on the worker thread; mirrored to a small JSON file.
    private val history = ArrayList<Turn>()
    private var historyLoaded = false

    /**
     * Submit one turn. Returns false if a turn is already in flight (caller shows a visible hint
     * instead of throwing — a rejected turn must never look like a silent one).
     */
    fun submit(text: String, context: String, isVoice: Boolean, onDelta: (String) -> Unit = {}, done: (Reply) -> Unit): Boolean {
        if (running) return false
        val session = ++gen
        running = true
        lastStatus = "本地 Agent 处理中…"; changed()
        worker.execute {
            val reply = try {
                runTurn(text, context, isVoice, session, onDelta)
            } catch (e: Exception) {
                VoiceDiag.log("BRAIN crash ${e.javaClass.simpleName}:${e.message?.take(160)}")
                Reply("", "ERROR", "CRASH", "", 0, 0, 0)
            }
            main.post {
                // Always release the flag, even for a stale session — a leaked `running=true`
                // used to block every following turn with a silent check() failure.
                running = false
                if (session == gen) {
                    lastStatus = when (reply.status) {
                        "OK" -> "本地 Agent 已回答"
                        "CANCELLED" -> "已取消"
                        else -> "本地 Agent：${reply.errorCode.ifBlank { reply.status }}"
                    }
                    changed()
                    done(reply)
                } else {
                    changed()
                }
            }
        }
        return true
    }

    fun cancel() {
        gen++
        currentCall?.cancel(); currentCall = null
        ToolConfirmGate.cancel()
        running = false; lastStatus = "已取消"; changed()
    }

    /** New conversation: forget context (and the on-disk copy) but keep the model config. */
    fun clearHistory() {
        gen++
        currentCall?.cancel(); currentCall = null
        ToolConfirmGate.cancel()
        running = false
        worker.execute {
            history.clear(); historyLoaded = true
            runCatching { historyFile?.delete() }
            VoiceDiag.log("BRAIN history cleared")
        }
        changed()
    }

    fun close() {
        gen++; currentCall?.cancel(); ToolConfirmGate.cancel()
        worker.shutdownNow(); http.dispatcher.executorService.shutdown(); http.connectionPool.evictAll()
    }

    /**
     * The phone bubble and the mirror screen render plain text. Models emit markdown anyway, so
     * strip the syntax and keep the meaning: bullets become "·", headings/bold/code lose markers.
     */
    private fun plain(s: String): String = s
        .replace(Regex("\\*\\*(.+?)\\*\\*"), "$1")
        .replace(Regex("__(.+?)__"), "$1")
        .replace(Regex("`([^`]*)`"), "$1")
        .replace(Regex("(?m)^[ \\t]*[*+-][ \\t]+"), "· ")
        .replace(Regex("(?m)^[ \\t]*#{1,6}[ \\t]+"), "")
        .replace("**", "")

    /**
     * Deterministic answers for device-state questions. The model is not reliable at deciding
     * "should I look this up" (measured: it invented a road name once), and a 2-hop round trip
     * costs 2.5-3.5s. Nav/lyrics come straight from the local plugin snapshot instead.
     */
    private fun fastAnswer(text: String, snap: JSONObject): String? {
        val q = text.lowercase()
        val nav = snap.optJSONObject("nav")
        val navFresh = nav != null && nav.optString("status") == "active" &&
            nav.optLong("ageMs", Long.MAX_VALUE) <= 6_000
        // Battery: the value only exists on a full RFCOMM link. Answer from the link state instead of
    // letting the model call a tool that always fails in BLE-only mode (measured cold-start stall).
        val link = snap.optString("link").uppercase()
        // 眼镜连接状态：模型会顺手把 check() 里的报错文案（"此功能需要完整的 RFCOMM 连接…"）当事实复述，
        // 而且还要多走一轮工具。这类"看一眼就知道"的状态题直接在这里定死答案。
        if (Regex("怎么|如何|how to|步骤|教程").containsMatchIn(q).not() &&
            (Regex("眼镜|glasses|镜片").containsMatchIn(q) || Regex("蓝牙|bluetooth").containsMatchIn(q)) &&
            Regex("连|connect|在线|状态|status").containsMatchIn(q)
        ) {
            return when {
                link == "FULL" -> "眼镜已连接（完整链路），屏幕和语音通道都通。"
                link == "BLE_ONLY" -> "眼镜只有蓝牙在线，屏幕显示和麦克风还没通。"
                link.isBlank() -> "查不到连接状态，服务可能刚启动。"
                else -> "眼镜没连上（" + when (link) {
                    "SCANNING" -> "正在搜索眼镜"
                    "CONNECTING" -> "正在连，还没通"
                    "RETRY_WAIT" -> "上次没连上，等待重试"
                    "CLOSING" -> "正在断开"
                    else -> "未连接"
                } + "）。"
            }
        }
        if (Regex("电量|电池|battery").containsMatchIn(q)) {
            return if (link.contains("BLE")) "现在是 BLE-only 连接，读不到电量；完整连接后才能读。"
            else "连接状态里没有电量数据。"
        }
        if (Regex("导航|往哪|怎么走|还有多远|到哪了|路口|转弯|navigate|navigation").containsMatchIn(q)) {
            if (!navFresh) return "现在没有在导航。"
            val action = nav!!.optString("action")
            val dist = nav.optString("distText")
            val road = nav.optString("road")
            return buildString {
                append("前方")
                if (action.isNotBlank()) append(action)
                if (dist.isNotBlank()) append("，还有").append(dist)
                if (road.isNotBlank()) append("，在").append(road)
                append("。")
            }
        }
        if (Regex("歌词|唱到|这首歌|谁唱的|什么歌|lyric").containsMatchIn(q)) {
            val song = snap.optJSONObject("song")
            val lyric = snap.optJSONObject("lyric")
            val title = song?.optString("title").orEmpty()
            val artist = song?.optString("artist").orEmpty()
            val cur = lyric?.optString("cur").orEmpty()
            if (title.isBlank() && cur.isBlank()) return "现在没有在播放歌曲。"
            return buildString {
                append("《").append(title.ifBlank { "未知曲目" }).append("》")
                if (artist.isNotBlank()) append(" - ").append(artist)
                if (cur.isNotBlank()) append("，正唱到「").append(cur).append("」")
                append("。")
            }
        }
        return null
    }

    // A mutating intent must produce a real tool call. Small models like to answer
    // "已添加待办" without calling anything, so intent decides tool_choice up front.
    private fun forcedTool(text: String): String? {
        val t = text.lowercase()
        // Questions must not be turned into writes: "what number did i ask you to remember"
        // used to force a second memory_save. Interrogatives gate the write intents below.
        val asking = Regex("吗|呢|什么|多少|哪|几点|谁|did i|what|which|how|when|where|who").containsMatchIn(t)
        // 删除/取消这类意图目前没有对应工具（本地待办不能删）。曾经因为句子里有 "todo"
        // 就被强制成 todo_local_add，用户说 "delete the milk todo" 反而弹出一张添加卡。
        // 这类一律不强制，交给模型按能力卡如实回答做不到。
        val destructive = Regex("删|取消|去掉|不要了|清空|delete|remove|cancel").containsMatchIn(t)
        return when {
            // Device state reads are answered locally by fastAnswer() now, never by the model.
            asking -> null
            destructive -> null
            // 日程/待办默认写「手机本地」：眼镜侧那套要走 RFCOMM，BLE-only 或没连时必然失败。
            // 用户要的是“记下来”，不是“记到哪个设备”。
            Regex("日程|会议|schedule|calendar|meeting").containsMatchIn(t) -> "calendar_add"
            Regex("记住|记下|保存到记忆|remember").containsMatchIn(t) -> "memory_save"
            Regex("待办|提醒我|记一下|todo|to-do|task").containsMatchIn(t) &&
                Regex("完成|做完了|搞定了|办好了|done|finished").containsMatchIn(t) -> "todo_local_done"
            Regex("待办|提醒我|记一下|todo|to-do|task").containsMatchIn(t) -> "todo_local_add"
            else -> null
        }
    }

    private fun nowLine(): String = runCatching {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm EEEE", java.util.Locale.CHINA)
        val zone = java.util.TimeZone.getDefault()
        fmt.timeZone = zone
        fmt.format(java.util.Date()) + "（" + zone.getDisplayName(false, java.util.TimeZone.SHORT, java.util.Locale.CHINA) + "）"
    }.getOrDefault("")

    // Claimed completion without a tool call = a lie. Catch it instead of showing it.
    // 2026-12-16 实测漏网：「show hello on my glasses」→ 模型没调任何工具，回了「好的，已通知。」，
    // 用户会以为眼镜上真的出现了一行字。动词表要按真实工具（show_notification/display_clear/…）补齐。
    private val CLAIM = Regex("已(添加|创建|设置|记录|保存|加入|安排|通知|推送|发送|显示|打开|关闭|清空|写到|投到)|已经(添加|创建|设置|通知|推送|显示)|added|created|scheduled|sent|shown")

    // ---- prewarm ------------------------------------------------------------------

    /** Model that actually served the latest turn (primary or a fallback). */
    @Volatile var servingModel: String = ""; private set

    @Volatile private var warmAt = 0L
    @Volatile private var warming = false

    /**
     * A cheap GET /v1/models on the same client makes the gateway bind a backend to this
     * connection. Measured on the cloud host: TTFB 0.74-0.85s cold vs 0.36-0.42s warm,
     * i.e. ~0.35s saved per turn for a request that costs ~100ms and runs off the turn thread.
     */
    fun warm() {
        val now = System.currentTimeMillis()
        if (warming || now - warmAt < WARM_TTL_MS) return
        val cfg = settings.read()
        val base = cfg.optString("modelUrl").trim().ifBlank { DEFAULT_BASE }.trimEnd('/')
        val key = cfg.optString("modelKey").trim()
        if (key.isBlank()) return
        warming = true
        warmAt = now
        Thread {
            runCatching {
                val req = Request.Builder().url("$base/models")
                    .header("Authorization", "Bearer $key")
                    .header("Accept-Encoding", "identity")
                    .get().build()
                http.newBuilder().connectTimeout(5, TimeUnit.SECONDS)
                    .readTimeout(8, TimeUnit.SECONDS).build()
                    .newCall(req).execute().use { it.body?.bytes() }
                VoiceDiag.log("BRAIN warm ok base=$base")
            }.onFailure { VoiceDiag.log("BRAIN warm fail ${it.javaClass.simpleName}") }
            warming = false
        }.apply { isDaemon = true; name = "brain-warm" }.start()
    }

    // ---- core loop ----------------------------------------------------------------

    private fun runTurn(text: String, context: String, isVoice: Boolean, session: Int, onDelta: (String) -> Unit): Reply {
        val t0 = System.currentTimeMillis()
        val timeout = if (isVoice) VOICE_TIMEOUT_MS else TASK_TIMEOUT_MS
        val cfg = settings.read()
        val base = cfg.optString("modelUrl").trim().ifBlank { DEFAULT_BASE }.trimEnd('/')
        val model = cfg.optString("modelName").trim().ifBlank { DEFAULT_MODEL }
        val key = cfg.optString("modelKey").trim()
        // Fallback chain: the same key exposes several models and NIM regularly parks one of them
        // ("DEGRADED function cannot be invoked", 400) or answers 410 for a retired id. One switch
        // per turn beats showing the user an error we could have routed around.
        val fallbacks = run {
            val raw = cfg.optString("modelFallbacks").trim()
            val list = if (raw.isNotBlank()) raw.split(',', ';', ' ')
            else if (base.contains("nvidia.com")) NIM_FALLBACKS.toList() else emptyList()
            list.map { it.trim() }.filter { it.isNotBlank() && it != model }.distinct()
        }
        var modelNow = model
        var switches = 0
        // A model parked by an earlier turn starts on the fallback: otherwise every question would
        // pay the 2x readTimeout before we route around it.
        val parkedName = cfg.optString("modelParkedName").trim()
        val parkedAt = cfg.optLong("modelParkedAt", 0L)
        if (parkedName == model && System.currentTimeMillis() - parkedAt < PARK_MS) {
            fallbacks.firstOrNull()?.let {
                modelNow = it
                VoiceDiag.log("BRAIN start on parked fallback=$it age=${(System.currentTimeMillis() - parkedAt) / 1000}s")
            }
        }
        fun park(m: String) {
            runCatching {
                val c = settings.read()
                c.put("modelParkedName", m); c.put("modelParkedAt", System.currentTimeMillis())
                settings.save(c)
            }
        }
        val mode = if (isVoice) "voice" else "text"
        VoiceDiag.log("BRAIN IN mode=$mode budget=${timeout}ms chars=${text.length}")
        if (key.isBlank()) return fail("ERROR", "NO_KEY", base, t0)

        // One client per turn: callTimeout is the real deadline for every HTTP round.
        val client = http.newBuilder().callTimeout(timeout, TimeUnit.MILLISECONDS)
            // Per-read cap: a stalled SSE (gateway trickles, then goes silent) must not eat the whole budget.
            // 15s: measured longest legit inter-token gap is ~3.5s, and a zero-byte hang is ~30% of the
            // TTFB saving if we wait longer than this before retrying.
            .readTimeout(12, TimeUnit.SECONDS).build()
        warm()
        fun expired() = System.currentTimeMillis() - t0 > timeout
        // The mirror screen and the phone bubble show raw text: strip markdown noise, keep bullets.
        // 文本式工具调用（Qwen/Hermes 模板）在流式过程中会先露出半截 XML，显示层直接截断。
        fun emit(t: String) = onDelta(LegacyToolCalls.forDisplay(plain(t)))
        var ttfb = 0L
        var toolCount = 0
        var noText = 0   // per-turn: no-text rounds never leak into the next conversation

        val snap = runCatching { state() }.getOrDefault(JSONObject())
        VoiceDiag.log("BRAIN step=snap chars=${snap.length()}")
        fastAnswer(text, snap)?.let { local ->
            VoiceDiag.log("BRAIN fast mode=$mode chars=${local.length} elapsed=${System.currentTimeMillis() - t0}ms")
            remember(text, local)
            return Reply(local, "OK", "FASTPATH", "本地快路径", 0, System.currentTimeMillis() - t0, 0)
        }

        val known = runCatching { notes() }.getOrDefault("").trim()
        VoiceDiag.log("BRAIN step=notes chars=${known.length}")
        val system = buildString {
            append(SYSTEM_PROMPT)
            // 模型没有时钟。实测「明天下午 3 点」被换算成 1735635600（2024-12-31），
            // 生成的日程时间错一年。每轮把当前时间写进 system，并明确要求先换算再调用。
            append("\n\n现在时间：").append(nowLine())
                .append("\n涉及「明天/后天/下周一/下午3点」这类相对时间，必须先按上面这个时间换算成 Unix 秒再传给日程工具；缺结束时间就先问用户。")
            if (known.isNotEmpty()) append("\n\n用户过去让你记住的内容（可直接引用，不必再查）：\n").append(known)
            append(CAPABILITY_CARD)
            // 事实优于规则：真实待办直接写进 system，模型不用猜也不用先查。
            runCatching { com.moss.lens.local.LocalHub.snapshot() }
                .onSuccess { snap ->
                    VoiceDiag.log("BRAIN step=snapshot chars=${snap.length}")
                    if (snap.isNotBlank()) append("\n\n【当前状态】刚从手机读出的真实数据，回答以下问题以它为准：\n").append(snap)
                }
                .onFailure { VoiceDiag.log("BRAIN snapshot failed ${it.message}") }
            // 设备实时状态：天气 / 在放的歌 / 眼镜连接。
            // 不写进 system 的话，模型手上没有任何天气数据，还会答"没拿到天气数据"。
            runCatching {
                val live = StringBuilder()
                snap.optJSONObject("weather")?.let { w ->
                    live.append("· 天气：").append(w.optString("location")).append(' ')
                        .append(w.optInt("temp")).append("°C ").append(w.optString("des")).append('\n')
                }
                snap.optJSONObject("song")?.let { s ->
                    val artist = s.optString("artist")
                    live.append("· 正在播放：").append(s.optString("title"))
                    if (artist.isNotBlank()) live.append(" - ").append(artist)
                    live.append('\n')
                }
                snap.optJSONObject("nav")?.let { n ->
                    live.append("· 导航：").append(n.optString("action")).append(n.optString("road")).append('\n')
                }
                snap.optString("link").takeIf { it.isNotBlank() }?.let { live.append("· 眼镜连接：").append(it).append('\n') }
                if (live.isNotEmpty()) append("\n").append(live)
            }
        }
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", system))
        // 诊断：模型复述了只存在于代码 check() 里的报错文案，需要确认它是不是从 system 漏进去的。
        if (system.contains("RFCOMM")) VoiceDiag.log("BRAIN sys LEAK RFCOMM len=${system.length}")
        appendHistory(messages)
        messages.put(JSONObject().put("role", "user").put("content",
            (if (context.isNotBlank()) "上下文：${context.take(600)}\n\n" else "") + text))
        val tools = buildTools()
        VoiceDiag.log("BRAIN tools=${tools.length()} sysHasWeather=${system.contains("天气：")} sysHasSong=${system.contains("正在播放：")}")
        val forced = forcedTool(text)
        if (forced != null) VoiceDiag.log("BRAIN force tool=$forced")

        try {
            repeat(MAX_TOOL_CALLS + 2) { round ->
                if (session != gen) return fail("CANCELLED", "CANCELLED", base, t0, ttfb, toolCount)
                if (expired()) {
                    VoiceDiag.log("BRAIN deadline round=$round elapsed=${System.currentTimeMillis() - t0}")
                    return fail("TIMEOUT", "DEADLINE", base, t0, ttfb, toolCount)
                }

                val body = JSONObject().put("model", modelNow).put("stream", true)
                    .put("messages", messages).put("tools", tools)
                    .put("tool_choice", if (round == 0 && forced != null)
                        JSONObject().put("type", "function").put("function", JSONObject().put("name", forced))
                    else "auto")
                    // Hidden reasoning off. Different servers read different keys:
                    // Qwen3 on vLLM/NIM uses `enable_thinking`, some templates use `thinking`.
                    // Extra keys are ignored by the Jinja template rather than rejected.
                    .put("chat_template_kwargs", JSONObject().put("thinking", false).put("enable_thinking", false))
                servingModel = modelNow
                val url = if (base.endsWith("/chat/completions")) base else "$base/chat/completions"
                val req = Request.Builder().url(url)
                    .header("Authorization", "Bearer $key")
                    .header("Accept", "text/event-stream")
                    // SSE + transparent gzip = the decoder holds tokens back; force identity.
                    .header("Accept-Encoding", "identity")
                    .post(body.toString().toRequestBody("application/json".toMediaType())).build()
                var call = client.newCall(req); currentCall = call
                val sentAt = System.currentTimeMillis()
                // Streaming: the answer must start appearing in ~0.8s, not after the whole body.
                // Tool-call decisions are also streamed (delta.tool_calls arrive as fragments).
                val streamedText = StringBuilder()
                val streamedCalls = LinkedHashMap<Int, JSONObject>()
                var firstByteAt = 0L
                var lastEmit = 0L
                var stalled = false
                VoiceDiag.log("BRAIN post round=$round tools=${streamedCalls.size}")
                // Measured: ~3% of gateway requests answer TCP/TLS fine and then never send a byte.
                // A zero-byte attempt gets exactly one retry on a fresh socket; partial streams are kept.
                for (attempt in 0..1) {
                    stalled = false
                    if (attempt > 0) {
                        streamedCalls.clear()
                        streamedText.setLength(0)
                        firstByteAt = 0
                        call = client.newCall(req)   // new socket: the dead one is not reusable
                        VoiceDiag.log("BRAIN retry zero-byte round=$round")
                    }
                    currentCall = call
                    try {
                        call.execute().use { resp ->
                        VoiceDiag.log("BRAIN stream open round=$round code=${resp.code}")
                        if (!resp.isSuccessful) {
                            val code = resp.code
                            val detail = runCatching { resp.body?.string()?.take(240) }.getOrNull().orEmpty()
                            VoiceDiag.log("BRAIN http=$code round=$round elapsed=${System.currentTimeMillis() - sentAt}ms body=$detail")
                            // Same key, different model: route around a degraded/retired id.
                            val next = fallbacks.firstOrNull { it != modelNow }
                            val parked = code in SWITCH_ON ||
                                (code == 400 && (detail.contains("DEGRADED") || detail.contains("Function id")))
                            if (next != null && switches < MAX_MODEL_SWITCHES && parked) {
                                switches++
                                park(modelNow)
                                modelNow = next
                                VoiceDiag.log("BRAIN model switch code=$code to=$next")
                                return@repeat
                            }
                            return fail("ERROR", "HTTP_$code", base, t0, ttfb, toolCount)
                        }
                        val src = checkNotNull(resp.body).source()
                        try {
                        while (true) {
                            val line = src.readUtf8Line() ?: break
                            if (line.isEmpty() || !line.startsWith("data:")) continue
                            val payload = line.substring(5).trim()
                            if (payload == "[DONE]") break
                            val chunk = runCatching { JSONObject(payload) }.getOrNull() ?: continue
                            val choice = chunk.optJSONArray("choices")?.optJSONObject(0)
                            val delta = choice?.optJSONObject("delta")
                                ?: continue
                            if (firstByteAt == 0L) {
                                firstByteAt = System.currentTimeMillis()
                                VoiceDiag.log("BRAIN first delta round=$round after=${firstByteAt - t0}ms")
                            }
                            val piece = delta.optString("content")
                            if (piece.isNotEmpty()) {
                                streamedText.append(piece)
                                val now = System.currentTimeMillis()
                                if (now - lastEmit >= 60) { lastEmit = now; emit(streamedText.toString()) }
                            }
                            val pieceCalls = delta.optJSONArray("tool_calls")
                            if (pieceCalls != null) {
                                for (i in 0 until pieceCalls.length()) {
                                    val part = pieceCalls.optJSONObject(i) ?: continue
                                    val idx = part.optInt("index", i)
                                    val slot = streamedCalls.getOrPut(idx) {
                                        JSONObject().put("id", "").put("name", "").put("args", "")
                                    }
                                    part.optString("id").takeIf { it.isNotBlank() }?.let { slot.put("id", it) }
                                    val fn = part.optJSONObject("function") ?: continue
                                    fn.optString("name").takeIf { it.isNotBlank() }?.let { slot.put("name", it) }
                                    slot.put("args", slot.optString("args") + fn.optString("arguments"))
                                }
                            }
// Some gateways keep the SSE socket open after the last token and never
                            // send [DONE] — without this break a tool round would hang until callTimeout.
                            val finish = choice?.optString("finish_reason").orEmpty()
                            if (finish.isNotEmpty() && finish != "null") {
                                VoiceDiag.log("BRAIN stream end round=$round finish=$finish text=${streamedText.length} calls=${streamedCalls.size}")
                                break
                            }
                        }
                        } catch (e: java.io.InterruptedIOException) {
                            // Measured: NIM occasionally pauses mid-stream for >10s. Keep what we have.
                            stalled = true
                            VoiceDiag.log("BRAIN stall round=$round text=${streamedText.length} ${e.javaClass.simpleName}")
                        }
                        }
                    } catch (e: java.io.IOException) {
                        // Headers never arrived (readTimeout), connection reset, or a dead pooled socket.
                        stalled = true
                        VoiceDiag.log("BRAIN io round=$round text=${streamedText.length} ${e.javaClass.simpleName}")
                    } finally {
                        currentCall = null
                    }
                    if (!stalled) break                     // normal end of stream
                    if (streamedText.isNotEmpty()) break     // half an answer beats an error
                }
                // Zero bytes on every attempt: the model is parked behind a hung backend, not slow.
                if (stalled && streamedText.isEmpty() && streamedCalls.isEmpty()) {
                    val next = fallbacks.firstOrNull { it != modelNow }
                    if (next != null && switches < MAX_MODEL_SWITCHES) {
                        switches++
                        park(modelNow)
                        modelNow = next
                        ttfb = 0
                        VoiceDiag.log("BRAIN model switch empty to=$next")
                        return@repeat
                    }
                }
                if (streamedText.isNotEmpty()) emit(streamedText.toString())
                if (ttfb == 0L && firstByteAt > 0) ttfb = firstByteAt - t0
                if (session != gen) return fail("CANCELLED", "CANCELLED", base, t0, ttfb, toolCount)

                // 模型用正文写工具调用（Qwen/Hermes 模板）：不认的话工具永远不执行、XML 还会漏到气泡里。
                // 实测必现（2026-12-16，qwen/qwen4-35b-a3b，thinking 关）：todo_add 从未被调用。
                if (streamedCalls.isEmpty() && LegacyToolCalls.hasBlock(streamedText.toString())) {
                    val legacy = LegacyToolCalls.parse(streamedText.toString())
                    if (legacy.calls.length() > 0) {
                        streamedText.setLength(0); streamedText.append(legacy.text)
                        for (i in 0 until legacy.calls.length()) {
                            val slot = JSONObject().put("id", legacy.calls.getJSONObject(i).optString("id"))
                                .put("name", legacy.calls.getJSONObject(i).getJSONObject("function").optString("name"))
                                .put("args", legacy.calls.getJSONObject(i).getJSONObject("function").optString("arguments"))
                            streamedCalls[i] = slot
                        }
                        VoiceDiag.log("BRAIN legacy calls=${legacy.calls.length()} text=${streamedText.length}")
                        emit(streamedText.toString())
                    }
                }

                // Tool calls (OpenAI function calling), reassembled from the stream fragments.
                if (streamedCalls.isNotEmpty()) {
                    val calls = JSONArray()
                    for (k in streamedCalls.keys.sorted()) {
                        val slot = streamedCalls[k] ?: continue
                        if (slot.optString("name").isBlank()) continue
                        calls.put(JSONObject().put("id", slot.optString("id").ifBlank { "call_$k" })
                            .put("type", "function")
                            .put("function", JSONObject().put("name", slot.optString("name"))
                                .put("arguments", slot.optString("args").ifBlank { "{}" })))
                    }
                    if (calls.length() > 0) {
                        // The assistant turn that requested tools must be replayed verbatim.
                        messages.put(JSONObject().put("role", "assistant")
                            .put("content", if (streamedText.isEmpty()) JSONObject.NULL else streamedText.toString())
                            .put("tool_calls", calls))
                        for (i in 0 until calls.length()) {
                            val tc = calls.getJSONObject(i)
                            if (toolCount >= MAX_TOOL_CALLS) {
                                messages.put(JSONObject().put("role", "tool").put("tool_call_id", tc.optString("id"))
                                    .put("content", "TOOL_DENIED: 本轮工具调用已达上限 $MAX_TOOL_CALLS"))
                                continue
                            }
                            // 取消之后不再执行后面的工具：超时检查之外，原先这里没有看 session，
                            // 一次取消之后同一轮剩下的几个工具调用仍会逐个执行。
                            if (session != gen) return fail("CANCELLED", "CANCELLED", base, t0, ttfb, toolCount)
                            if (expired()) return fail("TIMEOUT", "DEADLINE", base, t0, ttfb, toolCount)
                            val name = tc.optJSONObject("function")?.optString("name").orEmpty()
                            val argsRaw = tc.optJSONObject("function")?.optString("arguments").orEmpty()
                            val args = runCatching { JSONObject(argsRaw) }.getOrDefault(JSONObject())
                            toolCount++
                            VoiceDiag.log("BRAIN tool=$name #$toolCount args=${args.toString().take(120)}")
                            val result = invoke(name, args, session)
                            // A denial must never be paraphrased by the model: measured once as "好的。"
                            // which reads like the todo was created. Answer it deterministically.
                            if (result.exceptionOrNull()?.message?.startsWith("DENIED_BY_USER") == true) {
                                val safe = "已取消，没有执行" + when (name) {
                                    "todo_add" -> "添加待办"
                                    "todo_local_add" -> "添加本地待办"
                                    "calendar_add" -> "写入手机日历"
                                    "schedule_add" -> "添加日程"
                                    "display_clear" -> "清屏"
                                    else -> "「$name」"
                                } + "。"
                                remember(text, safe)
                                VoiceDiag.log("BRAIN OK mode=$mode chars=${safe.length} elapsed=${System.currentTimeMillis() - t0}ms tools=$toolCount denied")
                                return Reply(safe, "OK", "", base, ttfb, System.currentTimeMillis() - t0, toolCount)
                            }
                            val summary = result.fold(
                                { json -> json.toString().take(512) },
                                // Always prefix so the model cannot mistake a failure for success.
                                { err -> "TOOL_ERROR: " + (err.message?.take(180) ?: "调用失败") },
                            )
                            VoiceDiag.log("BRAIN tool=${name} result=${summary.take(160)}")
                            messages.put(JSONObject().put("role", "tool").put("tool_call_id", tc.optString("id")).put("content", summary))
                        }
                        return@repeat // next round: let model produce the final text
                    }
                }

                // Final text. reasoning / reasoning_content are explicitly ignored.
                val content = (streamedText.toString().trim() + if (stalled && streamedText.isNotEmpty()) " …" else "")
                if (content.isBlank()) {
                    // No visible text: never surface reasoning as an answer, but give one retry.
                    noText++
                    VoiceDiag.log("BRAIN no-text round=$round streak=$noText")
                    if (session != gen) return fail("CANCELLED", "CANCELLED", base, t0, ttfb, toolCount)
                    if (noText >= 2) return fail("NO_TEXT_2X", "NO_TEXT_2X", base, t0, ttfb, toolCount)
                    return@repeat // one more chance with the same messages
                }
                // 取消之后这一轮不再产生任何副作用：既不重发请求，也不写进历史。
                if (session != gen) return fail("CANCELLED", "CANCELLED", base, t0, ttfb, toolCount)
                if (toolCount == 0 && CLAIM.containsMatchIn(content)) {
                    VoiceDiag.log("BRAIN lie detected chars=${content.length} text=${VoiceDiag.snippet(content)}")
                    val safe = "⚠️ 我没有真正执行这个操作（没有调用任何工具）。请再说一次，或换个说法，我会先请你确认。"
                    remember(text, safe)
                    return Reply(safe, "OK", "", base, ttfb, System.currentTimeMillis() - t0, toolCount)
                }
                remember(text, content)
                VoiceDiag.log("BRAIN OK mode=$mode chars=${content.length} elapsed=${System.currentTimeMillis() - t0}ms tools=$toolCount")
                return Reply(plain(content), "OK", "", base, ttfb, System.currentTimeMillis() - t0, toolCount)
            }
            return fail("NO_TEXT_2X", "ROUNDS_EXHAUSTED", base, t0, ttfb, toolCount)
        } catch (e: Exception) {
            if (session != gen) return fail("CANCELLED", "CANCELLED", base, t0, ttfb, toolCount)
            val code = when (e) {
                is java.net.SocketTimeoutException -> "TIMEOUT"
                is java.net.ConnectException, is java.net.UnknownHostException, is java.io.IOException -> "UNREACHABLE"
                else -> "ERROR"
            }
            VoiceDiag.log("BRAIN FAIL code=$code ${e.javaClass.simpleName}:${e.message?.take(160)} elapsed=${System.currentTimeMillis() - t0}ms base=$base")
            return fail(if (code == "TIMEOUT") "TIMEOUT" else code, code, base, t0, ttfb, toolCount)
        }
    }

    /** Every failure path funnels here so no turn can end without a trace. */
    private fun fail(status: String, code: String, base: String, t0: Long, ttfb: Long = 0, tools: Int = 0): Reply {
        VoiceDiag.log("BRAIN END status=$status code=$code elapsed=${System.currentTimeMillis() - t0}ms")
        return Reply("", status, code, base, ttfb, System.currentTimeMillis() - t0, tools)
    }

    /** Map MCP-style names to the App's existing tool names; in-process, no HTTP. */
    private fun invoke(name: String, args: JSONObject, session: Int): Result<JSONObject> {
        // 取消后不再执行任何工具。原先只有写操作在确认卡之后才看 session，
        // 只读工具在取消之后仍会被执行一次。
        if (session != gen) return Result.failure(IllegalStateException("CANCELLED"))
        if (name !in TOOL_WHITELIST) return Result.failure(IllegalArgumentException("TOOL_DENIED: 未知工具 $name"))
        REFUSED[name]?.let { return Result.failure(IllegalArgumentException(it)) }
        if (name in MUTATING) {
            // 确认卡详情必须人类可读、脱敏限长，禁止展示原始 JSON（§6.4 / T-05）。
            val detail = if (name == "toolbox_install") {
                // 结构化预览卡（规划 §6.3）：展示用户关心的结构信息，不暴露原始 JSON。
                val m = args.optJSONObject("module") ?: args
                val screens = m.optJSONObject("screens")
                val screenCount = screens?.length() ?: 0
                val blockCount = screens?.let { obj ->
                    obj.keys().asSequence().sumOf { k ->
                        obj.optJSONObject(k)?.optJSONArray("blocks")?.length() ?: 0
                    }
                } ?: 0
                val caps = m.optJSONArray("caps")?.let { arr ->
                    (0 until arr.length()).map { arr.optString(it) }.joinToString("、")
                } ?: "—"
                val seedCount = m.optJSONArray("seedItems")?.length() ?: 0
                "将安装自制工具「${m.optString("name").take(12)}」（v${m.optInt("version", 1)}）\n" +
                    "　结构：$screenCount 屏 · $blockCount 个组件\n" +
                    "　能力：$caps\n" +
                    "　初始内容：$seedCount 条\n" +
                    "写入本机工具目录，之后可在助手页台前或「全部」里打开。"
            } else args.toString().take(160)
            val allowed = ToolConfirmGate.request(name, detail) { changed() }
            VoiceDiag.log("BRAIN confirm tool=$name allowed=$allowed")
            if (!allowed) return Result.failure(IllegalStateException("DENIED_BY_USER: 用户未允许，不要重试，告知用户已取消"))
            if (session != gen) return Result.failure(IllegalStateException("CANCELLED"))
        }
        val mapped = when (name) {
            "nav_current", "lyrics_current", "device_state" -> "device_read"
            else -> name.replace('.', '_')
        }
        var result: Result<JSONObject>? = null
        val lock = Object()
        // 工具自己可能直接抛（例：眼镜没连上时 check() 抛 IllegalStateException("请先连接眼镜")）。
        // 以前这种异常会一路冒到最外层 catch，整个回合变成 ERROR，用户只看到"出错了"，模型也没机会解释。
        // 现在把它折成 TOOL_ERROR 回给模型，由模型如实告诉用户。
        runCatching { callTool(mapped, args) { r -> synchronized(lock) { result = r; lock.notifyAll() } } }
            .onFailure { err ->
                VoiceDiag.log("BRAIN tool=${name} threw ${err.javaClass.simpleName}:${err.message?.take(120)}")
                synchronized(lock) { result = Result.failure(err); lock.notifyAll() }
            }
        // 分段等待而不是一次 wait(5000)：取消之后这轮立刻放手，不再占着 worker 线程等满 5 秒。
        // 工具本身（发帧给眼镜、写本地文件）中途断不掉，所以取消只保证「不再等、不再执行下一个」，
        // 已经发出去的那一次由 mutates() 的 request_id 幂等键防重复。
        synchronized(lock) {
            var waited = 0
            while (result == null && waited < 5_000) {
                if (session != gen) break
                lock.wait(200)
                waited += 200
            }
        }
        if (session != gen) {
            VoiceDiag.log("BRAIN tool=$name 等待期间被取消，底层操作可能仍在执行")
            return Result.failure(IllegalStateException("CANCELLED"))
        }
        if (result == null) VoiceDiag.log("BRAIN tool=$name 等待超时，底层操作可能仍在执行（重试靠 request_id 去重）")
        return result ?: Result.failure(IllegalStateException("TOOL_TIMEOUT"))
    }

    // ---- conversation memory ------------------------------------------------------

    private fun appendHistory(messages: JSONArray) {
        ensureHistory()
        if (history.isEmpty()) return
        var chars = 0
        val picked = ArrayList<Turn>()
        for (turn in history.asReversed()) {
            val cost = turn.question.length + turn.answer.length
            if (picked.size >= MAX_HISTORY_TURNS || chars + cost > MAX_HISTORY_CHARS) break
            picked.add(turn); chars += cost
        }
        picked.asReversed().forEach { turn ->
            messages.put(JSONObject().put("role", "user").put("content", turn.question))
            messages.put(JSONObject().put("role", "assistant").put("content", turn.answer))
        }
    }

    private fun ensureHistory() {
        if (historyLoaded) return
        historyLoaded = true
        val file = historyFile ?: return
        runCatching {
            if (!file.exists()) return
            val arr = JSONArray(file.readText())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val q = o.optString("q"); val a = o.optString("a")
                if (q.isBlank() || a.isBlank()) continue
                history.add(Turn(q, a, o.optLong("at")))
            }
        }.onFailure { VoiceDiag.log("BRAIN history load failed ${it.message?.take(80)}") }
    }

    private fun remember(question: String, answer: String) {
        ensureHistory()
        history.add(Turn(question.take(500), answer.take(1500), System.currentTimeMillis()))
        while (history.size > MAX_HISTORY_TURNS * 3) history.removeAt(0)
        val file = historyFile ?: return
        runCatching {
            val arr = JSONArray()
            history.forEach { arr.put(JSONObject().put("q", it.question).put("a", it.answer).put("at", it.at)) }
            file.writeText(arr.toString())
        }.onFailure { VoiceDiag.log("BRAIN history save failed ${it.message?.take(80)}") }
    }

    /** OpenAI tools array from the P0 whitelist (only these are sent — never all 50+). */
    private fun buildTools(): JSONArray {
        val arr = JSONArray()
        fun add(name: String, desc: String, props: JSONObject = JSONObject(), required: JSONArray = JSONArray()) {
            arr.put(JSONObject().put("type", "function").put("function", JSONObject()
                .put("name", name).put("description", desc)
                .put("parameters", JSONObject().put("type", "object").put("properties", props).put("required", required))))
        }
        add("nav_current", "读取当前导航：转向、距离、路名")
        add("lyrics_current", "读取当前歌曲与歌词")
        add("device_state", "读取眼镜连接与显示状态")
        add("todo_read", "读取眼镜待办列表")
        add("schedule_read", "读取眼镜日程")
        add("memory_search", "检索记忆和记录", JSONObject().put("query", JSONObject().put("type", "string").put("description", "检索关键词")), JSONArray().put("query"))
        add("memory_save", "把一段内容写入长期记忆（用户说记住/remember 时用）", JSONObject()
            .put("text", JSONObject().put("type", "string").put("description", "要记住的原文")), JSONArray().put("text"))
        add("record_query", "查询历史记录", JSONObject().put("text", JSONObject().put("type", "string").put("description", "检索文字")), JSONArray().put("text"))
        add("show_notification", "向眼镜发送一条短通知（不画屏）", JSONObject()
            .put("title", JSONObject().put("type", "string")).put("body", JSONObject().put("type", "string")), JSONArray().put("title").put("body"))
        add("todo_add", "添加待办（写入眼镜前会请用户确认）", JSONObject().put("title", JSONObject().put("type", "string")), JSONArray().put("title"))
        add("schedule_add", "添加日程（写入眼镜前会请用户确认）", JSONObject()
            .put("title", JSONObject().put("type", "string")).put("start_time", JSONObject().put("type", "integer")), JSONArray().put("title").put("start_time"))
        // ---- 迁移批次：手机本地能力。不放进这张表的话，tool_choice 指到不存在的工具，
        // 网关会直接 400（实测："tool named todo_local_add in tool_choice is not present in tools"）。
        add("todo_local_add", "在手机本地添加待办（离线可用，不依赖眼镜）", JSONObject()
            .put("text", JSONObject().put("type", "string").put("description", "待办内容"))
            .put("due", JSONObject().put("type", "string").put("description", "可选截止时间 ISO")), JSONArray().put("text"))
        add("todo_local_list", "列出手机本地未完成待办", JSONObject()
            .put("limit", JSONObject().put("type", "integer").put("description", "默认20")))
        add("todo_local_done", "把手机本地待办标记完成；id 可省，直接给待办文字也行（按内容匹配）", JSONObject()
            .put("id", JSONObject().put("type", "string").put("description", "待办 id，不确定可省略"))
            .put("text", JSONObject().put("type", "string").put("description", "待办文字，如 买牛奶")))
        add("calendar_today", "读手机系统日历今天的日程")
        add("ticker_rotate", "算通知条这一格该显示哪条（歌词/通知轮播）", JSONObject()
            .put("lyric", JSONObject().put("type", "string"))
            .put("limit", JSONObject().put("type", "integer")))
        add("notify_recent", "读取手机最近捕获的通知", JSONObject()
            .put("limit", JSONObject().put("type", "integer")))
        add("display_preview", "把镜屏一帧渲染成 PNG 存盘（不推眼镜）", JSONObject()
            .put("nav", JSONObject().put("type", "boolean"))
            .put("action", JSONObject().put("type", "string"))
            .put("distance", JSONObject().put("type", "string"))
            .put("road", JSONObject().put("type", "string"))
            .put("lyric", JSONObject().put("type", "string"))
            .put("next", JSONObject().put("type", "string"))
            .put("voice", JSONObject().put("type", "boolean"))
            .put("ticker", JSONObject().put("type", "string")))
        add("calendar_add", "在手机系统日历新建日程（相对时间先换算成 Unix 秒）", JSONObject()
            .put("title", JSONObject().put("type", "string"))
            .put("start_time", JSONObject().put("type", "integer").put("description", "开始时间 Unix 秒"))
            .put("end_time", JSONObject().put("type", "integer").put("description", "可选结束时间 Unix 秒"))
            .put("location", JSONObject().put("type", "string")), JSONArray().put("title").put("start_time"))
        add("calendar_search", "按关键词搜索手机系统日历未来若干天", JSONObject()
            .put("query", JSONObject().put("type", "string"))
            .put("days", JSONObject().put("type", "integer").put("description", "默认7")))
        // ---- 应用级替换：天气 / 音乐。同样必须出现在这张表里，否则模型看不到、永远 tools=0。
        add("weather_now", "按手机定位读实时天气。只读，不改任何配置")
        add("weather_pin", "把某个城市设为天气城市并推到眼镜首页；会在手机弹确认卡", JSONObject()
            .put("city", JSONObject().put("type", "string").put("description", "城市名，如 杭州")), JSONArray().put("city"))
        add("weather_push", "把已缓存的天气卡重推到眼镜首页")
        add("music_current", "读手机上正在播放的曲目（应用/歌名/歌手/进度/是否在播）")
        add("music_control", "控制手机正在播放的音乐：play / pause / toggle / next / prev", JSONObject()
            .put("action", JSONObject().put("type", "string").put("description", "play / pause / toggle / next / prev")), JSONArray().put("action"))
        // ---- M3：自制工具生成。模型产出声明式 JSON（不产代码），工具名 toolbox_create/install。
        val moduleSchema = JSONObject().put("type", "object").put("description",
            "工具定义 JSON：schemaVersion=1, id(小写字母数字横线), name(≤12字), subtitle, accent∈{primary,dawn,mist,ok,warn,danger}, icon, version=1, " +
            "caps∈{list,checklist,timer,log,reminder,glass_display}, tools(仅白名单), screens(≤5屏, 每屏≤10 blocks), seedItems(可选初始条目)。" +
            "block.type∈{text,card,list,checklist,stepper,timer,progress,image,button,kv,input,sets}; action∈{open,timer.start,timer.stop,log}（平铺参数）。" +
            "sets 组别：{type:sets,target:selected.state.done,max:4,seconds:90}，max 1..12，seconds 可选，每组可打勾并单独计时。")
        add("toolbox_create", "校验一个自制工具草稿（只读不落盘）：把用户要的工具转成 module JSON 传进来，返回是否通过+预览摘要或结构化错误。失败就按错误修正后重试本工具。",
            JSONObject().put("module", moduleSchema), JSONArray().put("module"))
        add("toolbox_install", "把已通过的 toolbox_create 草稿落盘安装（会弹确认卡）。仅在 toolbox_create 返回 ok=true 后调用，原样传同一个 module JSON。",
            JSONObject().put("module", moduleSchema), JSONArray().put("module"))
        add("toolbox_item_add", "给已装好的自制工具追加内容条目（不改结构、不升版本、不弹确认卡）。用户说“再加一个动作/再加一道菜/再加一个习惯”时用；items 里每项 {id,title,meta,tags}，id 用小写字母数字横线，title ≤40 字。",
            JSONObject()
                .put("toolId", JSONObject().put("type", "string").put("description", "要加内容的工具 id，如 fitness-basic"))
                .put("items", JSONObject().put("type", "array").put("description", "条目数组：{id,title,meta,tags}")),
            JSONArray().put("toolId").put("items"))
        return arr
    }
}

/** A "this tool writes to the device" question awaiting a tap in the Assistant UI. */
internal data class ToolConfirm(val id: String, val name: String, val detail: String)

/**
 * Single in-flight confirmation gate. The brain thread blocks here (it is its own thread, so
 * blocking is free) while the UI shows an Allow/Deny card; unanswered after
 * [LocalBrain.CONFIRM_TIMEOUT_MS] counts as deny.
 */
internal object ToolConfirmGate {
    @Volatile var pending: ToolConfirm? = null
        private set
    private var latch: CountDownLatch? = null
    @Volatile private var allow = false

    fun request(name: String, detail: String, notify: () -> Unit): Boolean {
        val id = java.util.UUID.randomUUID().toString().take(8)
        val l = CountDownLatch(1)
        allow = false
        latch = l
        pending = ToolConfirm(id, name, detail)
        notify()
        val answered = l.await(LocalBrain.CONFIRM_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        pending = null
        latch = null
        return answered && allow
    }

    fun resolve(id: String, allowed: Boolean) {
        if (pending?.id != id) return
        allow = allowed
        latch?.countDown()
    }

    fun cancel() {
        allow = false
        pending = null
        latch?.countDown()
    }
}