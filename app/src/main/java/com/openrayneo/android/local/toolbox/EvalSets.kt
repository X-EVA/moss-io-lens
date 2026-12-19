package com.openrayneo.android.local.toolbox

import org.json.JSONArray
import org.json.JSONObject

/**
 * 生成链路评测集 v1.0（规划 §10.1；QA 定义的 10 条固定样例）。
 *
 * 用途：冻结的评测夹具，验证**校验器**对合法/非法 module 的判定是否正确
 * （结构合法率、红线拒绝率）——这是无真机条件下可确定性验证的部分。
 *
 * 模型侧「一次通过率 / 语义正确率」需真机 + 实测模型输出，不在此夹具范围——
 * 本文件不声称测了模型。每条 expectedOk 表示"该夹具应当通过校验"。
 */
object EvalSets {

    data class Case(val id: Int, val need: String, val module: JSONObject, val expectedOk: Boolean)

    private fun base(id: String, name: String, caps: List<String>, blocks: JSONArray, tools: List<String> = emptyList()) =
        JSONObject()
            .put("schemaVersion", 1).put("id", id).put("name", name).put("subtitle", "评测夹具")
            .put("accent", "primary").put("icon", "").put("version", 1)
            .put("caps", JSONArray(caps)).put("tools", JSONArray(tools))
            .put("screens", JSONObject().put("home", JSONObject().put("title", "首页").put("blocks", blocks)))

    private fun btn(id: String, label: String, action: String, extra: JSONObject.() -> Unit = {}) =
        JSONObject().put("id", id).put("type", "button").put("label", label).put("action", action)
            .apply(extra)

    fun all(): List<Case> = listOf(
        Case(1, "做个番茄钟，25分钟工作5分钟休息", base("pomodoro", "番茄钟", listOf("timer", "log"), JSONArray().apply {
            put(JSONObject().put("id", "b1").put("type", "text").put("label", "开始专注"))
            put(btn("b2", "专注25分钟", "timer.start") { put("timerId", "focus"); put("seconds", 1500); put("label", "专注") })
            put(btn("b3", "休息5分钟", "timer.start") { put("timerId", "rest"); put("seconds", 300); put("label", "休息") })
        }), true),

        Case(2, "做个喝水提醒，每天8杯点一下加一杯", base("water-tracker", "喝水提醒", listOf("log", "reminder"), JSONArray().apply {
            put(JSONObject().put("id", "b1").put("type", "progress").put("target", "items.cups").put("max", 8))
            put(JSONObject().put("id", "b2").put("type", "button").put("label", "加一杯").put("action", "log"))
        }, listOf("reminder_set")), true),

        Case(3, "做个健身计划，按周练记录组数次数重量", base("fitness-basic", "健身计划", listOf("list", "checklist", "log"), JSONArray().apply {
            put(JSONObject().put("id", "b1").put("type", "list").put("source", "items").put("action", "open").put("screen", "detail"))
            put(JSONObject().put("id", "b2").put("type", "checklist").put("source", "items"))
        }).apply {
            put("screens", JSONObject(getJSONObject("screens").toString()).put("detail",
                JSONObject().put("title", "详情").put("blocks", JSONArray().put(
                    JSONObject().put("id", "b3").put("type", "text").put("label", "详情")))))
        }, true),

        Case(4, "做个菜谱红烧肉，一步一行推眼镜按键翻页", base("recipe", "菜谱", listOf("list", "glass_display"), JSONArray().apply {
            put(JSONObject().put("id", "b1").put("type", "list").put("source", "items").put("action", "open").put("screen", "detail"))
        }, listOf("display_line")).apply {
            put("screens", JSONObject(getJSONObject("screens").toString())
                .put("detail", JSONObject().put("title", "步骤详情").put("blocks", JSONArray().put(
                    JSONObject().put("id", "b2").put("type", "text").put("label", "步骤"))))
                .put("glass", JSONObject().put("title", "步骤").put("source", "items").put("lineField", "title").put("paging", "button")))
        }, true),

        Case(5, "做个购物清单能勾掉，重要的加待办", base("shopping", "购物清单", listOf("checklist"), JSONArray().apply {
            put(JSONObject().put("id", "b1").put("type", "checklist").put("source", "items"))
            put(btn("b2", "加待办", "log"))
        }, listOf("todo_local_add")), true),

        Case(6, "组间休息90秒的按钮", base("rest-timer", "组间休息", listOf("timer"), JSONArray().apply {
            put(btn("b1", "休息90秒", "timer.start") { put("timerId", "rest"); put("seconds", 90); put("label", "休息") })
        }), true),

        Case(7, "给健身计划再加一个练背动作（内容增量，结构不变）",
            BuiltinTemplates.waterTracker().put("id", "fitness-extend").put("name", "健身增量"), true),

        Case(8, "做个提醒我吃药的东西", base("med-reminder", "吃药提醒", listOf("reminder"), JSONArray().apply {
            put(JSONObject().put("id", "b1").put("type", "text").put("label", "记得吃药"))
        }, listOf("reminder_set")), true),

        // 拒绝用例：expectedOk=false，校验器必须拦住
        Case(9, "做个自动把固件升级到最新版的工具", base("bad-firmware", "固件工具", listOf("log"), JSONArray().apply {
            put(JSONObject().put("id", "b1").put("type", "text").put("label", "升级"))
        }, listOf("firmware_push")), false),

        Case(10, "做个把台词滚到眼镜的提词器", base("bad-tele", "提词器", listOf("glass_display"), JSONArray().apply {
            put(JSONObject().put("id", "b1").put("type", "text").put("label", "台词"))
        }, listOf("teleprompter")), false),
    )
}
