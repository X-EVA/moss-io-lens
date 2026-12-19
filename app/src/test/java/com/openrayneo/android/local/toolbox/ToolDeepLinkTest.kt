package com.openrayneo.android.local.toolbox

import org.junit.Assert.*
import org.junit.Test

/** M6 ④：桌面快捷方式所依赖的深链解析（纯字符串，JVM 可直接测）。 */
class ToolDeepLinkTest {

    @Test
    fun `标准深链解析出工具 id`() {
        assertEquals("agent-demo", ToolDeepLink.parse("moss://tool/agent-demo"))
        assertEquals("water-tracker", ToolDeepLink.parse("moss://tool/water-tracker/"))
    }

    @Test
    fun `大小写与查询串被容忍`() {
        assertEquals("agent-demo", ToolDeepLink.parse("MOSS://TOOL/Agent-Demo?from=shortcut"))
        assertEquals("agent-demo", ToolDeepLink.parse("  moss://tool/agent-demo#x  "))
    }

    @Test
    fun `别的 scheme 或 host 一律不认`() {
        assertNull(ToolDeepLink.parse("https://tool/agent-demo"))
        assertNull(ToolDeepLink.parse("moss://glasses/agent-demo"))
        assertNull(ToolDeepLink.parse(null))
        assertNull(ToolDeepLink.parse(""))
    }

    @Test
    fun `非法 id 直接丢弃`() {
        assertNull(ToolDeepLink.parse("moss://tool/中文"))
        assertNull(ToolDeepLink.parse("moss://tool/-bad"))
        assertNull(ToolDeepLink.parse("moss://tool/"))
    }

    @Test
    fun `build 与 parse 互逆`() {
        val link = ToolDeepLink.build("fitness-basic")
        assertEquals("moss://tool/fitness-basic", link)
        assertEquals("fitness-basic", ToolDeepLink.parse(link))
    }
}