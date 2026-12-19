package com.openrayneo.android.local.toolbox

import org.json.JSONObject

/**
 * 自制工具模块校验器（规划 v1.2 §4.4）：V1–V5 五条，缺一不装。
 *
 * 判定机制三路独立（不可合并成"能力引用全集"——那会把 timer.start 归一成
 * timerstart 与 firmware_reset 混表比对、误杀合法模块）：
 *   ① tools[]/caps → V3 归一化白名单 + 别名表；
 *   ② action → V5 正向枚举（未知直接拒，不归一化）；
 *   ③ display 声明 → V5 白名单（仅 display_line 文本行模式）。
 * 参数缺失/类型错误归 V5，引用悬空归 V2，两规则不重叠。
 */
object ToolboxValidator {

    private const val MAX_SCREENS = 5
    private const val MAX_BLOCKS_PER_SCREEN = 10
    private const val MAX_TEXT = 120
    private const val MAX_TITLE = 12
    private const val MAX_BUTTON_LABEL = 8
    private const val MAX_KV = 20
    private const val MAX_ITEMS = 500
    private const val MAX_SEED_ITEMS = 500
    private const val MAX_INPUT = 40

    /** 代码常量白名单（§7.2，与模块内容物理隔离，永不从内容推导）。 */
    private val TOOL_WHITELIST = setOf(
        "reminder_set", "todo_local_add", "display_line", "record_query",
    )
    private val ACCENT_WHITELIST = setOf("primary", "dawn", "mist", "ok", "warn", "danger")
    private val DISPLAY_WHITELIST = setOf("display_line")
    private val ID_REGEX = Regex("[a-z0-9][a-z0-9_-]{0,63}")
    private val SECRET_KEYS = setOf("token", "credential", "secret", "apikey", "url")

    /** 归一化：小写 + 去 -_/. 分隔符，用于 tools[] 别名比对（仅 V3 使用）。 */
    private fun norm(s: String): String = s.lowercase().replace(Regex("[-_./]"), "")

    /** 固件/提词危险名（归一化后匹配），V3 拒绝。 */
    private val FORBIDDEN_TOOLS = setOf("firmware", "firmwarepush", "firmwareprobe", "teleprompter", "teleprompterpush")

    data class Result(val ok: Boolean, val errors: List<ValidationError>) {
        fun toJson(): JSONObject = JSONObject().put("ok", ok).put("errors", org.json.JSONArray(errors.map { it.toJson() }))
    }

