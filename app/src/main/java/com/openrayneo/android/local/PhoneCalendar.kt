package com.openrayneo.android.local

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import java.util.Calendar
import java.util.TimeZone

/**
 * 手机系统日历（不是眼镜日历）。
 *
 * 为什么必须查 `Instances`：重复日程在 Events 表里只有一条（带 RRULE），
 * 直接读 Events 会漏掉"每周三组会"的展开；Instances 是系统替我展开好的。
 * 代价是每次都要给时间窗口。
 *
 * 没权限返回空列表而不是抛异常：镜屏上"日历没授权"比一个空列表有用，
 * 上层会把空列表翻译成可读的话。
 */
class PhoneCalendar(
    private val context: Context,
    private val tz: TimeZone = TimeZone.getDefault(),
) {

    fun canRead(): Boolean = context.checkSelfPermission(Manifest.permission.READ_CALENDAR) ==
        PackageManager.PERMISSION_GRANTED

    fun canWrite(): Boolean = context.checkSelfPermission(Manifest.permission.WRITE_CALENDAR) ==
        PackageManager.PERMISSION_GRANTED

    /** [fromMs, fromMs+spanMs) 窗口内的日程，已去重排序。 */
    fun instances(fromMs: Long, spanMs: Long): List<CalEvent> {
        if (!canRead()) return emptyList()
        val toMs = fromMs + spanMs
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
            .appendPath(fromMs.toString()).appendPath(toMs.toString()).build()
        val proj = arrayOf(
            CalendarContract.Instances.EVENT_ID,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.EVENT_LOCATION,
        )
        val out = mutableListOf<CalEvent>()
        try {
            context.contentResolver.query(
                uri, proj,
                "${CalendarContract.Instances.STATUS} != ?",
                arrayOf(CalendarContract.Instances.STATUS_CANCELED.toString()),
                "${CalendarContract.Instances.BEGIN} ASC",
            )?.use { c ->
                while (c.moveToNext()) {
                    val begin = c.getLong(1)
                    val end = if (c.isNull(2)) begin + 1800_000L else c.getLong(2)
                    out += CalEvent(
                        id = "${c.getLong(0)}#$begin",
                        title = c.getString(3)?.ifBlank { "未命名日程" } ?: "未命名日程",
                        beginMs = begin,
                        endMs = end,
                        allDay = c.getInt(4) == 1,
                        location = c.getString(5),
                    )
                }
            }
        } catch (e: Exception) {
            return emptyList()      // 厂商改过 provider 的情况不少，宁可空
        }
        return CalLogic.normalize(out)
    }

    fun today(nowMs: Long): List<CalEvent> = instances(startOfDay(nowMs), 24 * 3600_000L).filter { !it.allDay }

    fun search(query: String, days: Int, nowMs: Long): List<CalEvent> {
        val all = instances(nowMs, days.toLong() * 24 * 3600_000L).filter { !it.allDay }
        return if (query.isBlank()) all else all.filter { it.title.contains(query, ignoreCase = true) }
    }

    fun create(title: String, startMs: Long, endMs: Long?, location: String?): Event {
        if (!canWrite()) throw SecurityException("没有日历写入权限，先在系统设置里授权")
        val end = endMs ?: (startMs + 1800_000L)
        val calId = firstWritableCalendar() ?: throw IllegalStateException("手机上没有可写日历账户")
        val values = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calId)
            put(CalendarContract.Events.TITLE, title)
            put(CalendarContract.Events.DTSTART, startMs)
            put(CalendarContract.Events.DTEND, end)
            put(CalendarContract.Events.EVENT_TIMEZONE, tz.id)
            location?.let { put(CalendarContract.Events.EVENT_LOCATION, it) }
        }
        val uri = context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)
            ?: throw IllegalStateException("写入日历失败")
        return Event(ContentUris.parseId(uri).toString(), title, toIso(startMs, tz), toIso(end, tz), location)
    }

    private fun firstWritableCalendar(): Long? = try {
        context.contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL),
            "${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ?",
            arrayOf(CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR.toString()),
            "${CalendarContract.Calendars.IS_PRIMARY} DESC",
        )?.use { c -> if (c.moveToFirst()) c.getLong(0) else null }
    } catch (e: Exception) {
        null
    }

    private fun startOfDay(ms: Long): Long = Calendar.getInstance(tz).apply {
        timeInMillis = ms
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis
}