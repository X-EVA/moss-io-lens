package com.openrayneo.android.local

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 手机本地能力的统一入口：本地待办、系统日历、显示仲裁。
 *
 * 这批东西是从云主机的 plugin 骨架迁移过来的。迁移的动机是上一轮复测暴露的事实：
 * 待办/日程原来只读写眼镜（走 RFCOMM），眼镜不在（BLE-only、没连、模拟器）就全都失败。
 * 本地这套不依赖眼镜，MCP 外部 agent 与手机对话都能直接用。
 *
 * 命名统一带前缀：todo_local_* / calendar_* / display_frame，避免和眼镜侧同名工具打架。
 */
object LocalHub {

    /**
     * 供 LocalBrain 拼系统提示用。LocalBrain 手里没有 Context，这里留一个应用级引用，
     * 免得为了一句"现在有哪些待办"再改一整条构造链。
     */
    @Volatile
    var appContext: Context? = null

    /**
     * 事实快照：把真实待办直接写进系统提示。
     *
     * 为什么不靠"让模型先调 todo_local_list"：实测小模型不照做，仍然凭上下文记忆答
     * "没有买牛奶这条"，而实际有两条。给事实比给规则有效。
     */
    /**
     * 状态快照：每轮对话前把真实数据写进 system，而不是写"你应该先查一下"的规则。
     *
     * 为什么给事实不给规则：4B 级小模型基本无视指令式规则，但它不会无视摆在眼前的数据。
     * 实测同一句 "what todos do i have"，只写规则时 tools=0 且答"没有买牛奶"；
     * 注入 70 字符快照后，不用调工具就答对，还顺手拿着里面的 id 调了 todo_local_done。
     *
     * 代价控制：只放"下一场日程 + 最多 3 条日程 + 待办"，合计两三百字符，随对话轮次重算。
     */
    fun snapshot(limit: Int = 8, eventLimit: Int = 3): String {
        val ctx = appContext ?: return ""
        val now = System.currentTimeMillis()
        val sb = StringBuilder()

        runCatching {
            val store = todo(ctx)
            val items = store.list(limit)
            if (items.isEmpty()) sb.append("当前本地待办：无（pending=0）")
            else {
                sb.append("当前本地待办（真实数据，以此为准，不要凭记忆猜）：\n")
                items.forEach {
                    sb.append("· [").append(it.id).append("] ").append(it.text)
                    if (!it.dueIso.isNullOrBlank()) sb.append("（截止 ").append(it.dueIso).append("）")
                    sb.append('\n')
                }
                sb.append("共 ").append(store.pendingCount()).append(" 条未完成")
            }
        }.onFailure { sb.append("当前本地待办：读取失败（").append(it.message).append("）") }

        runCatching {
            if (!calendar(ctx).canRead()) {
                sb.append("\n今日日程：无日历读权限，读不到（不要编造日程）")
            } else {
                val evs = CalLogic.normalize(calendar(ctx).today(now)).filter { !it.allDay }
                sb.append("\n").append(CalLogic.overview(evs, now))
                val upcoming = evs.filter { it.endMs + 60_000 > now }.take(eventLimit)
                if (upcoming.isNotEmpty()) {
                    sb.append("\n")
                    upcoming.forEach { sb.append("· [").append(it.id).append("] ").append(CalLogic.line(it, now)).append('\n') }
                }
            }
        }.onFailure { sb.append("\n今日日程：读取失败（").append(it.message).append("）") }

        // 眼镜现状（连接态 / 正在导航 / 当前歌词）由 BridgeService 注册，读的是同一份 3081 缓存，
        // 不在本地再存一份，避免"快照说连着、实际已断"的双份状态。
        runCatching { liveProvider?.invoke() }.getOrNull()?.takeIf { it.isNotBlank() }?.let {
            sb.append("\n").append(it)
        }

        VoiceDiag.log("HUB snapshot todo+cal+live chars=${sb.length}")
        return sb.toString()
    }

    /** 由 BridgeService.onCreate 注入；返回"眼镜：… / 导航：… / 歌词：…"这种短行。 */
    @Volatile
    var liveProvider: (() -> String)? = null

    // ---------------------------------------------------------------- 存储

    private var todoStore: FileTodoStore? = null
    private var phoneCal: PhoneCalendar? = null

    @Synchronized
    fun todo(context: Context): FileTodoStore =
        todoStore ?: FileTodoStore(File(context.filesDir, "todo-local.txt"))
            .also { it.load(); todoStore = it }

    @Synchronized
    fun calendar(context: Context): PhoneCalendar =
        phoneCal ?: PhoneCalendar(context.applicationContext).also { phoneCal = it }

