package com.openrayneo.android.local.toolbox

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ToolboxRepositoryTest {

    private fun tempDir(): File = Files.createTempDirectory("toolbox-test").toFile().also { it.deleteOnExit() }

    private fun module(id: String = "fitness-basic", version: Int = 1, seed: List<ItemDecl> = emptyList()) = ModuleDef(
        schemaVersion = 1, id = id, name = "健身", subtitle = "记录", accent = "primary", icon = "fitness",
        version = version, caps = listOf(Cap.LIST, Cap.CHECKLIST), tools = emptyList(),
        screens = mapOf("home" to ScreenDecl("首页", emptyList())), seedItems = seed,
    )

    @Test
    fun `安装后落盘 module 不含 seedItems 且 items 含种子`() {
        val repo = ToolboxRepository(tempDir())
        val seed = listOf(ItemDecl(id = "squat", title = "深蹲", updatedBy = "agent"))
        val r = repo.install(module(seed = seed), emptyList())
        assertTrue(r.ok)
        val m = JSONObject(File(repo.root, "fitness-basic/module.json").readText())
        assertFalse("落盘 module 不得含 seedItems", m.has("seedItems"))
        val items = repo.readItems("fitness-basic")
        assertEquals(1, items.size)
        assertEquals("深蹲", items[0].title)
    }

    @Test
    fun `五类文件与manifest全部落盘且manifest覆盖五类`() {
        val repo = ToolboxRepository(tempDir())
        repo.install(module(), emptyList())
        val dir = File(repo.root, "fitness-basic")
        listOf("module.json", "items.json", "runs.json", "kv.json", "meta.json", "manifest.json")
            .forEach { assertTrue("缺 $it", File(dir, it).exists()) }
        val manifest = JSONObject(File(dir, "manifest.json").readText())
        assertEquals(5, manifest.length())
        assertTrue(manifest.getString("module.json").matches(Regex("[0-9a-f]{64}")))
    }

    @Test
    fun `locked条目Agent增量跳过并回报`() {
        val repo = ToolboxRepository(tempDir())
        val locked = ItemDecl(id = "squat", title = "深蹲", locked = true, updatedBy = "user")
        val r = repo.install(module(), listOf(locked))
        val items = repo.readItems("fitness-basic")
        assertEquals(1, items.size)

        val incoming = listOf(ItemDecl(id = "squat", title = "被Agent改", updatedBy = "agent"))
        val merged = repo.mergeItems(items, incoming, actor = "agent")
        assertEquals(1, merged.result.skipped)
        assertEquals("深蹲", merged.items[0].title)
    }

    @Test
    fun `墓碑阻止旧快照复活`() {
        val repo = ToolboxRepository(tempDir())
        val tomb = ItemDecl(id = "deleted-one", title = "", deletedAt = "1000", deletedBy = "user")
        val incoming = listOf(ItemDecl(id = "deleted-one", title = "复活", updatedBy = "agent"))
        val merged = repo.mergeItems(listOf(tomb), incoming, actor = "agent")
        assertEquals(1, merged.result.skipped)
        assertTrue("命中墓碑的 id 不得重建", merged.items.none { it.id == "deleted-one" && it.deletedAt == null })
    }

    @Test
    fun `墓碑最小化只留四字段其余剥离`() {
        val repo = ToolboxRepository(tempDir())
        repo.install(module(), listOf(ItemDecl(id = "x", title = "敏感内容", meta = "隐私", tags = listOf("t"))))
        assertTrue(repo.tombstone("fitness-basic", "x", "user"))
        val tomb = repo.readItems("fitness-basic").first { it.id == "x" }
        assertEquals("", tomb.title)
        assertEquals("", tomb.meta)
        assertTrue(tomb.tags.isEmpty())
        assertNotNull(tomb.deletedAt)
    }

    @Test
    fun `乐观锁baseRev不匹配判冲突`() {
        val repo = ToolboxRepository(tempDir())
        val old = ItemDecl(id = "x", title = "旧", rev = 3, updatedBy = "agent")
        val incoming = listOf(ItemDecl(id = "x", title = "新", baseRev = 2, updatedBy = "agent"))
        val merged = repo.mergeItems(listOf(old), incoming, actor = "agent")
        assertEquals(1, merged.result.conflict)
        assertEquals("旧", merged.items[0].title)
    }

    @Test
    fun `合并保留运行态state不被Agent覆盖`() {
        val repo = ToolboxRepository(tempDir())
        val old = ItemDecl(id = "x", title = "旧", rev = 1, state = mapOf("done" to 3))
        val incoming = listOf(ItemDecl(id = "x", title = "新", state = mapOf("done" to 0)))
        val merged = repo.mergeItems(listOf(old), incoming, actor = "agent")
        assertEquals(1, merged.result.updated)
        assertEquals(3, merged.items[0].state["done"])
    }

    @Test
    fun `物理数组硬上限600`() {
        val repo = ToolboxRepository(tempDir())
        val many = (1..700).map { ItemDecl(id = "i$it", title = "t", updatedBy = "agent") }
        val merged = repo.mergeItems(emptyList(), many, actor = "agent")
        assertTrue("物理数组不得超过600", merged.items.size <= 600)
    }

    @Test
    fun `版本升级保留上一代备份`() {
        val repo = ToolboxRepository(tempDir())
        repo.install(module(version = 1), listOf(ItemDecl(id = "x", title = "v1", updatedBy = "agent")))
        val r2 = repo.install(module(version = 2), emptyList())
        assertNotNull("应备份 v1", r2.backup)
        assertTrue(File(repo.root, "fitness-basic/backup/v1/module.json").exists())
    }

    @Test
    fun `安装旧工具被拒`() {
        val repo = ToolboxRepository(tempDir())
        assertThrows(IllegalArgumentException::class.java) { repo.install(module(id = "Bad ID"), emptyList()) }
    }
}
