package com.openrayneo.android.local

import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * 本地待办存储：一个纯文本文件，不用 Room。
 *
 * 几十条待办不值得引入注解处理器 + schema 迁移。文件方案的关键是**原子替换**：
 * 先写 tmp、fsync、再 rename，用户数据永远是「要么旧的、要么新的」，不会半截。
 * 头部版本号不认识就改名留档重建，不硬解析半个文件。
 *
 * 格式（每行一条，制表符分隔）：
 *   v1
 *   id <TAB> 0|1 <TAB> dueIso|- <TAB> text
 */
class FileTodoStore(
    private val file: File,
    private val clock: () -> Long = System::currentTimeMillis,
) : TodoStore {

    private val seq = AtomicInteger(0)
    private val items = mutableListOf<Todo>()
    private var created = LinkedHashMap<String, Long>()

    @Synchronized
    fun load(): Int {
        items.clear(); created.clear()
        if (!file.exists()) return 0
        val lines = try { file.readLines() } catch (e: Exception) { return 0 }
        if (lines.firstOrNull() != "v1") {
            runCatching { file.renameTo(File(file.parentFile, file.name + ".bad-" + clock())) }
            return 0
        }
        var bad = 0
        for (l in lines.drop(1)) {
            if (l.isBlank()) continue
            val p = l.split('\t')
            if (p.size < 4) { bad++; continue }
            val text = unescape(p[3])
            if (text.isBlank()) { bad++; continue }
            items += Todo(p[0], text, p[2].takeIf { it != "-" }, p[1] == "1")
            created[p[0]] = seq.incrementAndGet().toLong()
        }
        return if (bad > 0) -bad else items.size
    }

    @Synchronized
    override fun add(text: String, dueIso: String?): Todo {
        val t = text.trim()
        require(t.isNotEmpty()) { "待办内容不能为空" }
        val id = "t" + (clock() % 100_000_000L).toString(36) + "-" + seq.incrementAndGet()
        val todo = Todo(id, t, dueIso)
        items += todo
        created[id] = clock()
        save()
        return todo
    }

    @Synchronized
    override fun list(limit: Int): List<Todo> = sorted().filter { !it.done }.take(limit.coerceAtLeast(1))

    @Synchronized
    override fun done(id: String): Boolean {
        val i = items.indexOfFirst { it.id == id }
        if (i < 0) return false
        if (items[i].done) return true
        items[i] = items[i].copy(done = true)
        save()
        return true
    }

    /** 有截止日期的在前（早的优先），没日期的按创建倒序。 */
    fun sorted(): List<Todo> = items.sortedWith(
        compareBy<Todo>({ it.done }, { it.dueIso == null }, { it.dueIso ?: "" }, { -(created[it.id] ?: 0L) })
    )

    fun all(): List<Todo> = items.toList()
    fun pendingCount(): Int = items.count { !it.done }

    @Synchronized
    fun save() {
        val sb = StringBuilder("v1\n")
        for (t in items.toList()) {
            sb.append(t.id).append('\t')
                .append(if (t.done) "1" else "0").append('\t')
                .append(t.dueIso ?: "-").append('\t')
                .append(escape(t.text)).append('\n')
        }
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(sb.toString().toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }

    private fun escape(s: String) = s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n")

    private fun unescape(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    't' -> sb.append('\t')
                    'n' -> sb.append('\n')
                    '\\' -> sb.append('\\')
                    else -> sb.append(s[i + 1])
                }
                i += 2
            } else { sb.append(ch); i++ }
        }
        return sb.toString()
    }
}