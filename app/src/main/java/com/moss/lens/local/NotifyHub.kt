package com.moss.lens.local

import android.app.Notification
import android.content.pm.PackageManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/** 一条已经过策略筛选的通知，字段就是镜屏通知条要显示的东西。 */
data class Notice(
    val pkg: String,
    val app: String,
    val title: String,
    val body: String,
    val at: Long,
    val key: String,
)

/**
 * 通知收件箱 + 策略。
 *
 * 为什么必须限流：骑车时镜屏只有一条通知条，导航和歌词都在抢位置，
 * 每来一条微信就打断一次，等于把眼镜变成骚扰器。用户定的是 6 条/分钟封顶。
 *
 * 丢弃原因会记在 lastReason 里，`notify_recent` 能读出来——不然"通知没上屏"永远查不清是没收到还是被限流吃了。
 */
object NotifyHub {

    private const val MAX_KEEP = 30
    private const val PER_MINUTE = 6
    private const val DEDUPE_MS = 8_000L

    /**
     * 本应用自己的包名，用来把「自己发的通知」判成 self 丢掉。
     *
     * 不能写死：debug 包是 `<id>.debug`，release 包是 `<id>`，写死一个另一个就漏判，
     * 表现为常驻通知被当成外部通知再投一次到镜屏。由 NotifyListener 连上时填实际包名。
     */
    @Volatile
    var selfPackage: String = ""

    private val items = ArrayDeque<Notice>()
    private val seen = HashMap<String, Long>()
    private val acceptedAt = ArrayDeque<Long>()

    var accepted = 0
        private set
    var dropped = 0
        private set
    var lastReason = ""
        private set

    /** 返回 null 表示收下，否则返回丢弃原因。 */
    @Synchronized
    fun offer(n: Notice, ongoing: Boolean = false, flags: Int = 0): String? {
        val now = System.currentTimeMillis()
        val text = (n.title + n.body).trim()
        val why = when {
            n.pkg.isNotEmpty() && n.pkg == selfPackage -> "self"
            text.isBlank() -> "empty"
            ongoing -> "ongoing"
            flags and Notification.FLAG_GROUP_SUMMARY != 0 -> "summary"
            lastSeen(n.key)?.let { now - it < DEDUPE_MS } == true -> "duplicate"
            acceptedAt.count { now - it < 60_000L } >= PER_MINUTE -> "rate_limit"
            else -> null
        }
        if (why != null) {
            dropped++
            lastReason = why
            return why
        }
        seen[n.key] = now
        acceptedAt.addLast(now)
        while (acceptedAt.isNotEmpty() && now - acceptedAt.first() > 120_000L) acceptedAt.removeFirst()
        items.addFirst(n)
        while (items.size > MAX_KEEP) items.removeLast()
        accepted++
        lastReason = ""
        return null
    }

    private fun lastSeen(key: String): Long? = seen[key]

    @Synchronized
    fun recent(limit: Int): List<Notice> = items.take(limit.coerceIn(1, MAX_KEEP))

    /**
     * 通知条单行格式。标题已经在正文里出现时（提醒就是"20 分钟后 项目评审会"），
     * 不再重复拼一次标题，否则会显示成"日程 · 项目评审会：20 分钟后 项目评审会"。
     */
    fun oneLine(n: Notice): String =
        if (n.body.isBlank()) "${n.app} · ${n.title}"
        else if (n.title.isBlank() || n.body.contains(n.title)) "${n.app} · ${n.body}"
        else "${n.app} · ${n.title}：${n.body}"

    @Synchronized
    fun line(): String = items.firstOrNull()?.let { oneLine(it) } ?: ""

    @Synchronized
    fun clear() {
        items.clear()
        seen.clear()
        acceptedAt.clear()
        accepted = 0
        dropped = 0
        lastReason = "cleared"
    }

    @Synchronized
    fun stats(): JSONObject = JSONObject()
        .put("held", items.size)
        .put("accepted", accepted)
        .put("dropped", dropped)
        .put("limitPerMinute", PER_MINUTE)
        .put("lastReason", lastReason)

    @Synchronized
    fun asJson(limit: Int): JSONObject {
        val now = System.currentTimeMillis()
        return JSONObject()
            .put("count", items.size)
            .put("line", line())
            .put("stats", stats())
            .put("items", JSONArray().apply {
                recent(limit).forEach {
                    put(JSONObject().put("app", it.app).put("title", it.title)
                        .put("body", it.body).put("agoMs", now - it.at))
                }
            })
    }
}

/**
 * 通知监听服务。
 *
 * 需要用户在系统设置里授权"通知使用权"，模拟器上用：
 * `adb shell cmd notification allow_listener com.moss.lens.debug/com.moss.lens.local.NotifyListener`
 */
class NotifyListener : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val sbn = sbn ?: return
        val n = sbn.notification ?: return
        val ex = n.extras
        val title = ex?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
        val body = (ex?.getCharSequence(Notification.EXTRA_TEXT)
            ?: ex?.getCharSequence(Notification.EXTRA_BIG_TEXT))?.toString().orEmpty().trim()
        val app = runCatching {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(sbn.packageName, 0)).toString()
        }.getOrDefault(sbn.packageName)
        val why = NotifyHub.offer(
            Notice(sbn.packageName, app, title, body, System.currentTimeMillis(), sbn.key ?: ""),
            ongoing = (n.flags and Notification.FLAG_ONGOING_EVENT) != 0,
            flags = n.flags,
        )
        Log.i("VoiceDiag", "NOTIFY pkg=${sbn.packageName} title=${title.take(20)} -> ${why ?: "accepted"}")
    }

    override fun onListenerConnected() {
        NotifyHub.selfPackage = packageName
        Log.i("VoiceDiag", "NOTIFY listener connected pkg=$packageName")
    }

    override fun onListenerDisconnected() {
        Log.i("VoiceDiag", "NOTIFY listener disconnected")
    }
}