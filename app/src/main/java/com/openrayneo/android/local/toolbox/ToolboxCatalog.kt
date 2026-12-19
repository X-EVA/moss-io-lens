package com.openrayneo.android.local.toolbox

import android.content.Context
import java.io.File

/**
 * 工具读路径（M5）：把磁盘上的 tools/<id> 读成 UI 能直接用的摘要与完整定义。
 *
 * 此前只有写路径（ToolboxGateway.install → Repository），装上的工具在 App 里读不回来，
 * 于是「一句话做个工具」等于装进黑洞。这里补齐读侧，并负责内置模板的首次落盘。
 *
 * 内置模板落盘策略：目录不存在才装；用户标记 removed 的不再装（尊重"我删掉了"）。
 * 这样台前列表永远只有一个数据源（磁盘），不再有"硬编码 + 内置"双份真相。
 */
internal object ToolboxCatalog {

    /** 台前卡使用的轻量摘要（不解析 blocks，列表页不需要）。 */
    data class Summary(
        val id: String,
        val name: String,
        val subtitle: String,
        val glyph: String,
        val version: Int,
        val accent: String,
    )

    data class Loaded(
        val module: ModuleDef,
        val items: List<ItemDecl>,
        val dir: File,
    )

    fun toolsRoot(context: Context): File = File(context.filesDir, "tools")

    /** 幂等：只补缺，不覆盖已装（用户改过的模板不能被启动流程冲掉）。 */
    fun ensureBuiltins(context: Context, prefs: ToolPrefs) {
        val root = toolsRoot(context)
        BuiltinTemplates.all().forEach { json ->
            val id = json.optString("id")
            if (id.isBlank()) return@forEach
            if (prefs.pref(id).removed) return@forEach
            if (File(root, id).exists()) return@forEach
            runCatching { ToolboxGateway.install(json, root) }
        }
    }

    fun list(context: Context): List<Summary> {
        val repo = ToolboxRepository(toolsRoot(context))
        return repo.installedTools().mapNotNull { id ->
            val m = repo.readModule(id) ?: return@mapNotNull null
            Summary(
                id = m.id,
                name = m.name,
                subtitle = m.subtitle,
                glyph = glyphOf(m),
                version = m.version,
                accent = m.accent,
            )
        }.sortedBy { it.name }
    }

    fun load(context: Context, id: String): Loaded? {
        val repo = ToolboxRepository(toolsRoot(context))
        val module = repo.readModule(id) ?: return null
        return Loaded(
            module = module,
            items = repo.readItems(id).filter { it.deletedAt == null },
            dir = File(toolsRoot(context), id),
        )
    }

    /** 台前不显示图标资源（一期 icon 为空），用字形代替：先认内置 id，再按能力推断。 */
    fun glyphOf(module: ModuleDef): String = when {
        module.id == "pomodoro" -> "⏱"
        module.id == "water-tracker" -> "💧"
        module.caps.contains(Cap.TIMER) -> "⏱"
        module.caps.contains(Cap.CHECKLIST) -> "✅"
        module.caps.contains(Cap.LIST) -> "📋"
        module.caps.contains(Cap.REMINDER) -> "🔔"
        else -> "🧩"
    }
}