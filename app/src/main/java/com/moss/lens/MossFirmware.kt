// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import com.moss.lens.glassly.GlasslyWire
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Capability bits advertised by our Moss firmware extension inside business 0xF0. */
internal object MossCaps {
    const val GLASSLY_PAGE = 1 shl 0
    const val HID = 1 shl 1
    const val AUTO_RECOVER = 1 shl 2
    const val CUSTOM_OTA = 1 shl 3
    const val EXTENSIONS = 1 shl 4

    fun labels(mask: Int): List<String> {
        val out = ArrayList<String>()
        if (mask and GLASSLY_PAGE != 0) out += "Glassly 镜屏"
        if (mask and HID != 0) out += "蓝牙 HID"
        if (mask and AUTO_RECOVER != 0) out += "自启恢复"
        if (mask and CUSTOM_OTA != 0) out += "自定义 OTA"
        if (mask and EXTENSIONS != 0) out += "扩展协议"
        return out
    }
}

internal data class MossFirmwareState(
    val checked: Boolean = false,
    val busy: Boolean = false,
    val found: Boolean = false,
    /** stock / stage1 / moss */
    val kind: String = "unknown",
    val protocolVersion: Int = 0,
    val edition: String = "",
    val firmwareVersion: String = "",
    val build: String = "",
    val capabilities: Int = 0,
    val notice: String = "连接眼镜后检测固件扩展",
    val checkedAt: Long = 0L,
) {
    val legacyStage1: Boolean get() = kind == "stage1"

    /** A Glassly CFW (r111 and later): answers QUERY, ignores the 0x7E probe. */
    val glassly: Boolean get() = kind == "glassly"

    fun toJson(): JSONObject {
        val caps = JSONArray()
        MossCaps.labels(capabilities).forEach { caps.put(it) }
        return JSONObject()
            .put("checked", checked)
            .put("busy", busy)
            .put("found", found)
            .put("kind", kind)
            .put("protocolVersion", protocolVersion)
            .put("edition", edition)
            .put("firmwareVersion", firmwareVersion)
            .put("build", build)
            .put("capabilities", capabilities)
            .put("capabilityLabels", caps)
            .put("notice", notice)
            .put("checkedAt", checkedAt)
    }
}

/**
 * Moss firmware extension client, carried inside business 0xF0 with a 0x7E-prefixed frame.
 *
 * Wire format:
 *   [0x7E]["MOSS"][protocol][type] followed by TLV items [tag u8][len u8][value].
 *   Query type 0x01 carries app version + versionCode; hello type 0x81 returns firmware
 *   edition/version/build and a capability bitmask.
 *
 * Stage-1 firmware answers any 0x7E payload with ASCII "OURS-OK"; that is detected as a
 * legacy stage-1 extension and never mistaken for the versioned hello.
 */
