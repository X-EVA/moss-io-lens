// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile

/**
 * 把 App 的刷写链路接到 [FakeGlasses] 上跑到底：真实内置固件包、真实帧编码、
 * 真实分片与文件 IO，只把蓝牙换成内存管道。
 *
 * 覆盖的是软件侧能验证的全部——App 发出去的每一帧、每一个字节。未覆盖的仍然是眼镜侧：
 * 真实写入、重启后能否起来、DSP 加载。
 */
class OtaLoopbackTest {
    @get:Rule val temp = TemporaryFolder()
    private val bundled = File("src/main/assets", BuiltinFirmware.ASSET)
    private val inbox = ArrayDeque<ProtocolCodec.Frame>()
    private val logs = mutableListOf<String>()
    private lateinit var ota: OtaController

    private fun use(glasses: FakeGlasses): OtaController {
        ota = OtaController(
            temp.root, null,
            { bytes, done ->
                glasses.feed(bytes).forEach { inbox.addLast(ProtocolCodec.StreamDecoder().append(it).single()) }
                done(Result.success(Unit))
            },
            { logs += it },
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined,
        )
        return ota
    }

    @After fun close() { if (::ota.isInitialized) ota.close() }

    /** 把对端的应答回灌给 App，直到没有新帧。 */
    private fun pump() {
        var guard = 0
        while (inbox.isNotEmpty()) {
            ota.receive(inbox.removeFirst())
            check(++guard <= 200_000) { "协议对端没有收敛，App 停在 ${ota.stage}" }
        }
    }

    @Test fun theBundledPackageReachesTheGlassesByteForByte() {
        val glasses = FakeGlasses()
        val ota = use(glasses)
        assertTrue(ota.start(bundled, BuiltinFirmware.VERSION, packageType = "files", deviceAddress = "A"))
        pump()
        // preflight 顺序不能错：跳过任何一步直接发 type4 会被固件当成异常会话。
        assertEquals(listOf(1, 2, 3, 11, 4, 5, 6), glasses.transcript.take(7))
        assertEquals("installing", ota.stage)
        assertEquals(100, ota.progress)
        assertNull(glasses.error)
        assertEquals(23, glasses.received.size)
        ZipFile(bundled).use { zip ->
            for ((name, bytes) in glasses.received) {
                val original = zip.getInputStream(zip.getEntry(name)).use { it.readBytes() }
                assertArrayEquals(name, original, bytes)
            }
        }
        // type9 只是"开始安装"，必须等断线重连后 type1 回报目标版本才算完成。
        ota.disconnected()
        glasses.reboot()
        ota.connected("A")
        pump()
        assertEquals("completed", ota.stage)
        assertFalse(ota.running)
    }

    @Test fun zipModeDeliversTheArchiveAsASingleFile() {
        val glasses = FakeGlasses()
        val ota = use(glasses)
        assertTrue(ota.start(bundled, BuiltinFirmware.VERSION, packageType = "zip", deviceAddress = "A"))
        pump()
        assertEquals("installing", ota.stage)
        assertNull(glasses.error)
        assertEquals(setOf(bundled.name), glasses.received.keys)
        assertArrayEquals(bundled.readBytes(), glasses.received[bundled.name])
    }

    @Test fun aGlassesThatKeepsEveryFileStillStartsInstalling() {
        // 同版本重刷时真固件会 keep 掉所有同 MD5 的资源，一个分片都不请求。
        val glasses = FakeGlasses(keepEverything = true)
        val ota = use(glasses)
        assertTrue(ota.start(bundled, BuiltinFirmware.VERSION, deviceAddress = "A"))
        pump()
        assertEquals("installing", ota.stage)
        assertTrue(glasses.received.isEmpty())
        assertEquals(listOf(1, 2, 3, 11, 4, 5, 6), glasses.transcript)
    }

    @Test fun preflightFailuresNeverSendAFirmwareByte() {
        for (glasses in listOf(
            FakeGlasses(battery = 49),
            FakeGlasses(spaceOk = false),
            FakeGlasses(idle = false),
        )) {
            inbox.clear()
            val ota = use(glasses)
            assertTrue(ota.start(bundled, BuiltinFirmware.VERSION, deviceAddress = "A"))
            pump()
            assertEquals("failed", ota.stage)
            assertTrue(glasses.received.isEmpty())
            assertFalse(glasses.transcript.contains(7))
            ota.close()
        }
    }

    @Test fun zipModeNeedsAChannelThatAcceptsZip() {
        val glasses = FakeGlasses(packageTypes = listOf("files"))
        val ota = use(glasses)
        assertTrue(ota.start(bundled, BuiltinFirmware.VERSION, packageType = "zip", deviceAddress = "A"))
        pump()
        assertEquals("failed", ota.stage)
        assertTrue(glasses.received.isEmpty())
        assertEquals(listOf(1), glasses.transcript)
    }

    @Test fun aGlassesSideErrorStopsTheTransfer() {
        val glasses = FakeGlasses(failAfterSlices = 3)
        val ota = use(glasses)
        assertTrue(ota.start(bundled, BuiltinFirmware.VERSION, deviceAddress = "A"))
        pump()
        assertEquals("failed", ota.stage)
        assertTrue(ota.error!!.contains("errcode"))
        assertTrue(glasses.received.isEmpty())
    }

    @Test fun theGlassesRefusesToStartTransferringWhenItIsNotIdle() {
        val glasses = FakeGlasses(idle = false)
        val ota = use(glasses)
        assertTrue(ota.start(bundled, BuiltinFirmware.VERSION, deviceAddress = "A"))
        pump()
        assertEquals(listOf(1, 2, 3, 11), glasses.transcript)
        assertEquals("failed", ota.stage)
    }
}
