package com.openrayneo.android.local.toolbox

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * M5 追加：sets 组别组件（校验 + 渲染契约）与 toolbox_item_add 内容增量通道。
 * 渲染本身由 ToolScreen，纯 JVM 不测；这里测「能不能装、能不能加、会不会踩锁」。
 */
class ToolboxSetsAndItemAddTest {

    private fun tempDir(): File = Files.createTempDirectory("toolbox-sets").toFile().also { it.deleteOnExit() }

    private fun moduleFor(id: String = "fitness-x") = ModuleDef(
        schemaVersion = 1, id = id, name = "训练", subtitle = "按天练", accent = "primary", icon = "",
        version = 1, caps = listOf(Cap.LIST, Cap.TIMER), tools = emptyList(),
        screens = mapOf("home" to ScreenDecl("今天", emptyList())),
    )

    private fun moduleJson(block: JSONObject): JSONObject = JSONObject()
        .put("schemaVersion", 1).put("id", "fitness-x").put("name", "训练").put("subtitle", "按天练")
        .put("accent", "primary").put("icon", "").put("version", 1)
        .put("caps", JSONArray().put("timer"))
        .put("tools", JSONArray())
        .put("screens", JSONObject().put("home", JSONObject().put("title", "今天").put("blocks", JSONArray().put(block))))

    private fun setsBlock(max: Any?, target: Any? = "selected.state.done", seconds: Any? = 90) = JSONObject()
        .put("id", "s1").put("type", "sets").put("label", "组别")
        .apply { if (max != null) put("max", max); if (target != null) put("target", target); if (seconds != null) put("seconds", seconds) }

    // ---- sets ----

    @Test
    fun `sets 组件合法时通过校验`() {
        val r = ToolboxValidator.validate(moduleJson(setsBlock(max = 4)))
        assertTrue(r.errors.joinToString { it.code }, r.ok)
    }

    @Test
    fun `sets 缺 target 被拒`() {
        val r = ToolboxValidator.validate(moduleJson(setsBlock(max = 4, target = null)))
        assertFalse(r.ok)
        assertTrue(r.errors.any { it.code == "V5_PARAM_MISSING" })
    }

    @Test
    fun `sets 组数超 12 或未给被拒`() {
        assertFalse(ToolboxValidator.validate(moduleJson(setsBlock(max = 13))).ok)
        assertFalse(ToolboxValidator.validate(moduleJson(setsBlock(max = null))).ok)
    }

    @Test
    fun `sets 每组计时超范围被拒`() {
        val r = ToolboxValidator.validate(moduleJson(setsBlock(max = 4, seconds = 99999)))
        assertFalse(r.ok)
        assertTrue(r.errors.any { it.code == "V5_TIMER_RANGE" })
    }

    // ---- toolbox_item_add ----

    @Test
    fun `加两条条目后 readItems 读回且不改 module`() {
        val dir = tempDir()
        val repo = ToolboxRepository(dir)
        repo.install(moduleFor(), emptyList())

        val r = ToolboxGateway.addItem(JSONObject().put("items", JSONArray()
            .put(JSONObject().put("id", "row").put("title", "坐姿划船").put("meta", "4 组 × 12 次"))
            .put(JSONObject().put("id", "pulldown").put("title", "高位下拉"))), "fitness-x", dir)

        assertTrue(r.preview, r.ok)
        assertEquals(2, repo.readItems("fitness-x").size)
        // module 结构不动、版本不升
        assertEquals(1, repo.readModule("fitness-x")!!.version)
    }

    @Test
    fun `同 id 再加是更新不是重复`() {
        val dir = tempDir()
        val repo = ToolboxRepository(dir)
        repo.install(moduleFor(), emptyList())
        ToolboxGateway.addItem(JSONObject().put("items", JSONArray()
            .put(JSONObject().put("id", "row").put("title", "坐姿划船"))), "fitness-x", dir)

        val r = ToolboxGateway.addItem(JSONObject().put("items", JSONArray()
            .put(JSONObject().put("id", "row").put("title", "坐姿划船 器械版"))), "fitness-x", dir)

        assertTrue(r.ok)
        val items = repo.readItems("fitness-x")
        assertEquals(1, items.size)
        assertEquals("坐姿划船 器械版", items[0].title)
    }

    @Test
    fun `用户锁定条目不会被 Agent 覆盖`() {
        val dir = tempDir()
        val repo = ToolboxRepository(dir)
        repo.install(moduleFor(), listOf(ItemDecl(id = "row", title = "我改过的", locked = true, updatedBy = "user")))

        val r = ToolboxGateway.addItem(JSONObject().put("items", JSONArray()
            .put(JSONObject().put("id", "row").put("title", "Agent 想覆盖"))), "fitness-x", dir)

        assertTrue(r.ok)
        assertEquals("我改过的", repo.readItems("fitness-x").single().title)
    }

