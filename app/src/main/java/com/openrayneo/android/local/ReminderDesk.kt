package com.openrayneo.android.local

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * 提醒闭环：日历事件 → ReminderEngine 算 20/5 分钟提醒 → 投进 NotifyHub → 镜屏通知条。
 *
 * 为什么投通知收件箱而不是直接推屏：通知条本身有限流（6 条/分钟）和去重，
 * 提醒如果绕过它，就会出现"提醒和微信一起抢通知条、互相覆盖"的场面。
 * 走同一条队列，优先级由仲裁器统一决定。
 */
object ReminderDesk {

    private const val TAG = "VoiceDiag"
    private const val PERIOD_MS = 60_000L
    private const val LOOK_AHEAD_MS = 24 * 3600_000L

    private val engine = ReminderEngine()
    private var loop: Handler? = null
    private var running = false
    private var rounds = 0
    private var pushedTotal = 0

    /** 扫一遍并把命中的提醒投进通知收件箱。返回这一次的战果，供 MCP 与日志核对。 */
    @Synchronized
    fun scanAndPush(context: Context, nowMs: Long = System.currentTimeMillis()): JSONObject {
        rounds++
        val cal = LocalHub.calendar(context)
        val canRead = cal.canRead()
        val events = if (canRead) cal.instances(nowMs, LOOK_AHEAD_MS) else emptyList()
        val fired = engine.poll(events, nowMs)
        val pushed = JSONArray()
        fired.forEach { r ->
            val line = "${r.leadMinutes} 分钟后 ${r.event.title}"
            val why = NotifyHub.offer(
                Notice(
                    pkg = "reminder.local",
                    app = "日程",
                    title = r.event.title,
                    body = line,
                    at = nowMs,
                    key = "reminder:${r.event.id}@${r.leadMinutes}",
                )
            )
            pushedTotal++
            Log.i(TAG, "REMIND fire=${r.event.title} lead=${r.leadMinutes} -> ${why ?: "accepted"}")
            pushed.put(JSONObject().put("title", r.event.title).put("leadMinutes", r.leadMinutes)
                .put("line", line).put("accepted", why == null).put("reason", why ?: ""))
        }
        return JSONObject()
            .put("rounds", rounds)
            .put("canReadCalendar", canRead)
            .put("events", events.size)
            .put("fired", fired.size)
            .put("pushed", pushed)
            .put("pushedTotal", pushedTotal)
    }

    /**
     * 诊断用：不依赖手机日历（模拟器没有日历账户），直接用假事件喂引擎，
     * 验证 20/5 分钟两档、已开始的跳过、重复不重报这些规则。
     */
    @Synchronized
    fun scanDebug(nowMs: Long, events: List<CalEvent>): JSONObject {
        val fired = engine.poll(events, nowMs)
        val arr = JSONArray()
        fired.forEach { r ->
            val line = "${r.leadMinutes} 分钟后 ${r.event.title}"
            NotifyHub.offer(
                Notice("reminder.local", "日程", r.event.title, line, nowMs, "reminder:${r.event.id}@${r.leadMinutes}")
            )
            arr.put(JSONObject().put("title", r.event.title).put("leadMinutes", r.leadMinutes).put("line", line))
        }
        return JSONObject().put("fired", fired.size).put("pushed", arr).put("now", nowMs)
    }

    /** 每 60 秒跑一遍。进程在跑就够了，不依赖眼镜连接。 */
    @Synchronized
    fun start(context: Context) {
        if (running) return
        running = true
        val app = context.applicationContext
        val h = Handler(Looper.getMainLooper())
        loop = h
        val task = object : Runnable {
            override fun run() {
                runCatching { scanAndPush(app) }
                    .onFailure { Log.i(TAG, "REMIND scan failed: ${it.message}") }
                h.postDelayed(this, PERIOD_MS)
            }
        }
        h.postDelayed(task, 5_000L)
        Log.i(TAG, "REMIND loop started period=${PERIOD_MS}ms")
    }

    @Synchronized
    fun stop() {
        loop?.removeCallbacksAndMessages(null)
        loop = null
        running = false
        Log.i(TAG, "REMIND loop stopped")
    }

    @Synchronized
    fun status(): JSONObject = JSONObject()
        .put("running", running)
        .put("rounds", rounds)
        .put("pushedTotal", pushedTotal)
        .put("leadsMinutes", JSONArray(listOf(20, 5)))
}