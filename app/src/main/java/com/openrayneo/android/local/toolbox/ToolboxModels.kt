package com.openrayneo.android.local.toolbox

import org.json.JSONArray
import org.json.JSONObject

/**
 * 自制工具模块的数据契约（规划 v1.2 §4）。
 *
 * 设计主张：工具 = 数据 + 声明式描述，原生运行时渲染；Agent 只产 JSON、不产代码。
 * 这里只定义契约与解析，不碰文件 IO、不碰 UI——落盘由 ToolboxRepository（后续）负责。
 *
 * 版本语义三分（§4.0）：
 * - schemaVersion：每文件各自的格式版本，只用于格式兼容与迁移。
 * - version：工具自身迭代版本（整数），影响用户可见版本与备份目录名。
 * - 备份目录 backup/v{n-1} 的 n = module.version，不是 schemaVersion。
 */

/** 校验错误稳定契约（§4.4）：code 只增不改，是错误回喂链路的稳定依赖。 */
data class ValidationError(
    val code: String,
    val path: String,
    val message: String,
    val actual: String = "",
    val limit: String = "",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("code", code).put("path", path).put("message", message)
        .put("actual", actual).put("limit", limit)
}

/** 写结果稳定契约（§4.0 四张契约表之一）：只记数量不记原文。 */
data class WriteResult(val added: Int = 0, val updated: Int = 0, val skipped: Int = 0, val conflict: Int = 0) {
    fun toJson(): JSONObject = JSONObject()
        .put("added", added).put("updated", updated).put("skipped", skipped).put("conflict", conflict)
}

/** 模块能力声明（一期冻结 6 个，规划 §4.1）。 */
enum class Cap { LIST, CHECKLIST, TIMER, LOG, REMINDER, GLASS_DISPLAY;

    companion object {
        const val SCHEMA_VERSION = 1
        val ACTIVE = values().toSet()
        fun from(s: String): Cap? = values().firstOrNull { it.name == s.uppercase() }
    }
}

/** 组件类型（一期 11 种 + M5 追加 sets 组别，共 12 种，规划 §4.2）。 */
enum class BlockType {
    TEXT, CARD, LIST, CHECKLIST, STEPPER, TIMER, PROGRESS, IMAGE, BUTTON, KV, INPUT, SETS;

    companion object {
        fun from(s: String): BlockType? = values().firstOrNull { it.name == s.uppercase() }
    }
}

/** action 枚举（一期冻结 4 值，规划 §4.2；V5 正向枚举，未知直接拒）。 */
enum class Action { OPEN, TIMER_START, TIMER_STOP, LOG;

    companion object {
        fun from(s: String): Action? = when (s.lowercase()) {
            "open" -> OPEN
            "timer.start" -> TIMER_START
            "timer.stop" -> TIMER_STOP
            "log" -> LOG
            else -> null
        }
    }
}

/** 单个 block 声明（带稳定 id 支持 block 级 patch，规划 §4.1）。 */
data class BlockDecl(
    val id: String,
    val type: BlockType,
    val source: String? = null,
    val filter: String? = null,
    val target: String? = null,
    val keys: List<String> = emptyList(),
    val label: String? = null,
    val action: Action? = null,
    val rawAction: String? = null, // 原始 action 字符串：未知值由 V5 正向枚举拒绝，不被静默转 null 放行
    val screen: String? = null,
    val timerId: String? = null,
    val seconds: Long? = null,
    val max: Int? = null,
    val maxLength: Int? = null,
    val kind: String? = null,
    val notifyOnComplete: Boolean = false,
) {
    companion object {
        fun fromJson(json: JSONObject): BlockDecl? {
            val type = BlockType.from(json.optString("type")) ?: return null
            val actionRaw = json.optString("action")
            return BlockDecl(
                id = json.optString("id"),
                type = type,
                source = json.optString("source").ifBlank { null },
                filter = json.optString("filter").ifBlank { null },
                target = json.optString("target").ifBlank { null },
                keys = json.optJSONArray("keys")?.let { arr -> (0 until arr.length()).map { arr.optString(it) } } ?: emptyList(),
                label = json.optString("label").ifBlank { null },
                action = if (actionRaw.isBlank()) null else Action.from(actionRaw),
                rawAction = actionRaw.ifBlank { null },
                screen = json.optString("screen").ifBlank { null },
                timerId = json.optString("timerId").ifBlank { null },
                seconds = if (json.has("seconds")) json.optLong("seconds") else null,
                max = if (json.has("max")) json.optInt("max") else null,
                maxLength = if (json.has("maxLength")) json.optInt("maxLength") else null,
                kind = json.optString("kind").ifBlank { null },
                notifyOnComplete = json.optBoolean("notifyOnComplete", false),
            )
        }
    }
}

