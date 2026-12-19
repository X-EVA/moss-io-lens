package com.openrayneo.android.local.toolbox

import org.json.JSONArray
import org.json.JSONObject

/**
 * 内置工具模板（规划 v1.2 §10 M1）：番茄钟、喝水打卡。
 *
 * 用途：① 作为"模板先行"入口（规划 §2.1 B 路径）的本地模板，不走模型、成功率 100%；
 * ② 作为校验器的正向夹具，验证 V1–V5 能对合法模块放行。
 * 模板只产 module.json 的产出态（含 seedItems），安装时由 repository 经 module_item_write 通道落盘。
 */
object BuiltinTemplates {

    /** 番茄钟：一期不做 timer.pause、不做两阶段自动循环，用两个 timer.start 实现 25/5 分钟。 */
    fun pomodoro(): JSONObject = JSONObject()
        .put("schemaVersion", 1)
        .put("id", "pomodoro")
        .put("name", "番茄钟")
        .put("subtitle", "25 分钟专注 + 5 分钟休息")
        .put("accent", "warn")
        .put("icon", "")
        .put("version", 1)
        .put("caps", JSONArray(listOf("timer", "log")))
        .put("tools", JSONArray())
        .put("screens", JSONObject().put("home", JSONObject()
            .put("title", "专注计时")
            .put("blocks", JSONArray().apply {
                put(JSONObject().put("id", "b_focus").put("type", "text").put("label", "点开始进入 25 分钟专注，结束后手动开始 5 分钟休息"))
                put(JSONObject().put("id", "b_focus_btn").put("type", "button").put("label", "专注25分钟")
                    .put("action", "timer.start").put("timerId", "focus").put("seconds", 1500))
                put(JSONObject().put("id", "b_focus_view").put("type", "timer").put("timerId", "focus").put("notifyOnComplete", false))
                put(JSONObject().put("id", "b_rest_btn").put("type", "button").put("label", "休息5分钟")
                    .put("action", "timer.start").put("timerId", "rest").put("seconds", 300))
                put(JSONObject().put("id", "b_rest_view").put("type", "timer").put("timerId", "rest").put("notifyOnComplete", false))
            })
        ))

    /** 喝水打卡：stepper 加减杯数走 state 分区（不触发 locked），progress 显示 0..8。 */
    fun waterTracker(): JSONObject = JSONObject()
        .put("schemaVersion", 1)
        .put("id", "water-tracker")
        .put("name", "喝水打卡")
        .put("subtitle", "每天 8 杯，点一下加一杯")
        .put("accent", "mist")
        .put("icon", "")
        .put("version", 1)
        .put("caps", JSONArray(listOf("list", "checklist", "log")))
        .put("tools", JSONArray(listOf("reminder_set")))
        .put("screens", JSONObject().put("home", JSONObject()
            .put("title", "今天喝了几杯")
            .put("blocks", JSONArray().apply {
                put(JSONObject().put("id", "b_progress").put("type", "progress").put("target", "today.state.cups").put("max", 8))
                put(JSONObject().put("id", "b_add").put("type", "stepper").put("label", "加一杯")
                    .put("target", "today.state.cups").put("max", 8))
                put(JSONObject().put("id", "b_log").put("type", "button").put("label", "记一次")
                    .put("action", "log"))
                put(JSONObject().put("id", "b_note").put("type", "input").put("label", "备注")
                    .put("target", "today.state.note").put("maxLength", 40).put("kind", "text"))
            })
        ))
        // 种子条目：今天的记录，state 分区带 cups/note（运行态字段，Agent 禁写）
        .put("seedItems", JSONArray().put(JSONObject()
            .put("id", "today").put("title", "今天").put("meta", "8 杯目标")
            .put("tags", JSONArray(listOf("day=today")))
            .put("locked", false).put("updatedBy", "agent").put("updatedAt", "").put("rev", 1)
            .put("state", JSONObject().put("cups", 0).put("note", ""))))

    fun all(): List<JSONObject> = listOf(pomodoro(), waterTracker())
    fun allIds(): List<String> = listOf("pomodoro", "water-tracker")
}
