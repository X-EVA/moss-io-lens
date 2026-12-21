// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile

/**
 * 固件升级（0x09 MARS_FOTA）客户端。
 *
 * 协议与顺序照开源实现 `GlassesKit/OTA`（OTAWire / OTAInstaller / OTAPackage / FakeOTAReceiver）
 * 和 OpenRayneo 的 `OTAUpdateController.swift` 对齐，两者都对着 1.0.7.15 的
 * `OtaTransferRnLinkMsgProcessor` 日志核过。
 *
 * 关键点（每一条都踩过坑）：
 * - **preflight 顺序是 1 → 2 → 3 → 11**，全过之后才发 4（type4 是提交点，之前一切都是只读）。
 *   跳过 preflight 直接发 3 会被固件当成异常会话。
 * - **type5 的 `OtaVersion` 必须带 `Strix OS ` 前缀**（`Strix OS 1.0.7.22`），这是固件自己在
 *   `OsVersion` 里用的格式。裸版本号会让它认不出目标包。
 * - **type6 的清单放 field 3（JSON 文本），分片放 field 4**。
 * - **每个 0x09 帧的 field 4 都要存在**，空的时候是 `22 00`；少写这个字段固件解析会走偏。
 * - **type3 的 `OtaSize` 是 zip 文件字节数**（文件夹打包才是解压总和）。
 * - **type9 只是"开始安装"，不是成功**；要等重启后 type1 回报 `OsVersion` 且
 *   `OtaValidationConfirmed=true` 才算完成。
 * - 固件对相同 MD5 的资源会 keep 不传（`FILES resource plan: keep=…`），所以它可能只索取一部分
 *   文件；眼镜里已经是同一份内容时，可能一个分片都不请求就进安装。
 * - **版本号能证明的东西有限**：刷前刷后版本号相同时（原厂 1.0.8.13 → 基于 1.0.8.13 的自建包就是
 *   这种情况），type1 分不出新旧固件，只说明眼镜重启并通过了校验。这时 [status] 里 `sameVersion`
 *   为 true，由 [OtaOutcome] 结合 Glassly 身份给结论；如果这次连一个字节都没被索取，手机手里就
 *   没有任何证据表明写入发生过，会话不报 completed（lens-native 的 FlashController 同样把
 *   「传了 0 字节」判为「什么都没装」）。
 */
/**
 * 眼镜开始安装（type9）后，等它重启回来的最长时间。安装器要擦写 NOR 和 NAND，耗时取决于有多少文件
 * 要重写；参考实现（lens-native 的 FlashController）同样等 15 分钟。连接层的自动重连用同一个窗口
 * （[ConnectionSupervisor.expectAbsence]），否则它在约一分钟后就不再找眼镜，这里却还在等。
 */
internal const val OTA_REBOOT_WAIT_MS = 15 * 60_000L

/**
 * type9 之后，链路至少要离开这么久才算「眼镜真的重启了」。
 *
 * 固件侧没有启动计数（F7），手机分不出「一次秒级抖动」和「重启」：抖动之后旧系统还在跑，
 * 它会回报刷前的版本号，同版本刷入时就等于一次假成功。真重启要关机再开机，断线远长于
 * 一次抖动。取 20 秒：够短，不会把正常的快重启挡在外面；够长，能滤掉蓝牙抖动。
 */
internal const val MIN_REBOOT_AWAY_MS = 20_000L