    @Test
    fun `非法 id 与超长标题被拒且不落盘`() {
        val dir = tempDir()
        val repo = ToolboxRepository(dir)
        repo.install(moduleFor(), emptyList())

        val r = ToolboxGateway.addItem(JSONObject().put("items", JSONArray()
            .put(JSONObject().put("id", "Bad Id").put("title", "x"))
            .put(JSONObject().put("id", "ok").put("title", "长".repeat(41)))), "fitness-x", dir)

        assertFalse(r.ok)
        assertTrue(r.errors.any { it.code == "I1_ID_INVALID" })
        assertTrue(r.errors.any { it.code == "I2_TITLE_LONG" })
        assertTrue(repo.readItems("fitness-x").isEmpty())
    }

    @Test
    fun `给不存在的工具加内容返回失败而不是崩`() {
        val r = ToolboxGateway.addItem(JSONObject().put("items", JSONArray()
            .put(JSONObject().put("id", "a").put("title", "b"))), "nope", tempDir())
        assertFalse(r.ok)
        assertTrue(r.preview.contains("找不到"))
    }

    // ---- 用户手动编辑（M6 ②） ----

    @Test
    fun `手动加两条自动编号且写盘即锁`() {
        val dir = tempDir()
        val repo = ToolboxRepository(dir)
        repo.install(moduleFor(), emptyList())

        assertEquals("u-1", repo.saveUserItem("fitness-x", null, "硬拉", "4 组 × 8 次"))
        assertEquals("u-2", repo.saveUserItem("fitness-x", null, "腿举", ""))

        val items = repo.readItems("fitness-x")
        assertEquals(2, items.size)
        assertTrue(items.all { it.locked && it.updatedBy == "user" })
        assertEquals("4 组 × 8 次", items.first().meta)
    }

    @Test
    fun `手动改条目保留结构且版本自增`() {
        val dir = tempDir()
        val repo = ToolboxRepository(dir)
        repo.install(moduleFor(), emptyList<ItemDecl>())
        val id = repo.saveUserItem("fitness-x", null, "硬拉", "")!!

        repo.saveUserItem("fitness-x", id, "硬拉（宽握）", "4 × 8")

        val item = repo.readItems("fitness-x").single()
        assertEquals("硬拉（宽握）", item.title)
        assertEquals(2, item.rev)
        assertTrue(item.locked)
    }

    @Test
    fun `Agent 改不动用户手写的条目`() {
        val dir = tempDir()
        val repo = ToolboxRepository(dir)
        repo.install(moduleFor(), emptyList())
        val id = repo.saveUserItem("fitness-x", null, "硬拉", "")!!

        val r = ToolboxGateway.addItem(JSONObject().put("items", JSONArray()
            .put(JSONObject().put("id", id).put("title", "Agent 想改名"))), "fitness-x", dir)

        assertTrue(r.ok) // 不算失败，只跳过
        assertEquals("硬拉", repo.readItems("fitness-x").single().title)
    }

    @Test
    fun `手动删除写墓碑且 Agent 不能复活`() {
        val dir = tempDir()
        val repo = ToolboxRepository(dir)
        repo.install(moduleFor(), emptyList())
        val id = repo.saveUserItem("fitness-x", null, "硬拉", "")!!

        assertTrue(repo.deleteUserItem("fitness-x", id))
        assertNotNull(repo.readItems("fitness-x").single().deletedAt)

        ToolboxGateway.addItem(JSONObject().put("items", JSONArray()
            .put(JSONObject().put("id", id).put("title", "复活试试"))), "fitness-x", dir)
        val after = repo.readItems("fitness-x").single()
        assertNotNull(after.deletedAt)
        assertEquals("", after.title)
    }

    @Test
    fun `空标题不写盘`() {
        val dir = tempDir()
        val repo = ToolboxRepository(dir)
        repo.install(moduleFor(), emptyList())
        assertNull(repo.saveUserItem("fitness-x", null, "   ", "x"))
        assertEquals(0, repo.readItems("fitness-x").size)
    }

    // ---- filter → tags（M6 ③） ----

    @Test
    fun `filter 反解成标签，负向条件不参与`() {
        assertEquals(emptyList<String>(), tagsFromFilter(null))
        assertEquals(listOf("day=tue"), tagsFromFilter("day=tue"))
        assertEquals(listOf("day=tue", "week=1"), tagsFromFilter(" day = tue , week=1 "))
        assertEquals(listOf("legs"), tagsFromFilter("legs"))
        assertEquals(listOf("week=1"), tagsFromFilter("day!=mon,week=1"))
    }

    @Test
    fun `从筛选列表新增的条目会带上对应标签`() {
        val dir = tempDir()
        val repo = ToolboxRepository(dir)
        repo.install(moduleFor(), emptyList())

        val tags = tagsFromFilter("day=tue")
        repo.saveUserItem("fitness-x", null, "硬拉", "", tags)

        assertEquals(listOf("day=tue"), repo.readItems("fitness-x").single().tags)
    }

    @Test
    fun `改名不会丢掉原有标签`() {
        val dir = tempDir()
        val repo = ToolboxRepository(dir)
        repo.install(moduleFor(), listOf(ItemDecl(id = "row", title = "划船", tags = listOf("day=tue"))))

        repo.saveUserItem("fitness-x", "row", "坐姿划船", "", tagsFromFilter("week=1"))

        val tags = repo.readItems("fitness-x").single().tags
        assertTrue(tags.containsAll(listOf("day=tue", "week=1")))
    }
}