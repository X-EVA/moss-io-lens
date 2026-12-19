package com.openrayneo.android.local.toolbox

/**
 * 深链解析：`moss://tool/<id>` → 工具 id（M6 ④）。
 *
 * 桌面快捷方式就是这条深链的 Intent，所以解析必须容忍系统/第三方拼装时的小差异：
 * 大小写、末尾斜杠、查询串/锚点都吃掉；id 用与包目录同一套正则校验，非法就返回 null（宁可开首页，不去开一个不存在的目录）。
 * 故意不依赖 `android.net.Uri`：纯字符串实现，JVM 单测可直接跑。
 */
object ToolDeepLink {
    const val SCHEME = "moss"
    const val HOST = "tool"

    private val LINK_RE = Regex("^moss://tool/([A-Za-z0-9_-]+)(?:[/?#].*)?$", RegexOption.IGNORE_CASE)
    private val ID_RE = Regex("[a-z0-9][a-z0-9_-]{0,63}")

    fun parse(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val id = LINK_RE.find(raw.trim())?.groupValues?.getOrNull(1)?.lowercase() ?: return null
        return id.takeIf { ID_RE.matches(it) }
    }

    /** 拼一条给自己用的深链（快捷方式 Intent 用）。 */
    fun build(toolId: String): String = "$SCHEME://$HOST/$toolId"
}