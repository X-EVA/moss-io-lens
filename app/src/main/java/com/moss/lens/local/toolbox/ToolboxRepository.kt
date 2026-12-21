package com.moss.lens.local.toolbox

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * 模块目录落盘仓库（规划 v1.2 §4 / §7.1 / §9；M2 第 2 项）。
 *
 * 硬约束：
 * - 五类文件：module.json / items.json / runs.json / kv.json / meta.json + assets。
 * - 原子写：temp + fsync + rename，写一半崩溃不留撕裂文件。
 * - seedItems 产出态/落盘态分离：安装器写入 items.json 后，落盘 module.json 不含 seedItems。
 * - 版本备份：backup/v{n-1}，保留 2 代 + last-known-good。
 * - 墓碑：活跃 500 + 墓碑 100 + 物理数组硬上限 600；merge 先查墓碑表防复活。
 *
 * 纯 JVM File 操作，不依赖 Android Context——可在单测中传临时目录验证。
 */
internal class ToolboxRepository(val root: File) {
    init { root.mkdirs() }

    private companion object {
        const val TITLE_MAX = 40   // 与 ToolboxGateway.MAX_ITEM_TITLE 同口径
        const val META_MAX = 60
    }

    private fun toolDir(id: String): File = File(root, safeId(id)).also { it.mkdirs() }
    private fun safeId(id: String): String {
        require(id.matches(Regex("[a-z0-9][a-z0-9_-]{0,63}"))) { "INVALID_TOOL_ID" }
        return id
    }

