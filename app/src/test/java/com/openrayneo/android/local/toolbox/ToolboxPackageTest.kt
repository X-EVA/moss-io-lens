package com.openrayneo.android.local.toolbox

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ToolboxPackageTest {

    private fun tempDir(): File = Files.createTempDirectory("pkg-test").toFile()

    /** 造一个已安装工具目录（经 Repository，保证落盘态合法）。 */
    private fun installedTool(root: File): File {
        ToolboxRepository(root).install(parseModule(BuiltinTemplates.pomodoro()).value, emptyList())
        val dir = File(root, "pomodoro")
        // 塞入运行记录 + 凭据，验证导出排除
        File(dir, "runs.json").writeText("""{"runs":[{"action":"secret-user-data"}]}""")
        File(dir, "meta.json").writeText("""{"token":"sk-should-not-export"}""")
        return dir
    }

    private fun makeZip(vararg entries: Pair<String, String>): File {
        val f = File(tempDir(), "test.mosstool")
        ZipOutputStream(f.outputStream()).use { zip ->
            entries.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name)); zip.write(content.toByteArray()); zip.closeEntry()
            }
        }
        return f
    }

    @Test
    fun `导出只含白名单文件且排除运行记录与凭据`() {
        val root = tempDir()
        val toolDir = installedTool(root)
        val out = File(tempDir(), "export.mosstool")
        val r = ToolboxPackage.export(toolDir, out)
        assertTrue(r.ok)
        val zip = java.util.zip.ZipFile(out)
        val names = zip.entries().asSequence().map { it.name }.toSet()
        assertTrue(names.contains("module.json")); assertTrue(names.contains("items.json")); assertTrue(names.contains("manifest.json"))
        assertFalse("不得导出运行记录", names.any { it.contains("runs") })
        assertFalse("不得导出 meta/凭据", names.any { it.contains("meta") })
        assertFalse("不得导出 seedItems（落盘态已剥离）", zip.getInputStream(zip.getEntry("module.json")).readBytes().toString(Charsets.UTF_8).contains("seedItems"))
        zip.close()
    }

    @Test
    fun `合法包导入成功`() {
        val root = tempDir()
        val toolDir = installedTool(root)
        val zip = File(tempDir(), "ok.mosstool")
        assertTrue(ToolboxPackage.export(toolDir, zip).ok)
        val destRoot = tempDir()
        val r = ToolboxPackage.import(zip, destRoot)
        assertTrue(r.ok)
        assertTrue(File(destRoot, "pomodoro/module.json").exists())
    }

    @Test
    fun `zip slip路径穿越被拒`() {
        val zip = makeZip("module.json" to "{}", "../../evil.txt" to "bad")
        val r = ToolboxPackage.import(zip, tempDir())
        assertFalse(r.ok)
        assertTrue(r.error.contains("zip slip") || r.error.contains("不安全路径"))
    }

    @Test
    fun `固件二进制夹带被拒`() {
        val zip = makeZip("module.json" to "{}", "payload.bin" to "firmware")
        val r = ToolboxPackage.import(zip, tempDir())
        assertFalse(r.ok)
        assertTrue(r.error.contains("禁止文件") || r.error.contains("不安全"))
    }

    @Test
    fun `manifest篡改被拒`() {
        val root = tempDir()
        val toolDir = installedTool(root)
        val zip = File(tempDir(), "tamper.mosstool")
        assertTrue(ToolboxPackage.export(toolDir, zip).ok)
        // 改 items.json 但不改 manifest → 校验失败
        val tmp = File(tempDir(), "tmp.mosstool")
        ZipOutputStream(tmp.outputStream()).use { out ->
            java.util.zip.ZipFile(zip).use { z ->
                z.entries().asSequence().forEach { e ->
                    out.putNextEntry(ZipEntry(e.name))
                    val content = if (e.name == "items.json") "{\"tampered\":true}" else z.getInputStream(e).readBytes().toString(Charsets.UTF_8)
                    out.write(content.toByteArray()); out.closeEntry()
                }
            }
        }
        val r = ToolboxPackage.import(tmp, tempDir())
        assertFalse(r.ok)
        assertTrue(r.error.contains("manifest"))
    }

    @Test
    fun `非法module导入被V1-V5重校验拒绝`() {
        val zip = makeZip(
            "module.json" to """{"schemaVersion":99,"id":"bad"}""",
            "items.json" to """{"schemaVersion":1,"items":[]}""",
            "manifest.json" to "{}" // 空 manifest → 完整性校验先失败也行，只要拒绝
        )
        val r = ToolboxPackage.import(zip, tempDir())
        assertFalse(r.ok)
    }

    @Test
    fun `同id冲突默认保留两者改id后缀`() {
        val root = tempDir()
        val toolDir = installedTool(root)
        val zip = File(tempDir(), "keep.mosstool")
        assertTrue(ToolboxPackage.export(toolDir, zip).ok)
        // 先装一个到目标根
        ToolboxRepository(root).install(parseModule(BuiltinTemplates.pomodoro()).value, emptyList())
        val r = ToolboxPackage.import(zip, root)
        assertTrue(r.ok)
        assertEquals("pomodoro-2", r.renamedTo)
        assertTrue(File(root, "pomodoro-2/module.json").exists())
        // 原工具未被覆盖
        assertTrue(JSONObject(File(root, "pomodoro/module.json").readText()).optInt("version") == 1)
    }

    @Test
    fun `导入失败不留残骸`() {
        val zip = makeZip("module.json" to "{}", "bad.bin" to "x")
        val dest = tempDir()
        ToolboxPackage.import(zip, dest)
        assertFalse(dest.listFiles()?.any { it.name.startsWith(".import-") } == true)
    }
}
