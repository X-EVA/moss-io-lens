// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import org.json.JSONArray
import org.json.JSONObject

internal object CompanionTools {
    private fun field(type: String, description: String) = JSONObject().put("type", type).put("description", description)
    private fun definition(name: String, description: String, required: List<String> = emptyList(), vararg properties: Pair<String, JSONObject>): JSONObject =
        JSONObject().put("type", "function").put("function", JSONObject().put("name", name).put("description", description)
            .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject().apply { properties.forEach { put(it.first, it.second) }; if (mutates(name)) put("request_id", field("string", "同一写入重试使用同一ID；外部Agent必填，手机Agent自动提供")) })
                .put("required", JSONArray(required)).put("additionalProperties", false)))
    fun definitions(): JSONArray = JSONArray().apply {
        put(definition("navigation_status", "读取高德通知跟随状态；不推断路线"))
        put(definition("stop_navigation_mirroring", "停止眼镜跟随；高德导航仍继续"))
        put(definition("mirror_start", "开启本地镜屏：从3081插件读歌词+导航画到眼镜，不经过DSH网关。lyrics/nav布尔可选默认true，intervalMs默认400"))
        put(definition("mirror_features", "切换镜屏两个功能开关：lyrics歌词占上方2行，nav导航占下方3行", emptyList(),
            "lyrics" to field("boolean", "歌词常驻：上方2行"), "nav" to field("boolean", "导航：下方3行")))
        put(definition("mirror_stop", "关闭本地镜屏"))
        put(definition("hud_start", "开启镜屏 HUD：同样读 3081 的歌词+导航，但画在提词器页（唯一可长驻任意文本的原厂页面）。lyrics/nav 可选默认 true"))
        put(definition("hud_stop", "关闭镜屏 HUD 并交还显示"))
        put(definition("dsh_status", "读取本机 DSH 网关状态：地址、健康检查、密钥位数、当前会话。排查“说了没反应”先调这个"))
        put(definition("dsh_key", "写入 DSH 网关 API Key 并落盘到应用沙盒（眼镜语音走网关必须配好）；调用后可用 dsh_status 复核", listOf("key"),
            "key" to field("string", "X-API-Key 原文")))
        put(definition("dsh_session", "绑定眼镜语音写入的 DSH 会话；留空表示下次自动选择", emptyList(),
            "sessionId" to field("string", "会话ID，例如 session-xxxx")))
        put(definition("dsh_ask", "绕过语音直接把一句话交给 DSH 会话并等回答；回答会推回镜屏或通知，用于验证链路", listOf("text"),
            "text" to field("string", "要问的内容")))
        put(definition("voice_simulate", "按眼镜语音同一条路径提交一句话（source=NATIVE，走 DSH 网关与 answer 回显），用于不戴眼镜时验证语音链路", listOf("text"),
            "text" to field("string", "模拟识别出的这句话")))
        put(definition("glassly_start", "开启 Glassly 常驻镜屏：0xF0 像素页 540x220，导航+歌词同屏，内容变化只重绘该页不退出。需要眼镜已刷入 CFW。lyrics/nav 可选默认 true"))
        put(definition("glassly_features", "切换 Glassly 镜屏的两个内容区", emptyList(),
            "lyrics" to field("boolean", "歌词/助手文字区"), "nav" to field("boolean", "导航区")))
        put(definition("glassly_line", "在 Glassly 镜屏正文区显示一行助手文字（空字符串清除），用于把 DSH 回答回显到眼镜", emptyList(),
            "text" to field("string", "要显示的文字")))
        put(definition("glassly_status", "读取 Glassly 镜屏运行状态与是否已打开页面"))
        put(definition("glassly_preview", "只在手机本地绘制 Glassly 页面用于检查排版，不向眼镜发帧"))
        put(definition("glassly_stop", "关闭 Glassly 镜屏并释放页面"))
        put(definition("show_notification", "向眼镜发送短通知；排队成功不保证可见", listOf("title", "body"),
            "title" to field("string", "标题"), "body" to field("string", "正文")))
        put(definition("display_clear", "清空实时提示的回答，保留正在进行的收音"))
        put(definition("device_read", "主动读取眼镜状态与设置"))
        put(definition("device_brightness", "修改亮度并回读；不要把发送成功说成设备已修改", listOf("value"), "value" to field("integer", "亮度1至17")))
        put(definition("device_display", "修改画面高度和距离并回读", listOf("height", "distance"),
            "height" to field("integer", "高度1至6"), "distance" to field("integer", "距离1至3")))
        put(definition("device_wakeword", "修改眼镜唤醒词并回读；1=小雷小雷，2=OK RayNeo/Hey RayNeo", listOf("mode"),
            "mode" to field("integer", "唤醒词：1小雷小雷，2 OK RayNeo")))
        put(definition("todo_read", "读取眼镜待完成列表与手机保留的已完成项"))
        put(definition("todo_add", "添加待办；用户须明确提出此需求", listOf("title"), "title" to field("string", "标题"), "important" to field("boolean", "重要标记")))
        // ---- 手机本地（迁移批次）：不依赖眼镜连接，眼镜不在也能用 ----
        put(definition("todo_local_add", "在手机本地添加待办（不写眼镜，离线可用）。用户说“记一下要做…”用这个", listOf("text"),
            "text" to field("string", "待办内容"), "due" to field("string", "可选截止时间，ISO 例如 2026-12-17T18:00:00+08:00")))
        put(definition("todo_local_list", "列出手机本地未完成待办，按截止时间与创建时间排序", emptyList(),
            "limit" to field("integer", "最多返回几条，默认20")))
        put(definition("todo_local_done", "把手机本地待办标记完成；id 用 todo_local_list 查到的值", listOf("id"),
            "id" to field("string", "待办 id")))
        put(definition("calendar_today", "读手机系统日历今天的日程，返回概览与前几条排版；需要日历读权限"))
        put(definition("calendar_search", "在手机系统日历里按标题关键词搜索未来若干天的日程", emptyList(),
            "query" to field("string", "标题关键词，留空表示全部"), "days" to field("integer", "往后查几天，默认7，最大60")))
        put(definition("calendar_add", "在手机系统日历新建日程。相对时间必须先按当前时间换算成 Unix 秒；缺开始时间先澄清", listOf("title", "start_time"),
            "title" to field("string", "标题"), "start_time" to field("integer", "开始时间 Unix 秒"),
            "end_time" to field("integer", "可选结束时间 Unix 秒，默认开始后30分钟"), "location" to field("string", "可选地点")))
        put(definition("reminder_scan", "扫一遍日历，把 20/5 分钟提醒投进镜屏通知条"))
        put(definition("ticker_rotate", "通知条轮播：歌词与最近通知按 6 秒一格轮流，返回当前该显示哪条", emptyList(),
            "lyric" to field("string", "歌词当前行，留空表示不在放歌"), "limit" to field("integer", "最多带几条通知，默认5"),
            "slotMs" to field("integer", "每格毫秒，默认6000")))
        put(definition("notify_recent", "读取手机最近捕获的通知（已限流去重），返回通知条可直接用的单行文本与丢弃原因", emptyList(),
            "limit" to field("integer", "最多几条，默认5")))
        put(definition("notify_clear", "清空通知收件箱"))
        put(definition("display_preview", "把一帧镜屏画面渲染成 540x220 PNG 存到应用目录，不推眼镜；用于不上机时验版式", emptyList(),
            "nav" to field("boolean", "导航是否在场"), "action" to field("string", "左转/右转/直行/掉头/到达"),
            "distance" to field("string", "距离文本如 120m"), "road" to field("string", "路名"),
            "lyric" to field("string", "歌词当前行"), "next" to field("string", "歌词下一行"),
            "voice" to field("boolean", "麦克风在听"), "ticker" to field("string", "通知条文本"), "name" to field("string", "文件名")))
        put(definition("display_frame", "按“这一刻谁在场”算镜屏仲裁结果（主区/通知条/被遮蔽），用于验证排版规则，不向眼镜发帧", emptyList(),
            "nav" to field("boolean", "导航是否在场"), "lyrics" to field("boolean", "歌词是否在播，默认true"),
            "voice" to field("boolean", "麦克风在听或助手在播报"), "notify" to field("integer", "通知条数量，0至5")))
        put(definition("todo_update", "按查询得到的ID修改待办；完成结果以回读为准", listOf("event_id"),
            "event_id" to field("integer", "实际待办ID"), "title" to field("string", "新标题"), "important" to field("boolean", "重要"), "completed" to field("boolean", "完成或撤销完成")))
        put(definition("todo_delete", "删除用户明确指定的待办；先读取核对ID", listOf("event_id"), "event_id" to field("integer", "实际待办ID")))
        put(definition("schedule_read", "读取眼镜日程"))
        val scheduleFields = arrayOf("event_id" to field("integer", "更新或删除时使用实际ID"), "title" to field("string", "标题"),
            "start_time" to field("integer", "明确开始时间的Unix秒，按当前时区理解"), "end_time" to field("integer", "明确结束时间的Unix秒"))
        put(definition("schedule_add", "添加日程。缺日期、开始或结束时间先澄清，不擅自猜时间", listOf("title", "start_time", "end_time"), *scheduleFields.filter { it.first != "event_id" }.toTypedArray()))
        put(definition("schedule_update", "修改已查询的日程", listOf("event_id"), *scheduleFields))
        put(definition("schedule_delete", "删除用户明确指定的日程", listOf("event_id"), "event_id" to field("integer", "实际日程ID")))
        put(definition("location_current", "读取手机当前位置、精度和获取时间。位置未指定时先查此工具，失败后再询问城市"))
        put(definition("weather_current", "直接获取手机当前位置的当前天气、未来小时及3天预报。用户问今天天气、会下雨吗且未指定城市时优先调用，无需参数，不修改眼镜天气设置"))
        put(definition("weather_search_cities", "用户明确指定城市时查询坐标和真实城市ID；未指定城市优先weather_current", listOf("query"), "query" to field("string", "城市名")))
        put(definition("weather_get", "获取选定城市天气，同时设置眼镜天气城市；city使用搜索结果原对象", listOf("city"), "city" to field("object", "搜索结果的id/name/latitude/longitude")))
        put(definition("weather_push", "把已获取的天气同时发送到首页温度和天气卡"))
        put(definition("dashboard_read", "读取眼镜首页模式和组件顺序"))
        put(definition("dashboard_update", "设置首页模式和顺序。保留未要求移除的组件；天气先配置城市", listOf("mode", "widgets"),
            "mode" to field("integer", "0标准、1简洁、2斜分"), "widgets" to field("array", "1天气2待办3日程4股票5邮件6世界时钟，1至5项").put("items", JSONObject().put("type", "integer"))))
        put(definition("record_query", "读取手机完整记录及关联分析/标签/笔记，可按时间范围或原文检索", emptyList(),
            "recordId" to field("string", "指定记录ID"), "from" to field("integer", "开始Unix毫秒"), "to" to field("integer", "结束Unix毫秒"), "text" to field("string", "检索文字")))
        put(definition("record_annotate", "将分析、标签、笔记关联原记录并持久保存，后续同步到电脑", listOf("recordId", "sourceRevision", "kind"),
            "recordId" to field("string", "已查询的记录ID"), "sourceRevision" to field("integer", "查询返回的record.revision"),
            "kind" to field("string", "analysis/note/tags"), "text" to field("string", "正文"),
            "tags" to field("array", "标签").put("items", field("string", "标签")), "id" to field("string", "稳定派生ID用于重试"),
            "revision" to field("integer", "派生项版本"), "agent" to field("string", "写入Agent名称")))
        put(definition("memory_search", "检索允许留存的原话与有来源记忆；不推断人物关系", listOf("query"), "query" to field("string", "关键词")))
        put(definition("teleprompter_start", "将用户要求显示的稿件传输到眼镜并开始自动滚动", listOf("title", "text"),
            "title" to field("string", "稿件名"), "text" to field("string", "全文"), "speed" to field("integer", "滚动速度1至10，默认2")))
        put(definition("teleprompter_control", "控制本应用启动的提词", listOf("action"), "action" to field("string", "pause、resume、stop")))
        put(definition("teleprompter_raw", "实验：向当前提词会话发送任意 0x14 消息并回读回复，用于探明固件动词（progress/modeSetting）", listOf("type", "body"),
            "type" to field("integer", "消息类型 1至10"), "body" to field("string", "JSON正文，did自动补齐"), "waitMs" to field("integer", "等待回复毫秒，默认1200")))
        put(definition("teleprompter_replace", "实验：不重启页面，用同一个 did 就地替换当前提词文稿内容（导航/歌词实时刷新用）", listOf("text"),
            "text" to field("string", "新全文"), "seek" to field("integer", "替换后跳到的字节偏移，可省略")))
        put(definition("teleprompter_seek", "实验：在当前提词文稿内跳转显示位置，不换稿、不退出页面", listOf("offset"),
            "offset" to field("integer", "高亮字节偏移"), "pageOffset" to field("integer", "页首字节偏移，省略则取offset")))
    }
    /**
     * 有副作用的工具：外部 Agent 调用时必须带稳定 request_id，用来在超时重试时去重。
     * 这个集合原先只列了待办/日程/设备/DSH，memory_save、todo_local_done、calendar_add、
     * show_notification、weather_push 这些同样会写东西或弹通知的工具不在里面，
     * 模型重试一次就会写两条。
     */
    fun mutates(name: String) = name in setOf(
        "todo_add", "todo_update", "todo_delete", "todo_local_done",
        "schedule_add", "schedule_update", "schedule_delete", "calendar_add",
        "device_wakeword", "device_brightness", "device_display",
        "dsh_key", "dsh_session",
        "memory_save", "memory_clear",
        "show_notification", "weather_push", "weather_pin",
        "glassly_line", "hud_start", "hud_stop", "mirror_start", "mirror_stop",
        "firmware_push", "firmware_cancel",
    )
}