internal class OtaController(
    private val cacheDir: File,
    private val logFile: File?,
    private val sendFrame: (ByteArray, (Result<Unit>) -> Unit) -> Unit,
    private val logSink: (String) -> Unit,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Main.immediate),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** 会话以 completed 结束时调用一次：让外面趁眼镜刚回来，重新问它现在跑的是什么。 */
    private val onCompleted: () -> Unit = {},
    /** 单调时钟（毫秒），只用来算「等重启」还剩多久。 */
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    // 会话状态只在主线程修改。取消不能立即打断文件 IO，串行使用同一缓存目录。
    private val preparationLock = Mutex()
    private var preparing: Job? = null
    private var watchdog: Job? = null
    private var verify: Job? = null
    private var generation = 0
    private var device: String? = null
    private var zipMd5: String? = null
    private var archiveSha256: String? = null
    private var probeResult: ((JSONObject) -> Unit)? = null

    /**
     * Evidence that a session was in flight when the process went away. Written at type9 and
     * removed whenever the session finishes, so it survives only a kill: the in-memory state
     * cannot tell the next process that the glasses may be mid-install.
     */
    private val inFlightFile = File(cacheDir, "ota-in-flight.json")

    /** The session this process found on disk and did not start itself; null when there was none. */
    @Volatile var interrupted: JSONObject? = null
        private set

    init {
        interrupted = runCatching { inFlightFile.takeIf { it.exists() }?.let { JSONObject(it.readText()) } }.getOrNull()
        // Read once, then clear: it is a prompt for the user, not a state to keep re-reporting.
        runCatching { inFlightFile.delete() }
    }

    /** 同时写一份到 external files 的 ota.log：vivo 的 logcat 缓冲太短，排查时经常抓不到。 */
    private fun log(line: String) {
        logSink(line)
        runCatching {
            val f = logFile ?: return
            if (f.length() > 400_000) f.delete()
            f.appendText(line + "\n")
        }
    }
    private companion object {
        const val PROTOCOL = 0x09
        const val SEQ_START = 0xC000
        /** 固件的分片上限：OpenRayneo 用 65 000，Turbo/GlassesKit 用 64 000，取下限更安全。 */
        const val CHUNK = 64_000
        const val OS_PREFIX = "Strix OS "
    }

    @Volatile var running = false
        private set
    @Volatile var stage = "idle"
        private set
    @Volatile var progress = 0
        private set
    @Volatile var error: String? = null
        private set
    /** 目标版本，裸号（不带 `Strix OS ` 前缀）。 */
    @Volatile var version = ""
        private set
    /** 眼镜当前版本，preflight type1 回报的原样字符串。 */
    @Volatile var currentVersion = ""
        private set
    /** 刷之前眼镜回报的版本（原样字符串）。安装后 [currentVersion] 会被新的回报覆盖，这个不会。 */
    @Volatile var previousVersion = ""
        private set
    /** 第几次升级会话。外面用它区分「这个结论是哪一次刷机的」。 */
    @Volatile var run = 0
        private set
    /** 已经成功写出到链路的分片字节数。[sentBytes] 是交给链路的，写出失败的也算在里面。 */
    @Volatile private var servedBytes = 0L
    /** 收到 type9 时定下的「等重启」截止时刻（[now] 的刻度）。之后每次断线都按它算剩余时间，不重新起算。 */
    private var installDeadline = 0L
    @Volatile var detail = ""
        private set
    /** 眼镜最近一次 type1 回报。 */
    @Volatile var firmware: JSONObject? = null
        private set

    private var sequence = SEQ_START
    private var items: List<JSONObject> = emptyList()
    private var manifestRaw = ByteArray(0)
    private var files = mapOf<String, File>()
    private var sizes = mapOf<String, Int>()
    private var archiveBytes = 0L
    private var totalBytes = 0L
    private var sentBytes = 0L
    private var installSeen = false
    private var dryRun = false
    /** type9 之后链路断开的时刻；还没断过为 -1。用来区分「真重启」和「一次抖动」。 */
    @Volatile private var droppedAt = -1L
    private var manifestAsData = false
    /**
     * "hold" = 收到 type7 只记录不发字节，用来判断固件是否已接受这次会话。
     * 此时已经进入传输会话，不能代替本地只读预检。
     */
    private var sliceMode = "send"
    /**
     * "files" = legacy：type6 发 OtaFileInfo.json 数组，固件逐项校验 BurnMode/BurnAddr。
     * "zip"   = typed：type6 发 {PackageInfoVersion,PackageType,Files}，整包当一个文件传，
     *           固件自己解压安装（固件 strings：`ZIP package currently supports exactly one file`）。
     */
    private var packageType = "files"

    /** 下一步等哪个 type 的应答。0 表示不设预期。 */
    @Volatile private var awaitType = 0

    var archivePath: String = ""

    fun start(
        archive: File, targetVersion: String, dryRun: Boolean = false, manifestAsData: Boolean = false,
        sliceMode: String = "send", packageType: String = "files", expectedSha256: String? = null,
        deviceAddress: String? = null, onProbe: ((JSONObject) -> Unit)? = null,
    ): Boolean {
        if (running) return false
        val session = ++generation
        probeResult = onProbe
        error = null
        progress = 0
        installSeen = false
        droppedAt = -1L
        sentBytes = 0
        archiveBytes = 0
        archiveSha256 = null
        totalBytes = 0
        detail = ""
        currentVersion = ""
        previousVersion = ""
        run++
        servedBytes = 0
        installDeadline = 0
        stage = "preparing"
        running = true
        awaitType = 0
        archivePath = archive.absolutePath
        version = bare(targetVersion)
        device = deviceAddress
        this.dryRun = dryRun
        this.manifestAsData = manifestAsData
        this.sliceMode = sliceMode
        this.packageType = packageType
        val requestedVersion = version
        preparing = scope.launch {
            try {
                val pkg = withContext(io) {
                    preparationLock.withLock {
                        // 每次准备用自己的目录：上一个服务实例里还没停下来的解压（取消打断不了文件 IO）
                        // 不会写进这一次已经校验过的文件。
                        val base = File(cacheDir, "ota")
                        base.deleteRecursively()
                        val root = File(base, "run-${System.nanoTime()}")
                        check(root.mkdirs()) { "无法创建固件缓存" }
                        OtaPackage.prepare(archive, root, requestedVersion, packageType == "zip", expectedSha256, dryRun)
                    }
                }
                if (session == generation && running) prepared(pkg)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                if (session == generation) fail("准备阶段失败：${e.message}")
            }
        }
        return true
    }

    private fun prepared(pkg: OtaPackage) {
        archiveBytes = pkg.archiveSize
        archiveSha256 = pkg.sha256
        manifestRaw = pkg.manifest
        items = pkg.items
        files = pkg.files
        sizes = files.mapValues { it.value.length().toInt() }
        zipMd5 = pkg.zipMd5
        version = pkg.version
        totalBytes = sizes.values.sumOf { it.toLong() }
        detail = if (packageType == "zip") "ZIP 直装 · ${files.keys.single()} · $archiveBytes B · 目标 $version"
        else "${items.size} 个文件 · ${totalBytes} B · 目标 ${version.ifBlank { "未指定" }} · zip $archiveBytes B"
        if (dryRun) {
            finish("ready")
            log("固件包本地校验通过：$detail")
            return
        }
        runCatching { logFile?.delete() }
        log("固件升级开始：$detail")
        step(1)
    }

    /** 发一条 preflight 查询 / 提交 / 等待，并登记"下一步等哪个 type". */
    private fun step(type: Int) {
        awaitType = type
        when (type) {
            1 -> { stage = "preflightVersion"; send(1, null) }
            2 -> { stage = "preflightBattery"; send(2, null) }
            3 -> { stage = "preflightSpace"; send(3, JSONObject().put("OtaSize", archiveBytes)) }
            11 -> { stage = "preflightIdle"; send(11, null) }
            4 -> { stage = "openingTransferPage"; send(4, JSONObject().put("Mode", 2)) }
        }
        armWatchdog(type, 15)
    }

    private fun armWatchdog(type: Int, seconds: Int) = armWatchdogMs(type, seconds * 1000L)

    private fun armWatchdogMs(type: Int, millis: Long) {
        watchdog?.cancel()
        if (!running) return
        watchdog = scope.launch {
            delay(millis)
            if (running && awaitType == type) {
                fail(if (installSeen) "未收到重启后的版本确认，安装结果未知，请重连核对" else "等眼镜应答 type=$type 超时（${millis / 1000}s）")
            }
        }
    }

    /** 这次（或最近一次）升级会话针对的那副眼镜的蓝牙地址。 */
    val sessionDevice: String? get() = device

    /** 已收到 type9，正在等眼镜装完重启后连回来。 */
    val awaitingReboot: Boolean get() = running && installSeen && stage == "installing"

    /** 还要等眼镜多久（毫秒）；不在等重启时为 0。连接层的自动重连用同一个数，两边一起到期。 */
    val rebootWaitLeftMs: Long get() = if (awaitingReboot) (installDeadline - now()).coerceAtLeast(0L) else 0L

    fun disconnected() {
        if (!running || dryRun) return
        generation++
        if (stage == "preparing") preparing?.cancel()
        if (!installSeen) {
            fail("传输完成前连接中断，请检查眼镜状态", notifyDevice = false)
            return
        }
        verify?.cancel()
        awaitType = 0
        stage = "installing"
        droppedAt = now()
        // 截止时刻在 type9 时就定了：链路反复抖动不会把等待一次次续满。
        armWatchdogMs(0, (installDeadline - now()).coerceAtLeast(0L))
    }

    fun connected(address: String?) {
        if (!running || !installSeen || stage != "installing") return
        if (address.isNullOrBlank() || !address.equals(device, ignoreCase = true)) {
            fail("重连设备与升级前不一致，无法确认安装结果")
            return
        }
        // 一次秒级抖动不是重启：旧系统还在跑，它会回报刷前的版本号。
        // 版本会变时这不是问题——旧版本号与目标不符，直接判失败。
        // 只有同版本刷入时，版本号证明不了任何事，才必须靠「离开了多久」来区分。
        val away = if (droppedAt < 0L) Long.MAX_VALUE else now() - droppedAt
        if (sameVersion && away < MIN_REBOOT_AWAY_MS) {
            log("重连只离开了 ${away / 1000}s，不像重启（需 ≥${MIN_REBOOT_AWAY_MS / 1000}s），继续等")
            return
        }
        stage = "verifying"
        awaitType = 1
        // 至少等 240 秒；离 type9 定下的截止时刻更远时，等到那个时刻。
        armWatchdogMs(1, maxOf(240_000L, installDeadline - now()))
        verify = scope.launch {
            while (running && stage == "verifying") {
                send(1, null)
                delay(5_000)
            }
        }
    }

    private fun onInstalledVersion(json: JSONObject?) {
        currentVersion = json?.optString("OsVersion").orEmpty()
        if (json?.optBoolean("OtaValidationConfirmed") != true ||
            json.optString("OtaValidationState").ifBlank { "idle" } != "idle") return
        if (bare(currentVersion) != version) {
            fail("重启后版本不符：眼镜为 $currentVersion，目标为 $version")
            return
        }
        if (sameVersion && servedBytes == 0L) {
            // 版本号和刷前一样，这次会话又没有一段数据成功写出给眼镜：手机手里没有一条能说明写入发生过的证据。
            fail((if (sentBytes == 0L) "眼镜没有索取任何数据就报告开始安装" else "眼镜索取的数据没有一段成功写出") +
                "，重启后版本号也与刷前相同（$currentVersion）：没有证据表明固件被写入。" +
                "如果眼镜里本来就是同一份固件，这是正常的（没有需要写的内容）")
            return
        }
        finish("completed")
        runCatching { onCompleted() }
        log(if (sameVersion) "眼镜已确认系统版本 $currentVersion（与刷前相同，版本号本身不能证明新固件已生效）"
            else "眼镜已确认系统版本 $currentVersion（刷前为 $previousVersion）")
    }

    /** 刷前眼镜就是目标版本号：重启后的版本回报分不出新旧固件。 */
    private val sameVersion: Boolean get() = previousVersion.isNotBlank() && bare(previousVersion) == version

    /** 由 BridgeService 在 SPP 收到 0x09 帧时调用。 */
    fun receive(frame: ProtocolCodec.Frame) {
        if (frame.protocol != PROTOCOL) return
        val msg = runCatching { ProtocolCodec.message(frame.payload) }.getOrNull() ?: return
        val json = msg.json?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
        log("OTA ← type=${msg.type} ${frame.payload.size}B ${msg.json?.take(120).orEmpty()}")
        // type1 是版本回报，任何时候都记一份，给 firmware_version 用。
        if (msg.type == 1) firmware = json
        if (!running || dryRun || stage == "preparing") return
        when (msg.type) {
            1 -> if (awaitType == 1) {
                if (installSeen) onInstalledVersion(json) else onPreflightVersion(json)
            }
            2 -> if (awaitType == 2) onPreflightBattery(json)
            3 -> if (awaitType == 3) onPreflightSpace(json)
            4 -> if (awaitType == 4) onStartAck(json)
            5 -> if (awaitType == 5) onVersionRequest()
            6 -> if (awaitType == 6) onManifestRequest(json)
            7 -> if (awaitType == 7) scope.launch { sendChunk(json) }
            8 -> if (awaitType == 7) progress = (json?.optInt("Progress", progress) ?: progress).coerceIn(0, 100)
            9 -> if (awaitType == 7) {
                generation++ // 重启导致的旧分片发送回调不能终止安装确认。
                installSeen = true
                stage = "installing"
                progress = 100
                log("眼镜已开始安装，等它重启后回报版本")
                // 同版本重刷时，旧系统也会回报相同版本。必须等断线重连。
                awaitType = 0
                installDeadline = now() + OTA_REBOOT_WAIT_MS
                runCatching {
                    inFlightFile.writeText(JSONObject()
                        .put("device", device ?: "").put("version", version)
                        .put("run", run).put("at", System.currentTimeMillis()).toString())
                }
                armWatchdogMs(0, OTA_REBOOT_WAIT_MS)
            }
            10 -> fail("固件侧报错 errcode=${json?.optString("errcode")}", notifyDevice = false)
            11 -> if (awaitType == 11) onPreflightIdle(json)
        }
    }

    private fun onPreflightVersion(json: JSONObject?) {
        if (json == null || (json.opt("OsVersion") as? String).isNullOrBlank()) {
            fail("眼镜未回报系统版本")
            return
        }
        val state = json.optString("OtaValidationState")
        val confirmed = !json.has("OtaValidationConfirmed") || json.optBoolean("OtaValidationConfirmed")
        currentVersion = json.optString("OsVersion")
        previousVersion = currentVersion
        val types = json.optJSONArray("PackageTypes")?.let { a ->
            (0 until a.length()).map { a.optString(it) }
        }.orEmpty()
        log("当前固件：$currentVersion，PackageTypes=$types，校验状态=$state")
        if (state.isNotBlank() && state != "idle") { fail("眼镜还在校验上一次升级（$state），重启眼镜后再来"); return }
        if (!confirmed) { fail("上一次升级尚未确认通过，重启眼镜后再来"); return }
        val required = if (packageType == "zip") "zip" else "files"
        if ((json.has("PackageTypes") || required == "zip") && types.none { it.equals(required, ignoreCase = true) }) {
            fail("眼镜的升级通道不接受 $required 包（PackageTypes=$types）")
            return
        }
        step(2)
    }

    private fun onPreflightBattery(json: JSONObject?) {
        val level = json?.optString("BatteryLevel")?.toIntOrNull() ?: -1
        log("电量 $level%")
        if (level !in 0..100) { fail("眼镜没有回报电量，无法确认可安全刷机"); return }
        if (level < 50) { fail("电量 $level% 低于 50%，先充电再刷"); return }
        step(3)
    }

    private fun onPreflightSpace(json: JSONObject?) {
        if (json?.optBoolean("Result") == true) { log("空间检查通过"); step(11) }
        else fail("眼镜报告空间不足（需要 $archiveBytes B）")
    }

    private fun onPreflightIdle(json: JSONObject?) {
        if (json?.optBoolean("Result") == true) {
            log("眼镜空闲，提交升级会话（type4 Mode=2）")
            step(4)
        } else fail("眼镜不空闲（可能在录音/通话/其他传输），稍后再试")
    }

    private fun onStartAck(json: JSONObject?) {
        if (json?.optBoolean("Result") != true) { fail("眼镜拒绝进入升级传输页"); return }
        stage = "waitingRequest"; awaitType = 5
        log("已进入传输页，等眼镜请求版本")
        armWatchdog(5, 30)
    }

    private fun onVersionRequest() {
        stage = "sendingVersion"; awaitType = 6
        // 固件在 OsVersion 里写的就是 "Strix OS x.y.z.w"，OtaVersion 也要同一格式。
        send(5, JSONObject().put("OtaVersion", OS_PREFIX + version))
        armWatchdog(6, 30)
    }

    private fun onManifestRequest(json: JSONObject?) {
        val asked = bare(json?.optString("OtaVersion").orEmpty())
        if (asked.isNotBlank() && asked != version) { fail("版本不匹配：眼镜要 $asked，本包 $version"); return }
        stage = "transferring"; awaitType = 7
        sendManifest()
        armWatchdog(7, 60)
    }

    private suspend fun sendChunk(json: JSONObject?) {
        val name = json?.optString("Name").orEmpty()
        val start = json?.optString("Start")?.toIntOrNull() ?: -1
        val size = json?.optString("Size")?.toIntOrNull() ?: 0
        val file = files[name]
        val total = sizes[name]
        if (file == null || total == null) { fail("眼镜请求了清单外的文件：$name"); return }
        if (start < 0 || start >= total || size <= 0 || size > CHUNK || size > total - start) {
            fail("非法分片 $name start=$start size=$size total=$total"); return
        }
        if (sliceMode == "hold") {
            // 固件已经开口要分片 = 它接受了这次会话（版本、清单都过了）。这里一个字节都不发。
            finish("accepted")
            error = null
            detail = "$detail · 固件已接受会话，首个请求 $name@$start+$size（hold 未发送）"
            log("【探测结论】固件已接受本次会话：请求 $name @$start +$size。hold 模式，未发送任何字节。")
            return
        }
        // The slice is read off the main thread: receive() runs on it, and a 64 KB read per
        // request there stalls every other frame handler for the whole transfer.
        val buffer = try {
            withContext(io) {
                ByteArray(size).also { RandomAccessFile(file, "r").use { raf -> raf.seek(start.toLong()); raf.readFully(it) } }
            }
        } catch (t: Throwable) { fail("读分片失败 $name@$start：${t.message}"); return }
        if (!running) return
        sentBytes += size
        progress = (sentBytes * 100 / totalBytes.coerceAtLeast(1)).coerceAtMost(100).toInt()
        send(7, JSONObject().put("Name", name).put("Start", start).put("Size", size), buffer)
        armWatchdog(7, 60)
    }

    /** 主动查眼镜当前固件版本：发 type1，眼镜回 `{OsVersion, PackageTypes, ...}`. */
    fun queryVersion() {
        check(!running) { "固件操作进行中，请稍后查询" }
        firmware = null
        send(1, null)
    }

    fun cancel() {
        if (!running) return
        // Tell the glasses before dropping the session: otherwise they sit on the transfer page
        // waiting for slices that will never come.
        if (awaitType in 4..7) runCatching { send(10, JSONObject().put("errcode", "用户中止")) }
        preparing?.cancel()
        finish("cancelled")
        log(if (installSeen) "已停止等待版本确认，眼镜可能仍在安装" else "固件升级已取消（已通知眼镜退出传输页）")
    }

    fun close() {
        cancel()
        scope.cancel()
    }

    fun status(): JSONObject = JSONObject()
        .put("running", running).put("stage", stage).put("progress", progress)
        .put("version", version).put("currentVersion", currentVersion)
        .put("previousVersion", previousVersion).put("sameVersion", sameVersion)
        .put("run", run).put("served", servedBytes)
        .put("detail", detail).put("error", error ?: "")
        .put("sent", sentBytes).put("total", totalBytes).put("zip", archiveBytes)
        .put("awaitType", awaitType).put("archive", archivePath).put("sha256", archiveSha256 ?: "")

    private fun finish(next: String) {
        watchdog?.cancel()
        verify?.cancel()
        stage = next
        awaitType = 0
        running = false
        runCatching { inFlightFile.delete() }
        // The unpacked package is ~31 MB and nothing reads it after the session ends.
        scope.launch { withContext(io) { runCatching { File(cacheDir, "ota").deleteRecursively() } } }
        val callback = probeResult
        probeResult = null
        callback?.invoke(status())
    }

    private fun fail(message: String, notifyDevice: Boolean = true) {
        if (!running) return
        val transferring = awaitType in 4..7
        error = message
        finish("failed")
        log("固件升级失败：$message")
        if (notifyDevice && transferring) runCatching { send(10, JSONObject().put("errcode", message)) }
    }

    /** [served]：这一帧带的分片字节数；写出成功后才计入 [servedBytes]。 */
    private fun write(type: Int, payload: ByteArray, served: Int = 0) {
        val session = generation
        val flash = run
        val result: (Result<Unit>) -> Unit = { r ->
            // 写出成功才算眼镜拿得到这段数据。不看会话代次：type9 之后才回来的成功回调，数据同样已经写出去了。
            if (served > 0 && r.isSuccess && flash == run) servedBytes += served
            if (session == generation && type != 10) r.onFailure {
                // 收到 type9 之后只剩版本查询在发。眼镜重启期间查询写不出去是正常的：
                // 这时结束会话，后面真正的断线和重连就没人等了。交给断线处理和等待期限。
                if (running && !installSeen) fail("发送 type=$type 失败：${it.message}", notifyDevice = false)
            }
        }
        try {
            sendFrame(payload, result)
        } catch (e: Exception) {
            if (!running) throw e
            result(Result.failure(e))
        }
    }

    private fun send(type: Int, json: JSONObject?, data: ByteArray? = null) {
        sequence = (sequence + 1) and 0xFFFF
        if (type != 7) log("OTA → type=$type ${json?.toString()?.take(140).orEmpty()}${if (data != null) " +${data.size}B" else ""}")
        write(type, otaFrame(type, json?.toString()?.toByteArray(Charsets.UTF_8) ?: ByteArray(0), data),
            served = if (type == 7) data?.size ?: 0 else 0)
    }

    /** 清单是 `OtaFileInfo.json` 的原始字节，固件按 field 3 的 JSON 文本解析。 */
    private fun sendManifest() {
        sequence = (sequence + 1) and 0xFFFF
        if (packageType == "none") {
            log("【探测】收到清单请求，静默不回应，观察 errcode=5 是否仍会到来")
            return
        }
        if (packageType == "junk") {
            val bytes = "{}".toByteArray(Charsets.UTF_8)
            log("【探测】发送空对象包信息 ${bytes.size} B，看错误码是否仍为 5")
            write(6, otaFrame(6, bytes, null))
            return
        }
        if (packageType == "typed") {
            val arr = JSONArray()
            for (o in items) {
                arr.put(JSONObject()
                    .put("Name", o.optString("Name"))
                    .put("Size", o.optLong("Size"))
                    .put("Md5", o.optString("Md5"))
                    .put("BurnMode", o.optInt("BurnMode"))
                    .put("BurnAddr", o.optString("BurnAddr"))
                    .put("BurnPath", o.optString("BurnPath")))
            }
            val typed = JSONObject()
                .put("PackageInfoVersion", 2)
                .put("PackageType", "Files")
                .put("Files", arr)
            val bytes = typed.toString().toByteArray(Charsets.UTF_8)
            log("发送 typed 包信息 ${bytes.size} B：PackageType=Files files=${arr.length()}")
            write(6, otaFrame(6, bytes, null))
            return
        }
        if (packageType == "zip") {
            val zipName = files.keys.first()
            val typed = JSONObject()
                .put("PackageInfoVersion", 2)
                .put("PackageType", "ZIP")
                .put("Files", JSONArray().put(JSONObject()
                    .put("Name", zipName)
                    .put("Size", archiveBytes)
                    .put("Md5", zipMd5)))
            val bytes = typed.toString().toByteArray(Charsets.UTF_8)
            log("发送 ZIP 包信息 ${bytes.size} B：$typed")
            write(6, otaFrame(6, bytes, null))
            return
        }
        log("发送清单 ${manifestRaw.size} B（${if (manifestAsData) "f4" else "f3"}）")
        val bytes = if (manifestAsData) ByteArray(0) else manifestRaw
        write(6, otaFrame(6, bytes, if (manifestAsData) manifestRaw else null))
    }

    /**
     * 0x09 的帧：`08 01 | 10 <type> | 1a <len> <json> | 22 <len> <data>`。
     * field 4 永远存在（空的写 `22 00`），OpenRayneo 的硬件验证帧和 GlassesKit 都这么做。
     */
    private fun otaFrame(type: Int, json: ByteArray, data: ByteArray?): ByteArray {
        val body = java.io.ByteArrayOutputStream()
        body.write(byteArrayOf(8, 1, 16))
        body.write(varint(type.toLong()))
        body.write(0x1a); body.write(varint(json.size.toLong())); body.write(json)
        val binary = data ?: ByteArray(0)
        body.write(0x22); body.write(varint(binary.size.toLong())); if (binary.isNotEmpty()) body.write(binary)
        return ProtocolCodec.frame(PROTOCOL, sequence, body.toByteArray())
    }

    private fun varint(value: Long): ByteArray {
        var v = value
        val out = java.io.ByteArrayOutputStream()
        while (true) {
            val b = (v and 0x7F).toInt()
            v = v ushr 7
            if (v == 0L) { out.write(b); break }
            out.write(b or 0x80)
        }
        return out.toByteArray()
    }

    private fun bare(value: String): String =
        value.trim().removePrefix(OS_PREFIX).trim()
}