    // ---------------------------------------------------------------- 仲裁器

    /**
     * 与 plugins.catalog.json 对齐的显示优先级：导航 > 助手 overlay > 提醒 > 歌词 > 通知。
     * 歌词的 claim 是 TICKER（它永远不占主区），导航在场时由仲裁器直接遮蔽。
     */
    private val PLUGINS = listOf(
        PluginDef("nav", 90, Claim.MAIN, Fallback.HIDE),
        PluginDef("assistant", 80, Claim.OVERLAY, Fallback.HIDE),
        PluginDef("reminder", 70, Claim.TICKER, Fallback.HIDE),
        PluginDef("lyrics", 60, Claim.TICKER, Fallback.TICKER),
        PluginDef("notify", 40, Claim.TICKER, Fallback.HIDE),
    )

    /**
     * 算一帧。参数是「这一刻谁在场」，不是持久状态——每次调用现算，
     * 这样 MCP 侧可以带着假想状态来验证仲裁结果（不需要真眼镜）。
     */
    fun frameFor(nav: Boolean, lyrics: Boolean, voice: Boolean, notify: Int = 0): JSONObject {
        val arbiter = DisplayArbiter(PLUGINS)
        if (nav) arbiter.activate("nav")
        if (lyrics) arbiter.activate("lyrics")
        arbiter.setVoiceActive(voice)
        repeat(notify.coerceIn(0, 5)) { arbiter.activate("notify", ttlMs = 6_000L) }
        val f = arbiter.frame()
        return JSONObject()
            .put("main", f.main ?: "")
            .put("ticker", f.ticker ?: "")
            .put("tickerQueue", JSONArray(f.tickerQueue))
            .put("overlay", f.overlay ?: "")
            .put("hidden", JSONArray(f.hidden))
            .put("lyricsShown", !f.hidden.contains("lyrics"))
    }

    // ---------------------------------------------------------------- 分发

    private fun text(args: JSONObject): String =
        args.optString("text").ifBlank { args.optString("title") }.trim()

