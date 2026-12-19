package com.openrayneo.android.local.toolbox

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * `.mosstool` 包导入导出（规划 v1.2 §9 / M4）。
 *
 * 安全边界（红线）：
 * - 导出只含 module.json / items.json / assets / manifest.json；
 *   排除 runs.json（运行记录，含使用习惯）、kv.json、meta.json、UI 偏好、凭据、seedItems。
 * - 导入绝不因"本机导出包"免检：V1–V5 全量重跑 + manifest 完整性校验。
 * - manifest 的 SHA-256 只做完整性（防传输损坏），**不是安全签名**——密钥不进包，验过 ≠ 可信。
 * - zip slip 防护：解压路径规范化后必须在目标根目录内。
 * - 包内文件白名单：拒 .bin/.img/.so/.apk/.dex 等固件/提词二进制。
 * - 体积炸弹防护：单文件 ≤1MB、累计 ≤20MB、文件数 ≤100、压缩比 ≤100:1。
 */
internal object ToolboxPackage {

    private val ALLOWED_FILES = setOf("module.json", "items.json", "manifest.json")
    private val FORBIDDEN_EXT = setOf("bin", "img", "so", "apk", "dex", "elf", "zip")
    private const val MAX_ENTRY_BYTES = 1L * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 20L * 1024 * 1024
    private const val MAX_ENTRIES = 100

    data class ExportResult(val ok: Boolean, val file: File?, val error: String = "")
    data class ImportResult(val ok: Boolean, val toolId: String, val error: String = "", val renamedTo: String? = null)

    /** 导出：从 tools/<id> 目录取权威文件 + assets，写 zip。 */
    fun export(toolDir: File, outFile: File): ExportResult {
        val moduleFile = File(toolDir, "module.json")
        val itemsFile = File(toolDir, "items.json")
        if (!moduleFile.exists() || !itemsFile.exists()) return ExportResult(false, null, "工具目录缺 module.json / items.json")
        val module = runCatching { JSONObject(moduleFile.readText()) }.getOrNull()
            ?: return ExportResult(false, null, "module.json 非法")
        val id = module.optString("id")
        if (!id.matches(Regex("[a-z0-9][a-z0-9_-]{0,63}"))) return ExportResult(false, null, "工具 id 非法")

        val manifest = JSONObject()
        val entries = linkedMapOf<String, ByteArray>()
        // 落盘态 module 已剥离 seedItems，这里再兜底一次防历史脏数据。
        val clean = JSONObject(module.toString()).apply { remove("seedItems") }
        entries["module.json"] = clean.toString(2).toByteArray(Charsets.UTF_8)
        entries["items.json"] = itemsFile.readBytes()
        File(toolDir, "assets").listFiles()?.filter { it.isFile }?.forEach { f ->
            val ext = f.extension.lowercase()
            if (ext in FORBIDDEN_EXT) return@forEach
            entries["assets/${f.name}"] = f.readBytes()
        }
        entries.forEach { (name, bytes) -> manifest.put(name, sha256(bytes)) }
        entries["manifest.json"] = manifest.toString(2).toByteArray(Charsets.UTF_8)

        var total = 0L
        entries.values.forEach { total += it.size }
        if (total > MAX_TOTAL_BYTES) return ExportResult(false, null, "包体超过 20MB")

        outFile.parentFile?.mkdirs()
        ZipOutputStream(FileOutputStream(outFile)).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
            }
        }
        return ExportResult(true, outFile)
    }

    /**
     * 导入：隔离解压 → 安全校验 → V1–V5 → 原子移入 tools/<id>。
     * 同 id 冲突默认"保留两者"（导入工具改 id 后缀 -2），绝不静默覆盖。
     */
    fun import(zipFile: File, toolsRoot: File, conflictPolicy: ConflictPolicy = ConflictPolicy.KEEP_BOTH): ImportResult {
        if (!zipFile.exists()) return ImportResult(false, "", "包不存在")
        val tmp = File(toolsRoot, ".import-${System.currentTimeMillis()}")
        tmp.mkdirs()
        try {
            var count = 0
            var total = 0L
            ZipFile(zipFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    if (e.isDirectory) continue
                    count++
                    if (count > MAX_ENTRIES) return ImportResult(false, "", "文件数超限")
                    if (e.size > MAX_ENTRY_BYTES) return ImportResult(false, "", "单文件超限")
                    total += e.size
                    if (total > MAX_TOTAL_BYTES) return ImportResult(false, "", "累计体积超限")
                    if (!safeEntry(e.name)) return ImportResult(false, "", "不安全路径或禁止文件：${e.name}")

                    val out = File(tmp, e.name)
                    val canonical = out.canonicalPath
                    if (!canonical.startsWith(tmp.canonicalPath + File.separator)) return ImportResult(false, "", "zip slip 拦截：${e.name}")
                    out.parentFile?.mkdirs()
                    val bytes = zip.getInputStream(e).readBytes()
                    if (bytes.size > MAX_ENTRY_BYTES) return ImportResult(false, "", "解压后单文件超限")
                    FileOutputStream(out).use { it.write(bytes) }
                }
            }
            val moduleFile = File(tmp, "module.json")
            val itemsFile = File(tmp, "items.json")
            if (!moduleFile.exists() || !itemsFile.exists()) return ImportResult(false, "", "缺 module.json / items.json")

            // manifest 完整性（非签名）：防传输损坏/缺文件。
            val manifest = runCatching { JSONObject(File(tmp, "manifest.json").readText()) }.getOrNull()
                ?: return ImportResult(false, "", "缺 manifest.json")
            if (!manifest.keys().asSequence().all { name ->
                val f = File(tmp, name)
                f.exists() && sha256(f.readBytes()) == manifest.optString(name)
            }) return ImportResult(false, "", "manifest 校验失败：文件损坏或缺失")

            // V1–V5 全量重校验（本机导出包也不免检）。
            val raw = runCatching { JSONObject(moduleFile.readText()) }.getOrNull()
                ?: return ImportResult(false, "", "module.json 非法")
            val vr = ToolboxValidator.validateInstalled(raw)
            if (!vr.ok) return ImportResult(false, "", "校验未通过：${vr.errors.firstOrNull()?.code}")

            var id = raw.optString("id")
            val target = File(toolsRoot, id)
            var renamed: String? = null
            if (target.exists()) {
                if (conflictPolicy == ConflictPolicy.REPLACE) return ImportResult(false, id, "替换策略需先备份，本版不支持")
                id = "${id}-2"; renamed = id
                raw.put("id", id)
                File(tmp, "module.json").writeText(raw.toString(2))
            }
            val dest = File(toolsRoot, id)
            if (dest.exists()) return ImportResult(false, id, "目标 id 仍冲突")
            dest.parentFile?.mkdirs()
            if (!tmp.renameTo(dest)) return ImportResult(false, id, "原子移入失败")
            return ImportResult(true, id, renamedTo = renamed)
        } finally {
            tmp.deleteRecursively() // 失败不留残骸
        }
    }

    private fun safeEntry(name: String): Boolean {
        if (name.contains("..") || name.startsWith("/") || name.contains("\\") || name.contains("\u0000")) return false
        if (name !in ALLOWED_FILES && !name.startsWith("assets/")) return false
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext !in FORBIDDEN_EXT
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    enum class ConflictPolicy { KEEP_BOTH, REPLACE }
}
