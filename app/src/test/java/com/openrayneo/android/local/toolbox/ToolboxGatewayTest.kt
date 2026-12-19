package com.openrayneo.android.local.toolbox

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ToolboxGatewayTest {

    @Test
    fun `合法模板create通过且预览可读`() {
        val r = ToolboxGateway.create(BuiltinTemplates.pomodoro())
        assertTrue(r.ok)
        assertTrue(r.preview.contains("番茄钟"))
        assertTrue(r.preview.contains("屏"))
        assertTrue(r.errors.isEmpty())
        assertNotNull(r.parsed)
    }

    @Test
    fun `非法schemaVersion被拒且错误码明确`() {
        val raw = BuiltinTemplates.pomodoro().put("schemaVersion", 99)
        val r = ToolboxGateway.create(raw)
        assertFalse(r.ok)
        assertTrue(r.errors.any { it.code == "V1_SCHEMA_VERSION" })
    }

    @Test
    fun `固件工具越过V3被拒且不进落盘`() {
        val raw = BuiltinTemplates.pomodoro()
        raw.getJSONArray("tools").put("firmware_push")
        val r = ToolboxGateway.create(raw)
        assertFalse(r.ok)
        assertTrue("V3 应拦 firmware_*", r.errors.any { it.code.startsWith("V3") })
    }

    @Test
    fun `提词器工具被拒`() {
        val raw = BuiltinTemplates.pomodoro()
        raw.getJSONArray("tools").put("teleprompter")
        val r = ToolboxGateway.create(raw)
        assertFalse(r.ok)
        assertTrue("V3 应拦提词器", r.errors.any { it.code.startsWith("V3") })
    }

    @Test
    fun `未知action被V5正向枚举拒绝`() {
        val raw = BuiltinTemplates.pomodoro()
        val blocks = raw.getJSONObject("screens").getJSONObject("home").getJSONArray("blocks")
        blocks.getJSONObject(1).put("action", "firmware_push")
        val r = ToolboxGateway.create(raw)
        assertFalse(r.ok)
        assertTrue("V5 应拒未知 action", r.errors.any { it.code.startsWith("V5") })
    }

    @Test
    fun `多错误一次性收集且按path排序可复现`() {
        val raw = BuiltinTemplates.pomodoro()
            .put("schemaVersion", 99)
            .put("accent", "not-a-color")
        val r1 = ToolboxGateway.create(raw)
        val r2 = ToolboxGateway.create(raw)
        assertTrue(r1.errors.size >= 2)
        assertEquals(
            r1.errors.sortedBy { it.path }.map { it.code },
            r2.errors.sortedBy { it.path }.map { it.code },
        )
    }

    @Test
    fun `错误回喂文案不含原始JSON与reasoning`() {
        val raw = BuiltinTemplates.pomodoro().put("schemaVersion", 99)
        val r = ToolboxGateway.create(raw)
        val fb = ToolboxGateway.feedbackForModel(r)
        assertTrue(fb.contains("V1_SCHEMA_VERSION"))
        assertFalse("回喂不得含 raw JSON 括号块", fb.contains("\"screens\""))
        assertFalse("回喂不得含 reasoning 字样", fb.contains("reasoning"))
        assertTrue("回喂须有实质诊断", fb.length > 40 && fb.contains("请修正"))
    }

    @Test
    fun `失败结果带TOOL_ERROR指令供模型重试`() {
        val raw = BuiltinTemplates.pomodoro().put("schemaVersion", 99)
        val json = ToolboxGateway.create(raw).toJson()
        assertEquals("TOOL_ERROR: 草稿校验未通过，请按 errors 修正后重新调用 toolbox_create（不要口头说已做成）", json.optString("action"))
        assertTrue(json.optString("feedback").contains("V1_SCHEMA_VERSION"))
    }

    @Test
    fun `成功install落盘经Repository且seed剥离`() {
        val root = Files.createTempDirectory("gw-install").toFile()
        val raw = BuiltinTemplates.pomodoro()
        val r = ToolboxGateway.install(raw, root)
        assertTrue(r.ok)
        assertTrue(r.preview.contains("已装好"))
        val m = JSONObject(File(root, "pomodoro/module.json").readText())
        assertFalse("落盘 module 不得含 seedItems", m.has("seedItems"))
        assertTrue(File(root, "pomodoro/items.json").exists())
        assertNotNull(r.writeResult)
    }

    @Test
    fun `screens的home写成数组不崩溃且给结构化错误`() {
        // 回归：模型（qwen4）实测会把 home 写成 blocks 数组而非 {title,blocks} 对象，
        // 旧解析器 getJSONObject 抛异常 → 整轮崩成 TOOL_ERROR。现在必须返回 V5_STRUCTURE。
        val raw = BuiltinTemplates.pomodoro()
        val screens = raw.getJSONObject("screens")
        screens.put("home", org.json.JSONArray().put(org.json.JSONObject().put("type", "text")))
        val r = ToolboxGateway.create(raw)
        assertFalse(r.ok)
        assertTrue("应给结构化错误而非崩溃", r.errors.any { it.code == "V5_STRUCTURE" })
        assertFalse(r.preview.contains("无法解析"))
    }

    @Test
    fun `screens本身是数组也不崩溃`() {
        val raw = BuiltinTemplates.pomodoro().put("screens", org.json.JSONArray())
        val r = ToolboxGateway.create(raw) // 不得抛异常
        assertFalse(r.ok)
        assertTrue(r.errors.isNotEmpty())
    }

    @Test
    fun `非法草稿install不落盘`() {
        val root = Files.createTempDirectory("gw-bad-install").toFile()
        val raw = BuiltinTemplates.pomodoro().put("schemaVersion", 99)
        val r = ToolboxGateway.install(raw, root)
        assertFalse(r.ok)
        assertFalse("校验失败不得产生任何目录", File(root, "pomodoro").exists())
    }
}
