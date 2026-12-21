// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Minimal MCP (Model Context Protocol) server: JSON-RPC 2.0 over "Streamable HTTP" style
 * `POST /mcp`, single response, `Connection: close`.
 *
 * Why hand-rolled instead of `io.modelcontextprotocol:kotlin-sdk`: this app builds offline against a
 * cached Gradle repo and ships no Ktor server engine, so the SDK would pull a second HTTP stack in
 * for ~200 lines of JSON-RPC. What clients actually depend on is the wire shape, implemented here to
 * spec: `initialize`, `notifications/initialized`, `ping`, `tools/list`, `tools/call`.
 *
 * Deliberately NOT implemented (documented, not silent): server→client SSE stream (GET /mcp returns
 * 405), resources and prompts methods, sampling. A local single-agent client does not need them.
 *
 * Security: binds loopback only, every request needs `Authorization: Bearer <token>`, body capped at
 * 64 KiB, one request per connection, 10s cap on tool execution.
 */
internal class McpServer(
    private val port: Int,
    private val token: String,
    private val serverName: String = "moss",
    private val version: String = "0.1.0",
    private val tools: () -> JSONArray,
    private val call: (String, JSONObject, (Result<JSONObject>) -> Unit) -> Unit,
    private val log: (String) -> Unit,
) {
    companion object {
        const val PROTOCOL_VERSION = "2025-06-18"
        private const val MAX_BODY = 64 * 1024
        private const val TOOL_TIMEOUT_MS = 10_000L
    }

    private val running = AtomicBoolean(false)
    private var server: ServerSocket? = null
    private val seq = AtomicInteger(0)
    /**
     * Bounded on purpose. An unbounded queue behind a fixed pool meant a client that opened
     * connections and never sent a request line could pile up work indefinitely; the accept
     * loop now gets a rejection and closes the socket instead.
     */
    private val pool = java.util.concurrent.ThreadPoolExecutor(
        4, 4, 60, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue(16),
        { r -> Thread(r, "mcp-http-${seq.incrementAndGet()}").apply { isDaemon = true } },
        java.util.concurrent.ThreadPoolExecutor.AbortPolicy(),
    )
    /** Connections currently being served, so stop() can cut them instead of leaking them. */
    private val live = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Socket, Boolean>())

    fun start() {
        if (running.get()) return
        val s = ServerSocket()
        s.reuseAddress = true
        // Loopback only: the phone's LAN is not a trust boundary we want to open.
        s.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 8)
        server = s
        running.set(true)
        log("MCP listening http://127.0.0.1:$port/mcp (auth: Bearer)")
        pool.execute {
            while (running.get()) {
                val client = runCatching { s.accept() }.getOrNull() ?: continue
                try {
                    pool.execute { runCatching { serve(client) }.onFailure { log("MCP error ${it.javaClass.simpleName}") } }
                } catch (rejected: java.util.concurrent.RejectedExecutionException) {
                    runCatching { client.close() }
                    log("MCP 连接已满，丢弃新连接")
                }
            }
        }
    }

    fun stop() {
        running.set(false)
        runCatching { server?.close() }
        server = null
        // stopService() used to leave the sockets of in-flight requests open: the handler kept
        // running against a service that was already gone.
        live.toList().forEach { runCatching { it.close() } }
        live.clear()
    }

    // ---- http ---------------------------------------------------------------------------------

    private fun serve(client: Socket) = client.use { sock ->
        live.add(sock)
        try {
            // The request head is read before anything is authenticated, so a client that opens a
            // connection and stalls would hold a pool thread for the whole timeout.
            sock.soTimeout = 5_000
            val input = BufferedInputStream(sock.getInputStream())
            val head = readHead(input) ?: return
        val lines = head.split("\r\n")
        val requestLine = lines.firstOrNull().orEmpty().split(" ")
        val method = requestLine.getOrNull(0).orEmpty()
        val path = requestLine.getOrNull(1).orEmpty()
        val headers = lines.drop(1).mapNotNull { line ->
            val idx = line.indexOf(':')
            if (idx <= 0) null else line.substring(0, idx).trim().lowercase() to line.substring(idx + 1).trim()
        }.toMap()

        val out = sock.getOutputStream()
        if (!path.startsWith("/mcp")) return reply(out, 404, JSONObject().put("error", "not found"))
        if (method == "GET") return reply(out, 405, JSONObject().put("error", "server does not stream SSE; POST JSON-RPC to /mcp"))
        if (method != "POST") return reply(out, 405, JSONObject().put("error", "use POST"))
        val auth = headers["authorization"].orEmpty()
        if (token.isNotBlank() && auth != "Bearer $token") {
            log("MCP auth rejected")
            return reply(out, 401, JSONObject().put("error", "unauthorized"))
        }

        val body = readBody(input, headers["content-length"]?.toIntOrNull() ?: 0)
        val payload = runCatching { JSONObject(body) }.getOrNull()
            ?: return reply(out, 400, errorResponse(null, -32700, "parse error"))

        // Notifications carry no id and get no body, per JSON-RPC.
        val id = payload.opt("id")
        if (id == null || id == JSONObject.NULL) return reply(out, 202, null)

        val methodName = payload.optString("method")
        val params = payload.optJSONObject("params") ?: JSONObject()
        val result: JSONObject? = when (methodName) {
            "initialize" -> JSONObject()
                .put("protocolVersion", params.optString("protocolVersion").ifBlank { PROTOCOL_VERSION })
                .put("capabilities", JSONObject().put("tools", JSONObject().put("listChanged", false)))
                .put("serverInfo", JSONObject().put("name", serverName).put("version", version))
                .put("instructions", "本机眼镜/手机能力网关。工具失败会以 isError=true 返回，不要声称已画屏。")
            "ping" -> JSONObject()
            "tools/list" -> JSONObject().put("tools", tools())
            "tools/call" -> callTool(params)
            else -> return reply(out, 200, errorResponse(id, -32601, "method not found: $methodName"))
        }
        reply(out, 200, JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result))
        } finally { live.remove(sock) }
    }

    private fun callTool(params: JSONObject): JSONObject {
        val name = params.optString("name")
        val args = params.optJSONObject("arguments") ?: JSONObject()
        val latch = CountDownLatch(1)
        // A tool that outlives the timeout keeps running underneath and calls back later. Its
        // result is dropped here rather than written into a response that already went out.
        val abandoned = java.util.concurrent.atomic.AtomicBoolean(false)
        var text = ""
        var isError = false
        call(name, args) { r ->
            if (abandoned.get()) {
                log("MCP 工具 $name 超时后仍在执行，结果已丢弃（写操作靠 request_id 去重）")
                return@call
            }
            r.onSuccess { text = it.toString() }
                .onFailure { isError = true; text = it.message ?: it.javaClass.simpleName }
            latch.countDown()
        }
        if (!latch.await(TOOL_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            abandoned.set(true)
            isError = true
            text = "TOOL_TIMEOUT: $name 超过 ${TOOL_TIMEOUT_MS}ms 未返回"
        }
        return JSONObject()
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
            .put("isError", isError)
    }

    private fun readHead(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        var matched = 0
        while (matched < 4) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            sb.append(b.toChar())
            matched = when {
                matched == 0 && b == '\r'.code -> 1
                matched == 1 && b == '\n'.code -> 2
                matched == 2 && b == '\r'.code -> 3
                matched == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
            if (sb.length > 16 * 1024) return null
        }
        return sb.toString().removeSuffix("\r\n\r\n")
    }

    private fun readBody(input: BufferedInputStream, length: Int): String {
        if (length <= 0) return "{}"
        val buf = ByteArray(minOf(length, MAX_BODY))
        var read = 0
        while (read < buf.size) {
            val n = input.read(buf, read, buf.size - read)
            if (n < 0) break
            read += n
        }
        return String(buf, 0, read, Charsets.UTF_8)
    }

    private fun errorResponse(id: Any?, code: Int, message: String) =
        JSONObject().put("jsonrpc", "2.0").put("id", id ?: JSONObject.NULL)
            .put("error", JSONObject().put("code", code).put("message", message))

    private fun reply(out: OutputStream, status: Int, body: JSONObject?) {
        val bytes = (body?.toString() ?: "").toByteArray(Charsets.UTF_8)
        val reason = when (status) {
            200 -> "OK"; 202 -> "Accepted"; 400 -> "Bad Request"
            401 -> "Unauthorized"; 404 -> "Not Found"; 405 -> "Method Not Allowed"; else -> "Error"
        }
        val head = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Connection: close\r\n\r\n")
        }
        runCatching {
            out.write(head.toByteArray(Charsets.UTF_8))
            if (bytes.isNotEmpty()) out.write(bytes)
            out.flush()
        }
    }
}