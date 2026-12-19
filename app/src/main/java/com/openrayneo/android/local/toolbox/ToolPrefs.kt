package com.openrayneo.android.local.toolbox

import android.content.Context

/**
 * 工具台前偏好（规划 v1.2 §8 / M2 第 1 项）。
 *
 * 存储选择偏离说明：规划写 DataStore，但本工程无 DataStore 依赖且离线构建，
 * 改用 SharedPreferences（键值语义等价）。字段契约不变，后续可无损迁到 DataStore。
 *
 * 置顶偏好是本机 UI 偏好，不属于工具定义 —— 不随 .mosstool 导出（§9）。
 */
internal class ToolPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("moss_tool_prefs", Context.MODE_PRIVATE)

    fun pref(toolId: String): ToolPref = synchronized(prefs) {
        ToolPref(
            pinnedInAssistant = prefs.getBoolean("$toolId.pinnedInAssistant", false),
            pinnedAt = prefs.getLong("$toolId.pinnedAt", 0L),
            shortcutPinned = prefs.getBoolean("$toolId.shortcutPinned", false),
            lastUsedAt = prefs.getLong("$toolId.lastUsedAt", 0L),
            useCount = prefs.getInt("$toolId.useCount", 0),
            disabled = prefs.getBoolean("$toolId.disabled", false),
            removed = prefs.getBoolean("$toolId.removed", false),
        )
    }

    fun setPinned(toolId: String, pinned: Boolean, now: Long = System.currentTimeMillis()) {
        prefs.edit().putBoolean("$toolId.pinnedInAssistant", pinned)
            .putLong("$toolId.pinnedAt", if (pinned) now else 0L).apply()
    }

    fun setDisabled(toolId: String, disabled: Boolean) {
        prefs.edit().putBoolean("$toolId.disabled", disabled).apply()
    }

    /** 本机移除标记：内置模板不可真删文件，只能标记隐藏（M2 演示）。 */
    fun setRemoved(toolId: String, removed: Boolean) {
        prefs.edit().putBoolean("$toolId.removed", removed).apply()
    }

    fun setShortcutPinned(toolId: String, pinned: Boolean) {
        prefs.edit().putBoolean("$toolId.shortcutPinned", pinned).apply()
    }

    fun markUsed(toolId: String, now: Long = System.currentTimeMillis()) {
        prefs.edit().putLong("$toolId.lastUsedAt", now)
            .putInt("$toolId.useCount", prefs.getInt("$toolId.useCount", 0) + 1).apply()
    }

    fun allToolIds(): Set<String> = synchronized(prefs) {
        prefs.all.keys.asSequence().map { it.substringBeforeLast('.') }.toSet()
    }

    /** 导出用：只导出工具定义相关，不含任何本机 UI 偏好（§9 硬约束）。 */
    fun exportableSnapshot(): Map<String, String> = emptyMap()
}

data class ToolPref(
    val pinnedInAssistant: Boolean = false,
    val pinnedAt: Long = 0L,
    val shortcutPinned: Boolean = false,
    val lastUsedAt: Long = 0L,
    val useCount: Int = 0,
    val disabled: Boolean = false,
    val removed: Boolean = false,
)

/**
 * 台前排序纯逻辑（前端方案 §2.1）：手动置顶优先（pinnedAt 倒序），
 * 剩余空位按 lastUsedAt 倒序补位，useCount 仅次级 tie-break。
 * 与存储解耦，可在 JVM 单测。
 */
object ToolStripOrder {
    fun topNDynamic(tools: List<String>, prefs: Map<String, ToolPref>, n: Int): List<String> {
        val enabled = tools.filterNot { prefs[it]?.disabled == true }
        val pinned = enabled.filter { prefs[it]?.pinnedInAssistant == true }
            .sortedByDescending { prefs[it]?.pinnedAt ?: 0L }
        val restSorted = enabled.filterNot { prefs[it]?.pinnedInAssistant == true }
            .sortedWith(compareByDescending<String> { prefs[it]?.lastUsedAt ?: 0L }
                .thenByDescending { prefs[it]?.useCount ?: 0 })
        return (pinned + restSorted).take(n)
    }
}