    /** 认领这些工具名就返回结果，不是自己的返回 null，由 BridgeService 继续往下走。 */
    fun dispatch(name: String, args: JSONObject, context: Context): Result<JSONObject>? = when (name) {
        "todo_local_add" -> {
            val t = text(args)
            if (t.isBlank()) Result.failure(IllegalArgumentException("待办内容不能为空"))
            else runCatching {
                val due = args.optString("due").trim().ifBlank { null }
                val todo = todo(context).add(t, due)
                JSONObject().put("added", true).put("id", todo.id).put("text", todo.text)
                    .put("due", todo.dueIso ?: "").put("pending", todo(context).pendingCount())
            }
        }

        "todo_local_list" -> runCatching {
            val items = todo(context).list(args.optInt("limit", 20))
            JSONObject().put("count", items.size).put("pending", todo(context).pendingCount())
                .put("items", JSONArray().apply {
                    items.forEach {
                        put(JSONObject().put("id", it.id).put("text", it.text).put("due", it.dueIso ?: ""))
                    }
                })
        }

        "todo_local_done" -> {
            val idRaw = args.optString("id").trim()
            val textQ = text(args)
            if (idRaw.isBlank() && textQ.isBlank()) Result.failure(IllegalArgumentException("缺少待办 id 或内容，先 todo_local_list 查"))
            else runCatching {
                val store = todo(context)
                val pending = store.list(50)
                fun norm(s: String) = s.trim().lowercase()
                var id = idRaw
                var note = ""
                if (pending.none { it.id == idRaw }) {
                    // 模型经常把待办文字当 id 传进来。按内容兜底匹配一次，
                    // 匹配不到就把现有条目回给它，别用 done:false 让它以为"没完成"。
                    val q = textQ.ifBlank { idRaw }
                    val hits = pending.filter { norm(it.text).contains(norm(q)) && q.isNotBlank() }
                    when {
                        hits.size == 1 -> { id = hits[0].id; note = "按内容匹配到「${hits[0].text}」" }
                        hits.size > 1 -> throw IllegalArgumentException(
                            "有多条待办包含「$q」，请用 id 指定：" + hits.joinToString("；") { "${it.id}=${it.text}" })
                        else -> throw IllegalArgumentException(
                            "没有找到「$q」。现有待办：" + pending.take(10).joinToString("；") { "${it.id}=${it.text}" })
                    }
                }
                val ok = store.done(id)
                JSONObject().put("done", ok).put("id", id).put("pending", store.pendingCount()).put("note", note)
            }
        }

        "calendar_today" -> runCatching {
            val cal = calendar(context)
            if (!cal.canRead()) throw IllegalStateException("没有日历读取权限：先在系统设置里给本应用授权")
            val now = System.currentTimeMillis()
            val evs = cal.today(now)
            JSONObject().put("count", evs.size)
                .put("overview", CalLogic.overview(evs, now))
                .put("lines", JSONArray().apply { evs.take(5).forEach { put(CalLogic.line(it, now)) } })
        }

        "calendar_search" -> runCatching {
            val cal = calendar(context)
            if (!cal.canRead()) throw IllegalStateException("没有日历读取权限：先在系统设置里给本应用授权")
            val now = System.currentTimeMillis()
            val days = args.optInt("days", 7).coerceIn(1, 60)
            val evs = cal.search(args.optString("query").trim(), days, now)
            JSONObject().put("count", evs.size).put("days", days)
                .put("lines", JSONArray().apply { evs.take(10).forEach { put(CalLogic.line(it, now)) } })
        }

        /**
         * 写手机日历。时间只收 Unix 秒（兼容误传毫秒）。
         *
         * 400 天硬校验：小模型没有时钟，实测把"明天下午 3 点"算成 2024 年。
         * 与其把脏数据写进用户日历，不如退回去让它按 system 里的"现在时间"重算。
         */
        "calendar_add" -> {
            val title = text(args)
            val startRaw = args.optLong("start_time", 0L)
            when {
                title.isBlank() -> Result.failure(IllegalArgumentException("日程标题不能为空"))
                startRaw <= 0L -> Result.failure(IllegalArgumentException("缺少开始时间 start_time（Unix 秒），先与用户确认具体时间"))
                else -> {
                    val startMs = if (startRaw < 100_000_000_000L) startRaw * 1000 else startRaw
                    val now = System.currentTimeMillis()
                    if (Math.abs(startMs - now) > 400L * 24 * 3600_000L) {
                        Result.failure(IllegalArgumentException(
                            "开始时间与现在相差超过 400 天（现在是 " + toIso(now) +
                                "），明显换算错了：请按当前时间重算 Unix 秒后再调用"))
                    } else runCatching {
                        val cal = calendar(context)
                        if (!cal.canWrite()) throw IllegalStateException("没有日历写入权限：先在系统设置里给本应用授权")
                        val endRaw = args.optLong("end_time", 0L)
                        val endMs = if (endRaw > 0L) (if (endRaw < 100_000_000_000L) endRaw * 1000 else endRaw) else 0L
                        val ev = cal.create(
                            title, startMs,
                            if (endMs > startMs) endMs else startMs + 1800_000L,
                            args.optString("location").trim().ifBlank { null },
                        )
                        JSONObject().put("added", true).put("id", ev.id).put("title", ev.title)
                            .put("start", ev.startIso).put("end", ev.endIso ?: "")
                    }
                }
            }
        }

        // ---- 平台唯一计时服务（规划 v1.2 §7.3）----
        // 模块 action、手机 Agent、外部 Agent 三条入口都经 executeTool/mcpCall → LocalHub.dispatch
        // 到这里，共享同一份 TimerService 真相源。controllerModuleId 由门面注入，用于 owner 校验。
        "timer_start" -> {
            val module = args.optString("moduleId").ifBlank { "platform" }
            val timerId = args.optString("timerId")
            val seconds = args.optLong("seconds")
            val label = args.optString("label").ifBlank { timerId }
            val source = args.optString("source").ifBlank { "agent" }
            TimerService.start(module, timerId, seconds, label, source).map { it.toJson() }
        }
        "timer_stop" -> {
            val module = args.optString("moduleId").ifBlank { "platform" }
            val owner = args.optString("ownerModuleId").ifBlank { module }
            val caller = args.optString("callerModuleId").ifBlank { module }
            TimerService.stop(owner, args.optString("timerId"), caller).map { it.toJson() }
        }
        "timer_query" -> runCatching {
            val module = args.optString("moduleId").ifBlank { "" }
            val timerId = args.optString("timerId").ifBlank { null }
            if (module.isBlank()) {
                JSONObject().put("timers", org.json.JSONArray().apply {
                    TimerService.queryAll().forEach { put(it.toJson()) }
                }).put("count", TimerService.queryAll().size)
            } else {
                TimerService.query(module, timerId).getOrThrow().toJson()
            }
        }
        "timer_status" -> runCatching { TimerService.diagnosticsJson() }

        // ---- M3：自制工具生成链路（模型只产 JSON，判定权在代码校验器）----
        "toolbox_create" -> runCatching {
            // 模型产出的 module.json（含 seedItems）作为 raw 参数直接传入；只读校验，不落盘。
            val raw = args.optJSONObject("module") ?: args
            com.openrayneo.android.local.toolbox.ToolboxGateway.create(raw).toJson()
        }
        "toolbox_install" -> runCatching {
            val raw = args.optJSONObject("module") ?: args
            val root = java.io.File(context.filesDir, "tools")
            com.openrayneo.android.local.toolbox.ToolboxGateway.install(raw, root).toJson()
        }
        "toolbox_item_add" -> runCatching {
            // 给已装工具追加条目：只动 items.json，不重建 module、不升版本。
            val root = java.io.File(context.filesDir, "tools")
            val toolId = args.optString("toolId").ifBlank { args.optString("tool_id") }
            com.openrayneo.android.local.toolbox.ToolboxGateway.addItem(args, toolId, root).toJson()
        }

        "reminder_scan" -> runCatching { ReminderDesk.scanAndPush(context) }

        "reminder_status" -> runCatching { ReminderDesk.status() }

        /**
         * 诊断入口：模拟器没有日历账户，用假事件喂引擎验证规则。
         * events: [{"title":"组会","inMinutes":15}]（inMinutes 为距现在多少分钟开始）
         */
        "reminder_debug" -> runCatching {
            val now = System.currentTimeMillis()
            val arr = args.optJSONArray("events") ?: JSONArray()
            val fake = (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val begin = now + o.optInt("inMinutes", 15) * 60_000L
                CalEvent(
                    id = "debug-$now-$i", title = o.optString("title", "测试日程"), beginMs = begin,
                    endMs = begin + 1_800_000L, allDay = false, location = null,
                )
            }
            ReminderDesk.scanDebug(now, fake)
        }

        /**
         * 通知条轮播：歌词和最近通知拼成一条队，按 6 秒一格轮。返回这一格该显示谁。
         */
        "ticker_rotate" -> runCatching {
            val lyricLine = args.optString("lyric").trim()
            val queue = mutableListOf<String>()
            if (lyricLine.isNotBlank()) queue += lyricLine
            NotifyHub.recent(args.optInt("limit", 5)).forEach {
                queue += NotifyHub.oneLine(it)
            }
            if (queue.isEmpty()) {
                JSONObject().put("ticker", "").put("queueSize", 0).put("index", -1)
            } else {
                val slot = args.optLong("slotMs", 6_000L).coerceAtLeast(1_000L)
                val idx = ((System.currentTimeMillis() / slot) % queue.size).toInt()
                JSONObject().put("ticker", queue[idx]).put("queueSize", queue.size)
                    .put("index", idx).put("queue", JSONArray(queue)).put("slotMs", slot)
            }
        }

        "notify_recent" -> runCatching {
            NotifyHub.asJson(args.optInt("limit", 5))
        }

        "notify_clear" -> runCatching {
            NotifyHub.clear()
            JSONObject().put("cleared", true).put("line", NotifyHub.line())
        }

        "display_frame" -> runCatching {
            frameFor(
                nav = args.optBoolean("nav", false),
                lyrics = args.optBoolean("lyrics", true),
                voice = args.optBoolean("voice", false),
                notify = args.optInt("notify", 0),
            )
        }

        /**
         * 把一帧画成 PNG，落在 getExternalFilesDir 下，方便 adb pull 或直接在文件管理器里看。
         * 模拟器阶段这是唯一能验镜屏版式的办法（推屏走 0x13/0x17，没眼镜就发不出去）。
         */
        "display_preview" -> runCatching {
            val navOn = args.optBoolean("nav", false)
            val spec = HudPainter.Spec(
                nav = if (navOn) HudPainter.Nav(
                    action = args.optString("action", "直行"),
                    distText = args.optString("distance", "120m"),
                    road = args.optString("road", ""),
                ) else null,
                lyricCur = args.optString("lyric", "沿着黄昏一直走"),
                lyricNext = args.optString("next", "把路灯当成星座"),
                voice = args.optBoolean("voice", false),
                ticker = args.optString("ticker").ifBlank { null },
            )
            val bmp = HudPainter.render(spec)
            val dir = context.getExternalFilesDir(null) ?: context.filesDir
            val f = File(dir, args.optString("name", "hud-preview").ifBlank { "hud-preview" } + ".png")
            f.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            bmp.recycle()
            JSONObject().put("saved", true).put("path", f.absolutePath)
                .put("w", HudPainter.W).put("h", HudPainter.H).put("bytes", f.length())
        }

        else -> null
    }

    /** 供自检与诊断：本地待办文件里现在有几条。 */
    fun pendingCount(context: Context): Int = todo(context).pendingCount()
}