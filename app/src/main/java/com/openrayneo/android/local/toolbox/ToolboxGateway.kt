package com.openrayneo.android.local.toolbox

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 工具生成链路的确定性引擎（规划 v1.2 §6.3 / M3）。
 *
 * 职责边界：
 * - 模型只产 JSON（module.json + seedItems），不产可执行代码——由 LocalBrain 的
 *   toolbox_create 工具携带 JSON 进到本引擎。
 * - 本引擎做 V1–V5 校验（判定权在代码，不在模型自检），产出**预览摘要**或结构化错误。
 * - 落盘（install）经 Repository，seedItems 剥离、原子写、版本备份由后者保证。
 * - 错误回喂：把 ValidationError 投影为确定性中文（message 由 code 查模板），
 *   绝不回显原始 JSON 片段/reasoning/密钥（§6.4 两投影原则）。
 *
 * 2 次重试由 LocalBrain 的工具循环天然提供：模型看到 TOOL_ERROR + 结构化错误列表会自行修正重试；
 * 本引擎不自己起循环，保持无状态。
 */
internal object ToolboxGateway {

    private val ID_RE = Regex("[a-z0-9][a-z0-9-]{0,31}")
    private const val MAX_ITEMS = 500
    private const val MAX_ITEM_TITLE = 40
    private const val MAX_ITEM_META = 60
    private const val MAX_TAGS = 8
    private const val MAX_TAG_LEN = 24

    /** create：校验产出态，成功返回预览摘要 JSON，失败返回带 errors 的失败 JSON（供回喂）。 */
    fun create(raw: JSONObject): GatewayResult {
        // 顶层兜底：任何畸形 JSON 都必须返回结构化错误，绝不崩成 TOOL_ERROR 让模型反复重试无门。
        val vr = try {
            ToolboxValidator.validate(raw)
        } catch (e: Exception) {
            return GatewayResult(
                ok = false,
                preview = "工具草稿结构无法解析，请检查 JSON 格式。",
                errors = listOf(ValidationError(
                    "V0_PARSE", "$", "JSON 结构无法解析：${e.message?.take(80)}", "畸形", "合法 module JSON",
                )),
            )
        }
        if (!vr.ok) {
            return GatewayResult(
                ok = false,
                preview = "工具草稿没通过校验，共 ${vr.errors.size} 处问题，请修正后重试。",
                errors = vr.errors,
            )
        }
        val m = parseModule(raw).value
        val preview = buildPreview(m)
        return GatewayResult(ok = true, preview = preview, errors = emptyList(), parsed = m)
    }

    /** install：校验通过后落盘。调用方（LocalBrain）已过确认门（toolbox_install ∈ MUTATING）。 */
    fun install(raw: JSONObject, root: File): GatewayResult {
        val created = create(raw)
        if (!created.ok || created.parsed == null) return created
        val repo = ToolboxRepository(root)
        val r = repo.install(created.parsed, emptyList())
        return created.copy(
            preview = "已装好「${created.parsed.name}」：${created.parsed.screens.size} 屏、${created.parsed.seedItems.size} 条初始内容。可在助手页台前或「全部」里打开。",
            writeResult = r.writeResult,
        )
    }

