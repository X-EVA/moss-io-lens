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
