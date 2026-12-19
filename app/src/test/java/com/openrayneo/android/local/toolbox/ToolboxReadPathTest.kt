package com.openrayneo.android.local.toolbox

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 读路径（M5）：装上的工具必须能被读回来渲染。
 * 这里只测纯 JVM 的 Repository 层；Compose 渲染由模拟器走查覆盖。
 */
class ToolboxReadPathTest {

    private fun tempDir(): File = Files.createTempDirectory("toolbox-read").toFile().also { it.deleteOnExit() }

    private fun module(id: String = "fitness-basic") = ModuleDef(
        schemaVersion = 1, id = id, name = "健身", subtitle = "按天练", accent = "primary", icon = "",
        version = 2, caps = listOf(Cap.LIST, Cap.TIMER), tools = emptyList(),
        screens = mapOf(
            "home" to ScreenDecl("今天练什么", listOf(BlockDecl(id = "b1", type = BlockType.TEXT, label = "说明"))),
            "detail" to ScreenDecl("动作", emptyList()),
        ),
    )

    @Test
    fun `安装后 readModule 能读回同名同屏`() {
        val repo = ToolboxRepository(tempDir())
        repo.install(module(), emptyList())
        val m = repo.readModule("fitness-basic")
        assertNotNull(m)
        assertEquals("健身", m!!.name)
        assertEquals(2, m.version)
        assertEquals(setOf("home", "detail"), m.screens.keys)
        assertEquals("说明", m.screens["home"]!!.blocks.single().label)
    }

    @Test
    fun `不存在的工具 readModule 返回 null 且 exists 为 false`() {
        val repo = ToolboxRepository(tempDir())
        assertNull(repo.readModule("nope"))
        assertFalse(repo.exists("nope"))
        // 非法 id 不能抛（UI 传错 id 不该崩）
        assertFalse(repo.exists("../etc"))
        assertNull(repo.readModule("../etc"))
    }

    @Test
    fun `kv 写入可读回且不污染 items`() {
        val repo = ToolboxRepository(tempDir())
        repo.install(module(), listOf(ItemDecl(id = "today", title = "今天")))
        repo.writeKv("fitness-basic", mapOf("today.state.cups" to "3", "today.check" to "1"))

        val kv = repo.readKv("fitness-basic")
        assertEquals("3", kv["today.state.cups"])
        assertEquals("1", kv["today.check"])

        // 运行态不得回写内容文件：条目仍在、字段未被改写
        val items = repo.readItems("fitness-basic")
        assertEquals(1, items.size)
        assertEquals("今天", items[0].title)
        assertTrue(items[0].state.isEmpty())
    }

    @Test
    fun `runs 环形保留最近 200 条`() {
        val repo = ToolboxRepository(tempDir())
        repo.install(module(), emptyList())
        repeat(205) { i -> repo.appendRun("fitness-basic", JSONObject().put("n", i)) }

        val runs = JSONObject(File(repo.root, "fitness-basic/runs.json").readText()).getJSONArray("runs")
        assertEquals(200, runs.length())
        assertEquals(204, runs.getJSONObject(199).getInt("n")) // 最后一条是最新
        assertEquals(5, runs.getJSONObject(0).getInt("n"))     // 最老的 5 条被挤掉
    }

    @Test
    fun `install 同 id 再装一次会生成上一版本备份`() {
        val repo = ToolboxRepository(tempDir())
        repo.install(module(), emptyList())
        repo.install(module().copy(version = 3), emptyList())
        assertTrue(File(repo.root, "fitness-basic/backup/v2/module.json").exists())
    }
}