    /** 内容增量（M5）：给已装工具加条目，不改结构、不升版本、不重建 module。 */
    fun addItem(raw: JSONObject, toolId: String, root: File): GatewayResult {
        val repo = ToolboxRepository(root)
        val module = repo.readModule(toolId)
            ?: return GatewayResult(false, "找不到工具「$toolId」，先做一个再往里加内容。")
        val arr = raw.optJSONArray("items") ?: JSONArray().apply { put(raw) }
        if (arr.length() == 0) return GatewayResult(false, "没有要加的条目。")

        val existing = repo.readItems(toolId)
        val active = existing.count { it.deletedAt == null }
        if (active + arr.length() > MAX_ITEMS) {
            return GatewayResult(false, "「${module.name}」已有 $active 条，上限 $MAX_ITEMS 条，先删几条再加。")
        }

        val errors = mutableListOf<ValidationError>()
        val incoming = mutableListOf<ItemDecl>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val path = "items[$i]"
            val id = o.optString("id").trim()
            val title = o.optString("title").trim()
            val meta = o.optString("meta").trim()
            val tags = o.optJSONArray("tags")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()

            if (!id.matches(ID_RE)) errors += ValidationError("I1_ID_INVALID", "$path.id", "id 只允许小写字母/数字/横线，≤32 字符", id.take(40), "a-z0-9-")
            if (title.isBlank()) errors += ValidationError("I2_TITLE_EMPTY", "$path.title", "条目标题不能为空", "", "1..40 字")
            else if (title.length > MAX_ITEM_TITLE) errors += ValidationError("I2_TITLE_LONG", "$path.title", "条目标题 ≤$MAX_ITEM_TITLE 字", title.length.toString(), MAX_ITEM_TITLE.toString())
            if (meta.length > MAX_ITEM_META) errors += ValidationError("I3_META_LONG", "$path.meta", "条目副标题 ≤$MAX_ITEM_META 字", meta.length.toString(), MAX_ITEM_META.toString())
            if (tags.size > MAX_TAGS) errors += ValidationError("I4_TAGS_LIMIT", "$path.tags", "标签 ≤$MAX_TAGS 个", tags.size.toString(), MAX_TAGS.toString())
            tags.firstOrNull { it.length > MAX_TAG_LEN }?.let {
                errors += ValidationError("I4_TAG_LONG", "$path.tags", "单个标签 ≤$MAX_TAG_LEN 字", it.length.toString(), MAX_TAG_LEN.toString())
            }
            if (id.matches(ID_RE) && title.isNotBlank()) {
                incoming += ItemDecl(id = id, title = title, meta = meta, tags = tags, updatedBy = "agent")
            }
        }
        if (errors.isNotEmpty()) {
            return GatewayResult(false, "有 ${errors.size} 条不合规，按 errors 修正后重试。", errors)
        }

        val merged = repo.mergeItems(existing, incoming, actor = "agent")
        repo.writeItems(toolId, merged.items)
        repo.appendRun(toolId, JSONObject()
            .put("at", System.currentTimeMillis())
            .put("action", "item_add")
            .put("added", merged.result.added)
            .put("updated", merged.result.updated)
            .put("skipped", merged.result.skipped))
        val total = merged.items.count { it.deletedAt == null }
        return GatewayResult(
            ok = true,
            preview = "「${module.name}」加了 ${merged.result.added} 条、更新 ${merged.result.updated} 条" +
                (if (merged.result.skipped > 0) "、跳过 ${merged.result.skipped} 条（用户已锁定）" else "") +
                "；现在共 $total 条。",
            writeResult = merged.result,
        )
    }

    /** 预览摘要：人类可读，只列结构不列原始 JSON。 */
    private fun buildPreview(m: ModuleDef): String {
        val caps = m.caps.joinToString("、") { it.name.lowercase() }
        val blocks = m.screens.values.sumOf { it.blocks.size }
        val seed = m.seedItems.size
        return "工具「${m.name}」（${m.subtitle}）：${m.screens.size} 屏 / $blocks 个组件 / $seed 条初始内容；能力：$caps。"
    }

    /**
     * 错误回喂文案（给模型看的确定性中文，§6.4）：batch 一次性收集全部错误，
     * 每项 = code + path + message，按 path 排序保证可复现；不含原始 JSON、不含 reasoning。
     */
    fun feedbackForModel(result: GatewayResult): String {
        if (result.ok) return ""
        val sb = StringBuilder("工具草稿未通过校验，请修正后只输出完整 JSON（无解释、无 markdown、无思考过程）：\n")
        result.errors.sortedBy { it.path }.take(20).forEach { e ->
            sb.append("- ${e.code} @ ${e.path}: ${e.message}\n")
        }
        if (result.errors.size > 20) sb.append("（另有 ${result.errors.size - 20} 处，先修以上）\n")
        sb.append("不得新增白名单外的 cap/tool/block/action；不得改动未报错字段。")
        return sb.toString()
    }

    data class GatewayResult(
        val ok: Boolean,
        val preview: String,
        val errors: List<ValidationError> = emptyList(),
        val parsed: ModuleDef? = null,
        val writeResult: WriteResult? = null,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("ok", ok).put("preview", preview)
            .put("errorCount", errors.size)
            .put("errors", JSONArray(errors.map { it.toJson() }))
            .apply {
                // 失败时给模型明确的修正指令（结构化，确定性；不含 reasoning/原始 JSON）。
                if (!ok) {
                    put("action", "TOOL_ERROR: 草稿校验未通过，请按 errors 修正后重新调用 toolbox_create（不要口头说已做成）")
                    put("feedback", feedbackForModel(this@GatewayResult))
                }
            }
    }
}