/**
 * 把列表 block 的 filter 反解成条目 tags（M6 ③）。
 *
 * filter 语法：逗号分隔的若干个条件，`k=v` 表示「标签里必须有 k=v」，`k!=v` 表示「不能有」，裸词按整标签匹配。
 * 用户从某个筛选列表里「＋ 加一条」时，把这些正向条件写进新条目的 tags，否则新条目会立刻从该列表里消失。
 * 负向条件（!=）不参与——它是排除项，写进去等于自相矛盾。
 */
internal fun tagsFromFilter(filter: String?): List<String> {
    if (filter.isNullOrBlank()) return emptyList()
    return filter.split(",")
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.contains("!=") }
        .map { cond ->
            if (cond.contains("=")) {
                val pair = cond.split("=", limit = 2)
                "${pair[0].trim()}=${pair[1].trim()}"
            } else {
                cond
            }
        }
        .filter { it.length <= 24 && it != "=" }
        .distinct()
}

/** 屏幕声明（含 glass 屏，规划 §4.1/§7.4）。 */
data class ScreenDecl(
    val title: String,
    val blocks: List<BlockDecl>,
    val source: String? = null,
    val lineField: String? = null,
    val filter: String? = null,
    val paging: String? = null,
)

/** 模块定义（module.json）。产出态可含 seedItems，落盘态剥离（规划 v1.2 §6.3）。 */
data class ModuleDef(
    val schemaVersion: Int,
    val id: String,
    val name: String,
    val subtitle: String,
    val accent: String,
    val icon: String,
    val version: Int,
    val caps: List<Cap>,
    val tools: List<String>,
    val screens: Map<String, ScreenDecl>,
    val seedItems: List<ItemDecl> = emptyList(),
) {
    /** 落盘态：剥离 seedItems（唯一权威是 items.json，防双权威源漂移）。 */
    fun forInstall(): JSONObject = toJson(includeSeed = false)

    /** 产出态：含 seedItems，用于预览与校验。 */
    fun toJson(includeSeed: Boolean = true): JSONObject {
        val screensJson = JSONObject()
        screens.forEach { (key, screen) ->
            val blocks = JSONArray()
            screen.blocks.forEach { b ->
                blocks.put(JSONObject().put("id", b.id).put("type", b.type.name.lowercase()).apply {
                    b.source?.let { put("source", it) }; b.filter?.let { put("filter", it) }
                    b.target?.let { put("target", it) }; b.label?.let { put("label", it) }
                    b.action?.let { put("action", when (it) {
                        Action.OPEN -> "open"; Action.TIMER_START -> "timer.start"
                        Action.TIMER_STOP -> "timer.stop"; Action.LOG -> "log"
                    }) }
                    b.screen?.let { put("screen", it) }; b.timerId?.let { put("timerId", it) }
                    b.seconds?.let { put("seconds", it) }; b.max?.let { put("max", it) }
                    b.maxLength?.let { put("maxLength", it) }; b.kind?.let { put("kind", it) }
                    if (b.notifyOnComplete) put("notifyOnComplete", true)
                    if (b.keys.isNotEmpty()) put("keys", JSONArray(b.keys))
                })
            }
            screensJson.put(key, JSONObject().put("title", screen.title).put("blocks", blocks).apply {
                screen.source?.let { put("source", it) }; screen.lineField?.let { put("lineField", it) }
                screen.filter?.let { put("filter", it) }; screen.paging?.let { put("paging", it) }
            })
        }
        return JSONObject()
            .put("schemaVersion", schemaVersion).put("id", id).put("name", name)
            .put("subtitle", subtitle).put("accent", accent).put("icon", icon)
            .put("version", version)
            .put("caps", JSONArray(caps.map { it.name.lowercase() }))
            .put("tools", JSONArray(tools))
            .put("screens", screensJson)
            .apply {
                if (includeSeed && seedItems.isNotEmpty()) put("seedItems", JSONArray(seedItems.map { it.toJson() }))
            }
    }
}

