package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject

/**
 * 兼容 Qwen / Hermes 模板的"文本式工具调用"。
 *
 * 实测（2026-12-16，qwen/qwen4-35b-a3b + NIM 网关 + thinking 关）：模型有时不按 OpenAI 的
 * tools 协议回结构化 tool_calls，而是把整段调用写进正文（tool_call 开始标签 / function=工具名 /
 * 若干个 parameter=参数名 包裹参数值）。这种文本直接显示给用户就是一段 XML，而且工具根本不会执行
 * ——实测 "add a todo buy milk" 只回了 96 个字符的 XML，todo_add 从未被调用。
 *
 * 这里只做一件事：把这种文本切成「干净的正文 + 结构化 calls」，交给上层走正常的工具执行路径。
 */
object LegacyToolCalls {

    data class Parsed(val text: String, val calls: JSONArray)

    private const val OPEN = "<tool_call>"
    private const val CLOSE = "</" + "tool_call>"
    private const val FN_OPEN = "<function="
    private const val P_OPEN = "<parameter="
    private const val P_CLOSE = "</" + "parameter>"

    /** 正文里是否出现了文本式工具调用（用于决定要不要打断流式显示）。 */
    fun hasBlock(text: String): Boolean = text.contains(OPEN)

    /** 流式显示时把还没收完的工具调用块藏掉，避免气泡里闪一段 XML。 */
    fun forDisplay(text: String): String {
        val i = text.indexOf(OPEN)
        return if (i < 0) text else text.substring(0, i)
    }

    fun parse(raw: String): Parsed {
        val calls = JSONArray()
        val kept = StringBuilder()
        var cursor = 0
        while (true) {
            val start = raw.indexOf(OPEN, cursor)
            if (start < 0) { kept.append(raw, cursor, raw.length); break }
            kept.append(raw, cursor, start)
            val end = raw.indexOf(CLOSE, start)
            val body = if (end < 0) raw.substring(start + OPEN.length) else raw.substring(start + OPEN.length, end)
            cursor = if (end < 0) raw.length else end + CLOSE.length
            buildCall(body, calls)
            if (end < 0) break
        }
        return Parsed(kept.toString().trim(), calls)
    }

    private fun buildCall(body: String, out: JSONArray) {
        val nameStart = body.indexOf(FN_OPEN)
        if (nameStart < 0) return
        val nameStop = body.indexOf('>', nameStart)
        if (nameStop < 0) return
        val name = body.substring(nameStart + FN_OPEN.length, nameStop).trim().trim('"', '\'')
        if (name.isBlank()) return

        val args = JSONObject()
        var i = 0
        while (true) {
            val p = body.indexOf(P_OPEN, i)
            if (p < 0) break
            val pStop = body.indexOf('>', p)
            if (pStop < 0) break
            val key = body.substring(p + P_OPEN.length, pStop).trim().trim('"', '\'')
            val vStart = pStop + 1
            val vEnd = body.indexOf(P_CLOSE, vStart)
            val value = if (vEnd < 0) body.substring(vStart) else body.substring(vStart, vEnd)
            if (key.isNotBlank()) args.put(key, coerce(value.trim()))
            i = if (vEnd < 0) body.length else vEnd + P_CLOSE.length
        }
        out.put(JSONObject().put("id", "legacy_${out.length()}")
            .put("type", "function")
            .put("function", JSONObject().put("name", name).put("arguments", args.toString())))
    }

    /** 参数一律是文本；纯整数/小数顺手还原成数字，免得工具把它当字符串。 */
    private fun coerce(v: String): Any {
        v.toIntOrNull()?.let { return it }
        v.toDoubleOrNull()?.let { return it }
        return v
    }
}