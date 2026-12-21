package com.moss.lens.local

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 日程纯逻辑层：去重、排序、排版、提醒时机。
 *
 * 抽出来的理由：这几条判断最容易错，又完全不需要 Android。
 * 重复日程被系统展开成一串 instance，同一条会被查出来好几次；
 * 跨零点、全天事件、"已经开始的会还要不要提醒"，都得有明确规则。
 */

data class CalEvent(
    val id: String,                 // eventId#begin，改期后 begin 变了 → 视为新日程
    val title: String,
    val beginMs: Long,
    val endMs: Long,
    val allDay: Boolean = false,
    val location: String? = null,
)

data class Reminder(val event: CalEvent, val leadMinutes: Int, val text: String)

object CalLogic {

    /** 去重 + 排序：同一 id 出现多次保留最后一条（后查到的通常是最新修改版）。 */
    fun normalize(raw: List<CalEvent>): List<CalEvent> {
        val map = LinkedHashMap<String, CalEvent>()
        for (e in raw) {
            val key = e.id.ifBlank { "${e.title}#${e.beginMs}" }
            map[key] = e.copy(id = key)
        }
        return map.values.sortedWith(compareBy({ it.beginMs }, { it.title }))
    }

    /** 正在开的会（含刚结束 1 分钟，避免边界抖动）。 */
    fun ongoing(events: List<CalEvent>, nowMs: Long): CalEvent? =
        events.firstOrNull { !it.allDay && nowMs >= it.beginMs && nowMs < it.endMs + 60_000 }

    /** 下一场（未开始，或正在开还没结束）。 */
    fun next(events: List<CalEvent>, nowMs: Long): CalEvent? =
        events.firstOrNull { it.endMs + 60_000 > nowMs }

    /** 单条排版：`今天 10:00 组会 · 三号楼 502`。镜屏一行，必须短。 */
    fun line(e: CalEvent, nowMs: Long, tz: TimeZone = TimeZone.getDefault()): String {
        val day = dayWord(e.beginMs, nowMs, tz)
        val time = if (e.allDay) "全天" else hhmm(e.beginMs, tz)
        val tail = e.location?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""
        return "$day $time ${e.title}$tail"
    }

    /** 一天概览：`今天 2 场 · 下一场 10:00 组会`。 */
    fun overview(events: List<CalEvent>, nowMs: Long, tz: TimeZone = TimeZone.getDefault()): String {
        val todayEvents = events.filter { sameDay(it.beginMs, nowMs, tz) }
        if (todayEvents.isEmpty()) return "今天没有日程"
        val nxt = todayEvents.firstOrNull { it.endMs + 60_000 > nowMs }
        return if (nxt == null) "今天 ${todayEvents.size} 场，已全部结束"
        else "今天 ${todayEvents.size} 场 · 下一场 ${hhmm(nxt.beginMs, tz)} ${nxt.title}"
    }

    fun dayWord(ms: Long, nowMs: Long, tz: TimeZone): String = when (dayDiff(ms, nowMs, tz)) {
        0 -> "今天"
        1 -> "明天"
        2 -> "后天"
        -1 -> "昨天"
        else -> SimpleDateFormat("M月d日", Locale.CHINA).apply { timeZone = tz }.format(Date(ms))
    }

    fun hhmm(ms: Long, tz: TimeZone): String =
        SimpleDateFormat("HH:mm", Locale.CHINA).apply { timeZone = tz }.format(Date(ms))

    fun dayDiff(ms: Long, nowMs: Long, tz: TimeZone): Int {
        val a = cal(ms, tz); val b = cal(nowMs, tz)
        return ((a.timeInMillis - b.timeInMillis) / 86_400_000L).toInt()
    }

    fun sameDay(a: Long, b: Long, tz: TimeZone): Boolean = dayDiff(a, b, tz) == 0

    private fun cal(ms: Long, tz: TimeZone): Calendar = Calendar.getInstance(tz).apply {
        timeInMillis = ms
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }
}

/**
 * 提醒（当前只在本地链路用，未接通知服务）：提前 20 / 5 分钟各一次，全天不提醒。
 *
 * 不补提醒过去的事——轮询晚了（锁屏、进程被挂起）就跳过，
 * 补一句"会议已开始"只会让人以为还来得及。
 */
class ReminderEngine(
    private val leadsMinutes: List<Int> = listOf(20, 5),
    private val tz: TimeZone = TimeZone.getDefault(),
) {
    /**
     * "已经提醒过"的标记。ReminderDesk 每 60 秒扫一次未来 24 小时，这个集合在整个进程
     * 生命周期里只增不减：日历事件换一轮就全换新 id，旧 id 永远留在里面。
     */
    private val fired = object : LinkedHashSet<String>() {
        override fun add(element: String): Boolean {
            val added = super.add(element)
            if (size > 2048) { val first = iterator(); first.next(); first.remove() }
            return added
        }
    }

    fun poll(raw: List<CalEvent>, nowMs: Long): List<Reminder> {
        val out = mutableListOf<Reminder>()
        for (e in CalLogic.normalize(raw)) {
            if (e.allDay || e.beginMs <= nowMs) continue
            // 一轮里只报「最紧」的那一档：日程只剩 3 分钟时，20 分钟那档早该错过，
            // 再补一句"20 分钟后 出发"是假话。已经过去的档位一并标记，避免下一轮补报。
            val passed = leadsMinutes.filter { nowMs >= e.beginMs - it * 60_000L }.sorted()
            if (passed.isEmpty()) continue
            val fresh = passed.filter { !fired.contains("${e.id}@$it") }
            if (fresh.isEmpty()) continue
            fresh.forEach { fired += "${e.id}@$it" }
            val lead = fresh.min()
            out += Reminder(e, lead, "$lead 分钟后 ${e.title}")
        }
        return out.sortedBy { it.event.beginMs }
    }

    fun reset() = fired.clear()
    fun firedCount() = fired.size
}

// ------------------------------------------------------------------ ISO 时间工具

private val ISO_IN = listOf(
    "yyyy-MM-dd'T'HH:mm:ssXXX",
    "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
    "yyyy-MM-dd'T'HH:mm:ss",
    "yyyy-MM-dd",
)

/** 宽松解析：认不出就给当前时间，不抛——日程来源五花八门，崩了更难查。 */
fun parseIso(iso: String): Long {
    for (p in ISO_IN) {
        try {
            val f = SimpleDateFormat(p, Locale.US)
            if (!p.contains("XXX")) f.timeZone = TimeZone.getDefault()
            return f.parse(iso)?.time ?: continue
        } catch (e: Exception) {
            continue
        }
    }
    return System.currentTimeMillis()
}

fun toIso(ms: Long, tz: TimeZone = TimeZone.getDefault()): String =
    SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).apply { timeZone = tz }.format(Date(ms))