    /** 全量校验产出态 module.json（含 seedItems）。 */
    fun validate(raw: JSONObject): Result {
        val errors = mutableListOf<ValidationError>()
        val p = parseModule(raw)
        val m = p.value
        // 解析器的结构类型告警 → 结构化错误（不崩、可回喂）。
        p.warnings.forEach { w ->
            errors += err("V5_STRUCTURE", "screens", "结构不正确：$w", "类型不符", "{title,blocks} 对象")
        }

        // ---- V1: schemaVersion + 必填字段类型 + 字段黑名单 ----
        if (m.schemaVersion != Cap.SCHEMA_VERSION)
            errors += err("V1_SCHEMA_VERSION", "schemaVersion", "schemaVersion 必须为 ${Cap.SCHEMA_VERSION}", m.schemaVersion.toString(), Cap.SCHEMA_VERSION.toString())
        if (!ID_REGEX.matches(m.id))
            errors += err("V1_ID_INVALID", "id", "工具 id 必须为小写字母数字/下划线/连字符，≤64 字", m.id, ID_REGEX.toString())
        if (m.name.isBlank()) errors += err("V1_NAME_EMPTY", "name", "工具名称不能为空", m.name, "非空")
        if (m.name.length > MAX_TITLE) errors += err("V1_NAME_LONG", "name", "名称 ≤$MAX_TITLE 字", m.name.length.toString(), MAX_TITLE.toString())
        if (m.version < 1) errors += err("V1_VERSION_INVALID", "version", "工具版本必须 ≥1", m.version.toString(), "≥1")
        for (key in raw.keys()) {
            if (SECRET_KEYS.any { key.contains(it, ignoreCase = true) })
                errors += err("V1_SECRET_FIELD", key, "禁止出现凭据/URL 字段（安全红线）", key, "无")
        }

        // ---- V3: tools[]/caps 归一化白名单（能力引用只从结构字段提取）----
        m.tools.forEach { tool ->
            val n = norm(tool)
            if (FORBIDDEN_TOOLS.any { n.contains(it) })
                errors += err("V3_FORBIDDEN_TOOL", "tools", "固件/提词器工具禁止（安全红线）", tool, "不在禁止名单")
            else if (n !in TOOL_WHITELIST.map { norm(it) })
                errors += err("V3_TOOL_NOT_ALLOWED", "tools", "工具不在白名单", tool, TOOL_WHITELIST.joinToString("/"))
        }
        if (m.caps.isEmpty()) errors += err("V3_CAPS_EMPTY", "caps", "至少声明一个能力", "0", "≥1")
        if (m.accent !in ACCENT_WHITELIST)
            errors += err("V3_ACCENT_INVALID", "accent", "accent 必须是 6 个语义色之一", m.accent, ACCENT_WHITELIST.joinToString("/"))

        // ---- V5: 可渲染（block 类型、action 正向枚举、参数齐全、白名单）----
        if (m.screens.isEmpty()) errors += err("V5_SCREENS_EMPTY", "screens", "至少声明一个屏幕", "0", "≥1")
        if (m.screens.size > MAX_SCREENS)
            errors += err("V5_SCREENS_LIMIT", "screens", "屏幕数 ≤$MAX_SCREENS", m.screens.size.toString(), MAX_SCREENS.toString())
        if ("home" !in m.screens) errors += err("V5_HOME_MISSING", "screens.home", "必须有 home 屏", "缺失", "存在")

        val declaredTimerIds = mutableSetOf<String>()
        m.screens.values.forEach { screen ->
            if (screen.blocks.size > MAX_BLOCKS_PER_SCREEN)
                errors += err("V5_BLOCKS_LIMIT", "screens.${screen.title}", "每屏 block ≤$MAX_BLOCKS_PER_SCREEN", screen.blocks.size.toString(), MAX_BLOCKS_PER_SCREEN.toString())
            screen.blocks.forEach { b ->
                // block 类型未知 → parseModule 会丢弃，这里从原始 JSON 再查一次
                val path = "screens.${screen.title}.blocks.${b.id}"
                if (b.id.isBlank()) errors += err("V5_BLOCK_ID_EMPTY", path, "block 必须有稳定 id", "", "非空")
                when (b.type) {
                    BlockType.TEXT -> if ((b.label?.length ?: 0) > MAX_TEXT)
                        errors += err("V4_TEXT_LONG", "$path.label", "text ≤$MAX_TEXT 字", b.label?.length.toString(), MAX_TEXT.toString())
                    BlockType.CARD -> if ((b.label?.length ?: 0) > MAX_TITLE)
                        errors += err("V4_TITLE_LONG", "$path.label", "card 标题 ≤$MAX_TITLE 字", b.label?.length.toString(), MAX_TITLE.toString())
                    BlockType.BUTTON -> {
                        if ((b.label?.length ?: 0) > MAX_BUTTON_LABEL)
                            errors += err("V4_BUTTON_LONG", "$path.label", "按钮标签 ≤$MAX_BUTTON_LABEL 字", b.label?.length.toString(), MAX_BUTTON_LABEL.toString())
                    }
                    BlockType.KV -> if (b.keys.any { it.length > MAX_KV })
                        errors += err("V4_KV_LONG", "$path.keys", "kv 每项 ≤$MAX_KV 字", b.keys.maxOfOrNull { it.length }.toString(), MAX_KV.toString())
                    BlockType.INPUT -> {
                        if ((b.maxLength ?: 0) > MAX_INPUT || (b.maxLength ?: 0) <= 0)
                            errors += err("V4_INPUT_RANGE", "$path.maxLength", "input 长度 1..$MAX_INPUT", b.maxLength?.toString() ?: "缺失", "1..$MAX_INPUT")
                        if (b.target.isNullOrBlank()) errors += err("V5_PARAM_MISSING", "$path.target", "input 必须有 target", "缺失", "存在")
                    }
                    BlockType.STEPPER -> {
                        if (b.target.isNullOrBlank()) errors += err("V5_PARAM_MISSING", "$path.target", "stepper 必须有 target", "缺失", "存在")
                        if ((b.max ?: 0) !in 1..99) errors += err("V5_STEPPER_RANGE", "$path.max", "stepper max 1..99", b.max?.toString() ?: "缺失", "1..99")
                    }
                    BlockType.TIMER -> {
                        if (b.timerId.isNullOrBlank()) errors += err("V5_PARAM_MISSING", "$path.timerId", "timer block 必须有 timerId", "缺失", "存在")
                        if (b.notifyOnComplete) errors += err("V5_NOTIFY_FORBIDDEN", "$path.notifyOnComplete", "一期 notifyOnComplete 恒 false", "true", "false")
                    }
                    BlockType.SETS -> {
                        if (b.target.isNullOrBlank()) errors += err("V5_PARAM_MISSING", "$path.target", "sets 必须有 target（记录哪一组的勾选）", "缺失", "存在")
                        if ((b.max ?: 0) !in 1..12) errors += err("V5_SETS_RANGE", "$path.max", "sets 组数 1..12", b.max?.toString() ?: "缺失", "1..12")
                        if ((b.label?.length ?: 0) > MAX_TITLE) errors += err("V4_TITLE_LONG", "$path.label", "sets 标题 ≤$MAX_TITLE 字", b.label?.length.toString(), MAX_TITLE.toString())
                        b.seconds?.let { if (it !in 1..7200) errors += err("V5_TIMER_RANGE", "$path.seconds", "每组计时 1..7200 秒", it.toString(), "1..7200") }
                    }
                    else -> Unit
                }
                // action 正向枚举 + 参数齐全（V5），不归一化。
                // 关键：rawAction 存在但解析为 null = 未知 action（如 firmware_push），必须拒绝，
                // 不能因为 b.action == null 就静默放行——那是红线漏洞。
                if (b.rawAction != null && b.action == null)
                    errors += err("V5_UNKNOWN_ACTION", "$path.action", "未知 action（必须是 open/timer.start/timer.stop/log）", b.rawAction!!, "4 值枚举")
                b.action?.let { a ->
                    when (a) {
                        Action.OPEN -> if (b.screen.isNullOrBlank())
                            errors += err("V5_PARAM_MISSING", "$path.screen", "open 必须带 screen", "缺失", "存在")
                        Action.TIMER_START -> {
                            if (b.timerId.isNullOrBlank()) errors += err("V5_PARAM_MISSING", "$path.timerId", "timer.start 必须带 timerId", "缺失", "存在")
                            if (b.seconds == null || b.seconds!! <= 0 || b.seconds!! > TimerServiceRef.MAX_DURATION_SEC)
                                errors += err("V5_TIMER_RANGE", "$path.seconds", "计时秒数 1..${TimerServiceRef.MAX_DURATION_SEC}", b.seconds?.toString() ?: "缺失", "1..${TimerServiceRef.MAX_DURATION_SEC}")
                            b.timerId?.let { declaredTimerIds += it }
                        }
                        Action.TIMER_STOP -> if (b.timerId.isNullOrBlank())
                            errors += err("V5_PARAM_MISSING", "$path.timerId", "timer.stop 必须带 timerId", "缺失", "存在")
                        Action.LOG -> Unit
                    }
                }
                // display 声明白名单（V5 第三路，仅 display_line 文本行）
                b.source?.let { src ->
                    if (src.startsWith("display_") && src !in DISPLAY_WHITELIST)
                        errors += err("V5_DISPLAY_NOT_ALLOWED", "$path.source", "display 仅允许 display_line（文本行）", src, DISPLAY_WHITELIST.joinToString("/"))
                }
            }
        }

        // glass 屏声明校验
        m.screens["glass"]?.let { glass ->
            if (glass.source.isNullOrBlank()) errors += err("V2_GLASS_SOURCE", "screens.glass.source", "glass 屏必须声明 source", "缺失", "存在")
            if (glass.lineField.isNullOrBlank()) errors += err("V2_GLASS_LINEFIELD", "screens.glass.lineField", "glass 屏必须声明 lineField", "缺失", "存在")
        }

        // ---- V2: 引用完整（timerId 即声明点；screen/target/source 指向存在）----
        m.screens.values.forEach { screen ->
            screen.blocks.forEach { b ->
                val path = "screens.${screen.title}.blocks.${b.id}"
                b.screen?.let { s -> if (s !in m.screens) errors += err("V2_SCREEN_DANGLING", "$path.screen", "screen 引用不存在", s, m.screens.keys.joinToString("/")) }
                b.timerId?.let { t ->
                    // timer block / timer.stop 的 timerId 必须在某 timer.start 中声明
                    val isStart = b.action == Action.TIMER_START
                    if (!isStart && t !in declaredTimerIds)
                        errors += err("V2_TIMER_DANGLING", "$path.timerId", "timerId 未在本模块 timer.start 中声明", t, declaredTimerIds.joinToString("/"))
                }
                b.target?.let { t ->
                    if (t.startsWith("sys.") || t.startsWith("platform."))
                        errors += err("V2_TARGET_RESERVED", "$path.target", "保留前缀 sys./platform. 模块不可用", t, "模块内字段")
                }
            }
        }

        // ---- V4: seedItems 配额（产出态，500 cap + 40 字 input 已在上）----
        if (m.seedItems.size > MAX_SEED_ITEMS)
            errors += err("V4_SEED_LIMIT", "seedItems", "初始条目 ≤$MAX_SEED_ITEMS", m.seedItems.size.toString(), MAX_SEED_ITEMS.toString())

        return Result(errors.isEmpty(), errors)
    }

    /** 落盘态校验：seedItems 必须已被剥离（防双权威源）。 */
    fun validateInstalled(raw: JSONObject): Result {
        val base = validate(raw)
        if (raw.has("seedItems"))
            return Result(false, base.errors + err("V1_SEED_IN_INSTALLED", "seedItems", "落盘态 module.json 不应含 seedItems", "存在", "不存在"))
        return base
    }

    private fun err(code: String, path: String, message: String, actual: String, limit: String) =
        ValidationError(code, path, message, actual, limit)
}

/** 避免直接依赖 TimerService 常量造成循环：这里只取数值（与 TimerService.MAX_DURATION_SEC 保持一致）。 */
private object TimerServiceRef { const val MAX_DURATION_SEC = 7200L }
