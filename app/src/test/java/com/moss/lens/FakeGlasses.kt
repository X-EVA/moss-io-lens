// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * 假眼镜：0x09 MARS_FOTA 的协议对端，让 App 的刷写链路在没有真机时也能跑到底。
 *
 * 它只做真固件在传输页会做的事：按 preflight 顺序应答，进入传输页后**主动**索要版本、
 * 清单和分片，收齐后核对 MD5，最后回 type9 表示开始安装。App 发出的每一帧都必须能被它解析，
 * 每一份分片都必须能拼回清单里声明的那个文件。
 *
 * 注意方向：type5 / type6 / type7 是眼镜发起的请求，App 用同号帧应答；
 * 只有 type1 / 2 / 3 / 11 / 4 是 App 发起、眼镜应答。
 *
 * 分片按偏移写入预分配的缓冲区，不假设到达顺序，也不假设不重传——真固件支持断点续传，
 * 对端没理由比 App 更守规矩。
 *
 * 这只验证软件侧：帧编码、分片、进度、重连确认。眼镜能不能真的刷进去、刷完能不能起来，
 * 这里一个字都没验证。
 */
internal class FakeGlasses(
    private var osVersion: String = "Strix OS 1.0.7.22",
    private val battery: Int = 85,
    private val packageTypes: List<String> = listOf("files", "zip"),
    private val spaceOk: Boolean = true,
    private val idle: Boolean = true,
    private val chunk: Int = 64_000,
    /** 收到第几个分片后开始报错；-1 表示不注入故障。 */
    private val failAfterSlices: Int = -1,
    /** 真固件对同 MD5 的资源会 keep 不传，一个分片都不请求就直接进安装。 */
    private val keepEverything: Boolean = false,
    /**
     * 分片索要策略：
     * normal / duplicate（首片要两次）/ reverse（倒序）/ oversize（超上限）/ unknownFile / negativeStart。
     * 后三种只注入一次，用来确认 App 会拒绝。
     */
    private val slicePolicy: String = "normal",
    /** 每收一片就回一个假的 type8 进度。 */
    private val progressSpam: Boolean = false,
    /** 清单请求里不带 OtaVersion。 */
    private val manifestWithoutVersion: Boolean = false,
    /** 收到这个 type 时直接回 type10 报错；-1 表示不注入。 */
    private val errorAtType: Int = -1,
    /** type9 回两次。 */
    private val duplicateInstall: Boolean = false,
    /**
     * What the glasses report about the previous upgrade. Hard-coding "confirmed / idle" made
     * every `completed` test pass without saying anything about the glasses' side, so the two
     * refusal paths — "still validating" and "last upgrade never confirmed" — had no coverage.
     */
    private val validationConfirmed: Boolean = true,
    private val validationState: String = "idle",
) {
    private val decoder = ProtocolCodec.StreamDecoder()
    private var sequence = 0x4000
    private var target = ""
    private var slices = 0
    private var faultInjected = false
    private var duplicateArmed = true
    private val pending = ArrayDeque<Triple<String, Long, Int>>()
    private val buffers = mutableMapOf<String, ByteArray>()
    private val covered = mutableMapOf<String, BooleanArray>()
    private val coveredCount = mutableMapOf<String, Int>()
    private val digests = mutableMapOf<String, String>()

    /** App 发来的 type 序列，按到达顺序。 */
    val transcript = mutableListOf<Int>()

    /** 收齐并通过 MD5 校验的文件。 */
    val received = mutableMapOf<String, ByteArray>()

    /** 对端自己报的错。 */
    var error: String? = null
        private set

    /** 吃进 App 发来的字节，吐出要回给 App 的帧（应答 + 下一个请求）。 */
    fun feed(bytes: ByteArray): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        for (frame in decoder.append(bytes)) {
            if (frame.acknowledgement || frame.protocol != 0x09) continue
            val message = runCatching { ProtocolCodec.message(frame.payload) }.getOrNull() ?: continue
            transcript += message.type
            out += handle(message)
        }
        return out
    }

    /** 模拟刷完重新上电：版本变成目标版本。 */
    fun reboot() {
        if (target.isNotBlank()) osVersion = target
    }

    private fun handle(message: ProtocolCodec.Message): List<ByteArray> {
        if (errorAtType >= 0 && message.type == errorAtType) return reject("在 type=$errorAtType 报错")
        val json = message.json?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
        return when (message.type) {
            1 -> frame(1, JSONObject()
                .put("OsVersion", osVersion)
                .put("PackageTypes", JSONArray(packageTypes))
                .put("OtaValidationConfirmed", validationConfirmed)
                .put("OtaValidationState", validationState))
            2 -> frame(2, JSONObject().put("BatteryLevel", battery))
            3 -> frame(3, JSONObject().put("Result", spaceOk))
            11 -> frame(11, JSONObject().put("Result", idle))
            // type4 是提交点：应答之后传输页打开，眼镜开始索要版本。
            4 -> frame(4, JSONObject().put("Result", true)) + frame(5, null)
            5 -> {
                target = json?.optString("OtaVersion").orEmpty()
                val request = if (manifestWithoutVersion) JSONObject() else JSONObject().put("OtaVersion", target)
                frame(6, request)
            }
            6 -> onManifest(message.json, message.audio)
            7 -> onSlice(json, message.audio)
            10 -> { error = json?.optString("errcode"); emptyList() }
            else -> emptyList()
        }
    }

    /** 清单可能走 field 3（JSON 文本），也可能走 field 4（manifestAsData）。 */
    private fun onManifest(text: String?, data: ByteArray?): List<ByteArray> {
        val raw = text?.takeIf { it.isNotBlank() } ?: data?.toString(Charsets.UTF_8).orEmpty()
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return reject("清单为空")
        val array = if (trimmed.startsWith("[")) JSONArray(trimmed)
                    else JSONObject(trimmed).optJSONArray("Files") ?: return reject("清单没有 Files")
        if (array.length() == 0) return reject("清单为空")
        pending.clear(); buffers.clear(); covered.clear(); coveredCount.clear(); digests.clear()
        for (index in 0 until array.length()) {
            val item = array.getJSONObject(index)
            val name = item.optString("Name")
            val size = item.optLong("Size", -1)
            if (name.isEmpty() || size <= 0) return reject("清单项无效：$item")
            buffers[name] = ByteArray(size.toInt())
            covered[name] = BooleanArray(size.toInt())
            coveredCount[name] = 0
            digests[name] = item.optString("Md5")
            var start = 0L
            while (start < size) {
                val length = minOf(chunk.toLong(), size - start).toInt()
                pending.addLast(Triple(name, start, length))
                start += length
            }
        }
        return if (keepEverything) install() else next()
    }

    private fun onSlice(json: JSONObject?, data: ByteArray?): List<ByteArray> {
        if (failAfterSlices >= 0 && slices >= failAfterSlices) return reject("模拟固件侧报错")
        val name = json?.optString("Name").orEmpty()
        val start = json?.optString("Start")?.toLongOrNull() ?: -1
        val size = json?.optString("Size")?.toIntOrNull() ?: -1
        val buffer = buffers[name] ?: return reject("清单外的文件：$name")
        if (start < 0 || size <= 0 || start + size > buffer.size) return reject("分片越界：$name @$start+$size")
        if (data == null || data.size != size) return reject("分片长度不符：$name @$start")
        // 按偏移落盘，重复的字节只计一次。
        val marks = covered.getValue(name)
        var fresh = 0
        for (offset in 0 until size) {
            val index = (start + offset).toInt()
            if (!marks[index]) { marks[index] = true; fresh++ }
        }
        System.arraycopy(data, 0, buffer, start.toInt(), size)
        coveredCount[name] = coveredCount.getValue(name) + fresh
        slices++
        val out = mutableListOf<ByteArray>()
        if (progressSpam) out += frame(8, JSONObject().put("Progress", 100))
        if (coveredCount.getValue(name) == buffer.size) {
            val digest = MessageDigest.getInstance("MD5").digest(buffer)
                .joinToString("") { "%02x".format(it) }
            val want = digests[name].orEmpty()
            if (want.isNotEmpty() && !want.equals(digest, ignoreCase = true)) return reject("MD5 不符：$name")
            received[name] = buffer
        }
        out += next()
        return out
    }

    /** 索要下一个分片；全部收齐就回 type9 表示开始安装。 */
    private fun next(): List<ByteArray> {
        val slice = (if (slicePolicy == "reverse") pending.removeLastOrNull() else pending.removeFirstOrNull())
            ?: return install()
        if (slicePolicy == "duplicate" && duplicateArmed) {
            duplicateArmed = false
            pending.addFirst(slice)
        }
        if (!faultInjected) {
            val fault = when (slicePolicy) {
                "oversize" -> JSONObject().put("Name", slice.first).put("Start", slice.second).put("Size", slice.third + 1)
                "unknownFile" -> JSONObject().put("Name", "not-in-manifest.bin").put("Start", 0).put("Size", 16)
                "negativeStart" -> JSONObject().put("Name", slice.first).put("Start", -1).put("Size", slice.third)
                else -> null
            }
            if (fault != null) {
                faultInjected = true
                return frame(7, fault)
            }
        }
        return frame(7, JSONObject()
            .put("Name", slice.first).put("Start", slice.second).put("Size", slice.third))
    }

    private fun install(): List<ByteArray> {
        val out = frame(9, null).toMutableList()
        if (duplicateInstall) out += frame(9, null)
        return out
    }

    private fun reject(reason: String): List<ByteArray> {
        error = reason
        return frame(10, JSONObject().put("errcode", reason))
    }

    private fun frame(type: Int, json: JSONObject?): List<ByteArray> {
        sequence = (sequence + 1) and 0xFFFF
        return listOf(ProtocolCodec.display(0x09, sequence, type, json?.toString() ?: "{}"))
    }
}
