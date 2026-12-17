package com.openrayneo.android.local

/**
 * 手机本地能力的公共模型（从云主机的 plugin 骨架迁移过来，包名换成 local）。
 *
 * 迁移目的很直接：待办和日程原来只能读写**眼镜**（走 RFCOMM），眼镜不在就什么都做不了。
 * 这里把「手机本地待办」「手机系统日历」补上，让助手在没有眼镜时也能干活。
 */

data class Todo(
    val id: String,
    val text: String,
    val dueIso: String? = null,
    val done: Boolean = false,
)

interface TodoStore {
    fun add(text: String, dueIso: String?): Todo
    fun list(limit: Int): List<Todo>
    fun done(id: String): Boolean
}

data class Event(
    val id: String,
    val title: String,
    val startIso: String,
    val endIso: String?,
    val location: String? = null,
)