internal class MossFirmware(
    private val send: (ByteArray, (Result<Unit>) -> Unit) -> Unit,
    private val log: (String) -> Unit,
    private val changed: () -> Unit,
    /**
     * Asks the Glassly channel for its IDENT. The Glassly CFW (r111 and later) answers
     * QUERY but ignores the 0x7E probe below, so without this the firmware page would
     * report a patched device as stock. Must not throw; null means "no Glassly channel".
     */
    private val glasslyProbe: () -> GlasslyWire.Ident? = { null },
) {
    companion object {
        private val LEGACY_REPLY = "OURS-OK".toByteArray(Charsets.UTF_8)
        private val MAGIC = byteArrayOf(0x7E, 'M'.code.toByte(), 'O'.code.toByte(), 'S'.code.toByte(), 'S'.code.toByte())
        private const val PROTOCOL = 1
        private const val TYPE_QUERY = 0x01
        private const val TYPE_HELLO = 0x81

        private const val TAG_EDITION = 0x01
        private const val TAG_FW_VERSION = 0x02
        private const val TAG_BUILD = 0x03
        private const val TAG_CAPS = 0x05
        private const val TAG_APP_VERSION = 0x11
        private const val TAG_APP_CODE = 0x12

        private const val SEND_TIMEOUT_MS = 1_000L
        private const val QUERY_TIMEOUT_MS = 1_800L
    }

    @Volatile var state = MossFirmwareState(); private set

    private val lock = Object()
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "moss-fw").apply { isDaemon = true }
    }
    private var pending = false
    private var reply: MossFirmwareState? = null
    @Volatile private var generation = 0
    @Volatile private var closed = false

    /** Sends the versioned query on a worker thread; safe to call from the main thread. */
    fun refresh() {
        // The generation and the busy flag change together, under the same lock as
        // [disconnected]: otherwise a disconnect in between leaves busy=true with nobody to
        // clear it, and every later refresh() returns at the first line.
        val gen = synchronized(lock) {
            if (closed || state.busy) return
            generation++
            pending = true
            reply = null
            state = state.copy(busy = true, notice = "正在检测 Moss 扩展…")
            generation
        }
        changed()
        worker.execute {
            try {
                val sent = sendQuery()
                val found = if (sent) awaitReply() else null
                if (closed || generation != gen) return@execute
                val next = found ?: glasslyState() ?: stockState()
                // glasslyState() can take seconds. If the link was lost meanwhile, this answer
                // belongs to the previous connection and must not be published for the new one.
                synchronized(lock) {
                    if (closed || generation != gen) return@execute
                    pending = false
                    state = next.copy(busy = false)
                }
                log("STEP_MOSS_FW kind=${next.kind} proto=${next.protocolVersion} ver=${next.firmwareVersion} build=${next.build} caps=${next.capabilities}")
                changed()
            } catch (error: Exception) {
                synchronized(lock) {
                    if (closed || generation != gen) return@execute
                    pending = false
                    state = stockState().copy(
                        notice = "Moss 扩展检测失败：${error.message ?: error.javaClass.simpleName}"
                    )
                }
                changed()
            }
        }
    }

    /**
     * The glasses are fully connected: ask them. A probe still running from before — started by
     * hand while nothing was connected, or on the previous connection — is discarded first;
     * otherwise [refresh] would return at once ("busy") and that probe's answer would be
     * published as if it came from these glasses.
     */
    fun connected() {
        disconnected()
        refresh()
    }

    /** Replies from the glasses (business 0xF0 payloads); true when it belongs to Moss. */
    fun receive(payload: ByteArray): Boolean {
        val parsed = parse(payload) ?: return false
        synchronized(lock) {
            if (pending) {
                reply = parsed
                lock.notifyAll()
            }
        }
        return true
    }

    fun disconnected() {
        synchronized(lock) {
            generation++
            pending = false
            reply = null
            state = MossFirmwareState()
            lock.notifyAll()
        }
        changed()
    }

    fun close() {
        closed = true
        synchronized(lock) {
            generation++
            pending = false
            reply = null
            lock.notifyAll()
        }
        worker.shutdownNow()
    }

    // ---- wire ---------------------------------------------------------------

    private fun buildQuery(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(MAGIC)
        out.write(PROTOCOL)
        out.write(TYPE_QUERY)
        tlv(out, TAG_APP_VERSION, BuildConfig.VERSION_NAME.toByteArray(Charsets.UTF_8))
        tlv(out, TAG_APP_CODE, le32(BuildConfig.VERSION_CODE))
        return out.toByteArray()
    }

    private fun tlv(out: ByteArrayOutputStream, tag: Int, value: ByteArray) {
        out.write(tag)
        out.write(value.size.coerceAtMost(255))
        out.write(value, 0, value.size.coerceAtMost(255))
    }

    private fun le32(value: Int): ByteArray = byteArrayOf(
        (value and 0xff).toByte(),
        ((value ushr 8) and 0xff).toByte(),
        ((value ushr 16) and 0xff).toByte(),
        ((value ushr 24) and 0xff).toByte(),
    )

    private fun sendQuery(): Boolean {
        val latch = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        send(buildQuery()) { result ->
            ok.set(result.isSuccess)
            latch.countDown()
        }
        return latch.await(SEND_TIMEOUT_MS, TimeUnit.MILLISECONDS) && ok.get()
    }

    private fun awaitReply(): MossFirmwareState? {
        val deadline = System.currentTimeMillis() + QUERY_TIMEOUT_MS
        synchronized(lock) {
            while (reply == null) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) break
                lock.wait(left)
            }
            return reply
        }
    }

    private fun parse(payload: ByteArray): MossFirmwareState? {
        if (payload.contentEquals(LEGACY_REPLY)) {
            return MossFirmwareState(
                checked = true,
                found = true,
                kind = "stage1",
                edition = "Moss 扩展",
                firmwareVersion = "阶段 1",
                build = "OURS-OK",
                notice = "已检测到 Moss 阶段 1 探针（尚无版本化能力协商）",
            )
        }
        if (payload.size < 7 || !payload.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) return null
        val protocol = payload[5].toInt() and 0xff
        val type = payload[6].toInt() and 0xff
        if (type != TYPE_HELLO) return null

        var edition = ""
        var version = ""
        var build = ""
        var caps = 0
        var at = 7
        while (at + 2 <= payload.size) {
            val tag = payload[at].toInt() and 0xff
            val len = payload[at + 1].toInt() and 0xff
            if (at + 2 + len > payload.size) break
            val value = payload.copyOfRange(at + 2, at + 2 + len)
            when (tag) {
                TAG_EDITION -> edition = String(value, Charsets.UTF_8)
                TAG_FW_VERSION -> version = String(value, Charsets.UTF_8)
                TAG_BUILD -> build = String(value, Charsets.UTF_8)
                TAG_CAPS -> if (value.size >= 4) caps = le32(value)
            }
            at += 2 + len
        }
        return MossFirmwareState(
            checked = true,
            found = true,
            kind = "moss",
            protocolVersion = protocol,
            edition = edition.ifBlank { "Moss 扩展" },
            firmwareVersion = version.ifBlank { "未上报" },
            build = build,
            capabilities = caps,
            notice = "已检测到 Moss 扩展协议 v$protocol",
        )
    }

    private fun le32(bytes: ByteArray): Int =
        (bytes[0].toInt() and 0xff) or
            ((bytes[1].toInt() and 0xff) shl 8) or
            ((bytes[2].toInt() and 0xff) shl 16) or
            ((bytes[3].toInt() and 0xff) shl 24)

    /**
     * The Glassly CFW (r111 and later) answers QUERY with IDENT and ignores the 0x7E probe,
     * so it is recognised here instead of being reported as stock. Capabilities stay 0: the
     * IDENT flags are the Glassly feature set, not the Moss bitmask, and must not be read as one.
     */
    private fun glasslyState(): MossFirmwareState? {
        val ident = runCatching { glasslyProbe() }.getOrNull() ?: return null
        return MossFirmwareState(
            checked = true,
            found = true,
            kind = "glassly",
            protocolVersion = 0,
            edition = "Glassly CFW",
            firmwareVersion = ident.name.ifBlank { "Glassly" },
            build = "r${ident.revision} · ${ident.width}x${ident.height} · chunk ${ident.maxChunk}",
            capabilities = 0,
            notice = "已检测到 Glassly 像素通道（${ident.name.ifBlank { "未命名" }}）",
        )
    }

    private fun stockState() = MossFirmwareState(
        checked = true,
        found = false,
        kind = "stock",
        notice = "未检测到 Moss 扩展（按原厂固件运行）",
    )
}