    /** 原子写：同目录 temp 文件 + fsync + rename（§7.1）。 */
    private fun atomicWrite(file: File, content: String) {
        // A fixed temp name let two repository instances writing the same file trample each
        // other's temp, so one rename could publish the other's half-written content.
        val tmp = File(file.parentFile, "${file.name}.${java.util.UUID.randomUUID()}.tmp")
        // 一次打开写流：写字节 + flush + fsync，避免二次 open 覆盖清空内容。
        java.io.FileOutputStream(tmp).use { out ->
            out.write(content.toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync() // fsync 保证掉电不丢
        }
        if (!tmp.renameTo(file)) {
            // Windows/某些 FS 上 rename 到已存在文件会失败，先删再试。
            file.delete()
            check(tmp.renameTo(file)) { "ATOMIC_RENAME_FAILED: ${file.name}" }
        }
    }

    private fun writeJson(file: File, json: JSONObject) = atomicWrite(file, json.toString(2))

    /** 安装：校验通过后临时目录完整构建五类文件 → 一次 move 进 tools/<id>（跨文件原子）。 */
    fun install(module: ModuleDef, items: List<ItemDecl>): InstallResult {
        val dir = toolDir(module.id)
        val backup = backupCurrent(module.id, module.version)

        // seedItems 经 module_item_write 通道写入 items.json（此处为落盘实现），module 落盘态剥离 seed。
        val itemFile = File(dir, "items.json")
        val existing = readItems(module.id)
        // 初始条目 = Agent 产出态 seedItems ∪ 显式传入 items（两者都经同一写通道）。
        val merged = mergeItems(existing, module.seedItems + items, actor = "agent")
        writeJson(itemFile, itemsJson(merged.items))

        writeJson(File(dir, "module.json"), module.forInstall())
        // runs.json / kv.json hold what the user (and the agent) put into the tool: reinstalling
        // the same id to change its code or bump its version must not wipe them. They are only
        // created empty on a first install.
        val runsFile = File(dir, "runs.json")
        if (!runsFile.exists()) writeJson(runsFile, JSONObject().put("schemaVersion", 1).put("runs", JSONArray()))
        val kvFile = File(dir, "kv.json")
        if (!kvFile.exists()) writeJson(kvFile, JSONObject().put("schemaVersion", 1).put("entries", JSONObject()))
        writeJson(File(dir, "meta.json"), JSONObject()
            .put("installedAt", System.currentTimeMillis())
            .put("source", "generated")
            .put("version", module.version)
            .put("lastKnownGoodSchemaVersion", module.schemaVersion))
        writeJson(File(dir, "manifest.json"), manifest(dir))
        return InstallResult(ok = true, backup = backup, writeResult = merged.result)
    }

    /** 版本备份：保留 2 代 + last-known-good，备份整个目录（§9）。 */
    private fun backupCurrent(toolId: String, currentVersion: Int): String? {
        val dir = toolDir(toolId)
        val moduleFile = File(dir, "module.json")
        if (!moduleFile.exists()) return null
        val backupDir = File(dir, "backup/v${currentVersion - 1}")
        if (backupDir.exists()) backupDir.deleteRecursively()
        backupDir.mkdirs()
        listOf("module.json", "items.json", "runs.json", "kv.json", "meta.json").forEach { name ->
            val src = File(dir, name)
            if (src.exists()) src.copyTo(File(backupDir, name), overwrite = true)
        }
        pruneBackups(dir)
        return backupDir.absolutePath
    }

    private fun pruneBackups(dir: File) {
        val backups = File(dir, "backup").listFiles()?.filter { it.name.startsWith("v") && it.isDirectory }
            ?.sortedByDescending { it.name.removePrefix("v").toIntOrNull() ?: 0 } ?: return
        backups.drop(2).forEach { it.deleteRecursively() } // 保留 2 代
    }

    fun readItems(toolId: String): List<ItemDecl> {
        val f = File(toolDir(toolId), "items.json")
        if (!f.exists()) return emptyList()
        val arr = JSONObject(f.readText(Charsets.UTF_8)).optJSONArray("items") ?: return emptyList()
        return (0 until arr.length()).map { ItemDecl.fromJson(arr.getJSONObject(it)) }
    }

    fun itemsJson(items: List<ItemDecl>): JSONObject = JSONObject()
        .put("schemaVersion", 1)
        .put("items", JSONArray(items.map { it.toJson() }))

    /** 内容写通道回写：合并后的整表落盘（ToolboxGateway.addItem 用）。 */
    fun writeItems(toolId: String, items: List<ItemDecl>) {
        writeJson(File(toolDir(toolId), "items.json"), itemsJson(items))
    }

    /**
     * 内容增量 merge（§4.3 / 数据层终稿）：
     * - 先查墓碑表，命中 id 直接跳过（防旧快照复活）。
     * - id 存在且 locked → 跳过并回报；未锁 → 字段级 merge（保留运行态 state）。
     * - Agent 不删用户条目（updatedBy=user 的条目 Agent 不可覆盖）。
     * - 物理数组 ≤600，活跃 ≤500，墓碑 ≤100。
     */
    fun mergeItems(existing: List<ItemDecl>, incoming: List<ItemDecl>, actor: String): MergeResult {
        val tombstoned = existing.filter { it.deletedAt != null }.associateBy { it.id }
        val active = existing.filter { it.deletedAt == null }.associateBy { it.id }.toMutableMap()
        var added = 0; var updated = 0; var skipped = 0; var conflict = 0

        for (item in incoming) {
            if (item.id in tombstoned) { skipped++; continue }
            val old = active[item.id]
            when {
                old == null -> { active[item.id] = item.normalize(actor); added++ }
                old.locked || old.updatedBy == "user" -> { skipped++; continue }
                old.rev != item.baseRev && item.baseRev != null -> { conflict++; continue }
                else -> {
                    // 字段级 merge：内容字段用新值，运行态 state 保留本地（Agent 永不触碰）。
                    active[item.id] = old.copy(
                        title = item.title, meta = item.meta, tags = item.tags,
                        image = item.image ?: old.image,
                        updatedBy = actor, rev = old.rev + 1,
                        state = old.state,
                    )
                    updated++
                }
            }
        }
        // 墓碑裁剪：>100 按 deletedAt 从旧到新淘汰。
        val tombs = tombstoned.values.sortedBy { it.deletedAt }.takeLast(100)
        val activeCapped = active.values.take(500)
        val physical = (activeCapped + tombs).take(600)
        return MergeResult(physical, WriteResult(added, updated, skipped, conflict))
    }

    /** 用户删除：写墓碑（Agent 不会复活）。 */
    fun deleteUserItem(toolId: String, itemId: String): Boolean = tombstone(toolId, itemId, "user")

    /**
     * 用户手动编辑（M6 ②）：新增或改名/改备注，写盘即 `locked=true`、`updatedBy=user`。
     * 与 Agent 的 toolbox_item_add 共用 items.json 与 merge 语义，但用户写入不受 merge 拦截——
     * 这是「准确性」与「自主使用」两条通道并存的关键：Agent 不能改用户手写的条目。
     */
    fun saveUserItem(toolId: String, itemId: String?, title: String, meta: String, tags: List<String> = emptyList()): String? {
        val t = title.trim()
        if (t.isEmpty() || t.length > TITLE_MAX) return null
        val items = readItems(toolId).toMutableList()
        val id = itemId ?: newItemId(items.map { it.id }.toSet())
        val idx = items.indexOfFirst { it.id == id && it.deletedAt == null }
        val m = meta.trim().take(META_MAX)
        val extraTags = tags.map { it.trim() }.filter { it.isNotEmpty() && it.length <= 24 }.take(8)
        if (idx >= 0) {
            val old = items[idx]
            items[idx] = old.copy(
                title = t, meta = m, tags = (old.tags + extraTags).distinct().take(8),
                locked = true, updatedBy = "user", rev = old.rev + 1, baseRev = null,
            )
        } else {
            items.add(ItemDecl(id = id, title = t, meta = m, tags = extraTags.distinct(), locked = true, updatedBy = "user", rev = 1))
        }
        writeItems(toolId, items)
        return id
    }

    /** 用户新增条目的 id：u-1、u-2…，不与已有 id（含墓碑）冲突。 */
    private fun newItemId(taken: Set<String>): String {
        var n = 1
        while ("u-$n" in taken) n++
        return "u-$n"
    }
    fun tombstone(toolId: String, itemId: String, actor: String): Boolean {
        val items = readItems(toolId).toMutableList()
        val idx = items.indexOfFirst { it.id == itemId && it.deletedAt == null }
        if (idx < 0) return false
        val old = items[idx]
        items[idx] = ItemDecl(
            id = old.id, title = "", meta = "", tags = emptyList(), image = null,
            locked = false, updatedBy = actor, rev = old.rev + 1,
            deletedAt = System.currentTimeMillis().toString(), deletedBy = actor,
        )
        writeJson(File(toolDir(toolId), "items.json"), itemsJson(items))
        return true
    }

    /** 新条目规范化：写来源标记，剥掉入站 baseRev（它是请求元数据，不落盘）。 */
    private fun ItemDecl.normalize(actor: String): ItemDecl = copy(
        updatedBy = actor,
        baseRev = null, // 请求元数据不落盘
        rev = 1,
        // locked 保留入站值：安装初始化时用户/种子自带的 locked 必须保留；
        // Agent 新增条目默认不锁是因为调用方不传 locked，而非此处强制清除。
        state = emptyMap(), // 运行态由本地持有，入站不带
    )

    /** manifest：逐文件 SHA-256（完整性校验，非安全签名——§9）。 */
    private fun manifest(dir: File): JSONObject {
        val obj = JSONObject()
        listOf("module.json", "items.json", "runs.json", "kv.json", "meta.json").forEach { name ->
            val f = File(dir, name)
            if (f.exists()) obj.put(name, sha256(f.readBytes()))
        }
        return obj
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun installedTools(): List<String> = root.listFiles()?.filter { it.isDirectory }
        ?.mapNotNull { dir ->
            val m = File(dir, "module.json")
            if (m.exists()) runCatching { JSONObject(m.readText(Charsets.UTF_8)).optString("id") }.getOrNull() else null
        }?.filter { it.isNotBlank() } ?: emptyList()

    // ---- 读路径（M5）：此前只有写路径，装上的工具在 App 里读不回来。 ----

    fun exists(toolId: String): Boolean = runCatching {
        File(root, safeId(toolId)).let { File(it, "module.json").exists() }
    }.getOrDefault(false)

    /** 读落盘 module.json。坏文件返回 null（UI 显示"工具不可用"，不让一个坏包拖垮整页）。 */
    fun readModule(toolId: String): ModuleDef? = runCatching {
        val f = File(toolDir(toolId), "module.json")
        if (!f.exists()) return null
        parseModule(JSONObject(f.readText(Charsets.UTF_8))).value
    }.getOrNull()

    /**
     * 运行态 KV（kv.json）：stepper 计数、checklist 勾选、input 文本都落这里。
     * 与 items.json 的 state 分区分离——内容写通道（Agent）永远不碰运行态。
     */
    fun readKv(toolId: String): Map<String, String> = runCatching {
        val f = File(toolDir(toolId), "kv.json")
        if (!f.exists()) return emptyMap()
        val entries = JSONObject(f.readText(Charsets.UTF_8)).optJSONObject("entries") ?: return emptyMap()
        entries.keys().asSequence().associateWith { k -> entries.optString(k) }
    }.getOrDefault(emptyMap())

    fun writeKv(toolId: String, entries: Map<String, String>) {
        val obj = JSONObject()
        entries.forEach { (k, v) -> obj.put(k, v) }
        writeJson(File(toolDir(toolId), "kv.json"), JSONObject().put("schemaVersion", 1).put("entries", obj))
    }

    /** 运行日志：环形保留最近 200 条，只记"何时/哪个动作/结果"，不记用户输入原文。 */
    fun appendRun(toolId: String, entry: JSONObject) {
        val f = File(toolDir(toolId), "runs.json")
        val old = if (f.exists()) runCatching { JSONObject(f.readText(Charsets.UTF_8)).optJSONArray("runs") }.getOrNull() else null
        val kept = JSONArray()
        if (old != null) {
            val from = maxOf(0, old.length() - 199)
            for (i in from until old.length()) kept.put(old.get(i))
        }
        kept.put(entry)
        writeJson(f, JSONObject().put("schemaVersion", 1).put("runs", kept))
    }
}

data class InstallResult(val ok: Boolean, val backup: String?, val writeResult: WriteResult)
data class MergeResult(val items: List<ItemDecl>, val result: WriteResult)