/** 条目声明（items.json）。内容字段与运行态 state 分离，防 auto-lock 误伤 G2。 */
data class ItemDecl(
    val id: String,
    val title: String,
    val meta: String = "",
    val tags: List<String> = emptyList(),
    val image: String? = null,
    val locked: Boolean = false,
    val updatedBy: String = "agent",
    val updatedAt: String = "",
    val rev: Int = 1,
    val baseRev: Int? = null, // 乐观锁基线：写请求带 baseRev，不匹配则冲突（§4.3）
    val state: Map<String, Any> = emptyMap(),
    val deletedAt: String? = null,
    val deletedBy: String? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("title", title).put("meta", meta)
        .put("tags", JSONArray(tags)).put("locked", locked)
        .put("updatedBy", updatedBy).put("updatedAt", updatedAt).put("rev", rev)
        .apply {
            baseRev?.let { put("baseRev", it) }
            image?.let { put("image", it) }
            if (state.isNotEmpty()) put("state", JSONObject(state))
            deletedAt?.let { put("deletedAt", it) }
            deletedBy?.let { put("deletedBy", it) }
        }

    companion object {
        fun fromJson(json: JSONObject): ItemDecl = ItemDecl(
            id = json.optString("id"),
            title = json.optString("title"),
            meta = json.optString("meta"),
            tags = json.optJSONArray("tags")?.let { arr -> (0 until arr.length()).map { arr.optString(it) } } ?: emptyList(),
            image = json.optString("image").ifBlank { null },
            locked = json.optBoolean("locked", false),
            updatedBy = json.optString("updatedBy").ifBlank { "agent" },
            updatedAt = json.optString("updatedAt"),
            rev = json.optInt("rev", 1),
            baseRev = if (json.has("baseRev")) json.optInt("baseRev") else null,
            state = json.optJSONObject("state")?.let { obj -> obj.keys().asSequence().associateWith { obj.get(it) } } ?: emptyMap(),
            deletedAt = json.optString("deletedAt").ifBlank { null },
            deletedBy = json.optString("deletedBy").ifBlank { null },
        )
    }
}

/**
 * 解析 module.json（产出态含 seedItems）。未知 action 保留为 null 由校验器 V5 拒绝。
 *
 * 健壮性：模型产物的结构类型可能不合规（实测 qwen4 会把 screens.home 写成 blocks 数组
 * 而非 {title,blocks} 对象）。解析器**绝不抛异常**——能解析的尽力解析，解析不了的
 * 记入 warnings 并跳屏，由校验器据此给出结构化 V2/V5 错误回喂，而不是让整轮崩成 TOOL_ERROR。
 */
fun parseModule(json: JSONObject): ParseResult<ModuleDef> {
    val warnings = mutableListOf<String>()
    val caps = json.optJSONArray("caps")?.let { arr ->
        (0 until arr.length()).mapNotNull { Cap.from(arr.optString(it)) }
    } ?: emptyList()
    val screens = JSONObject()
    json.optJSONObject("screens")?.keys()?.forEach { key ->
        val rawScreen = json.optJSONObject("screens")?.opt(key)
        if (rawScreen !is JSONObject) {
            // 结构类型错误：如 home 直接是 JSONArray（模型把 blocks 数组当成了屏对象）。
            warnings += "screens.$key 应为 {title,blocks} 对象，实际是 ${rawScreen?.javaClass?.simpleName ?: "缺失"}"
            return@forEach
        }
        val s = rawScreen
        val blocks = s.optJSONArray("blocks")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i)
                if (o == null) {
                    warnings += "screens.$key.blocks[$i] 应为对象"
                    null
                } else BlockDecl.fromJson(o)
            }
        } ?: emptyList()
        screens.put(key, ScreenDecl(
            title = s.optString("title"), blocks = blocks,
            source = s.optString("source").ifBlank { null },
            lineField = s.optString("lineField").ifBlank { null },
            filter = s.optString("filter").ifBlank { null },
            paging = s.optString("paging").ifBlank { null },
        ))
    }
    val seeds = json.optJSONArray("seedItems")?.let { arr ->
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i)
            if (o == null) { warnings += "seedItems[$i] 应为对象"; null } else ItemDecl.fromJson(o)
        }
    } ?: emptyList()
    return ParseResult(ModuleDef(
        schemaVersion = json.optInt("schemaVersion", 0),
        id = json.optString("id"), name = json.optString("name"),
        subtitle = json.optString("subtitle"), accent = json.optString("accent"),
        icon = json.optString("icon"), version = json.optInt("version", 1),
        caps = caps, tools = json.optJSONArray("tools")?.let { arr ->
            (0 until arr.length()).map { arr.optString(it) }
        } ?: emptyList(),
        screens = screens.let { obj -> obj.keys().asSequence().associateWith { obj.get(it) as ScreenDecl } },
        seedItems = seeds,
    ), warnings = warnings)
}

data class ParseResult<T>(val value: T, val warnings: List<String> = emptyList())
