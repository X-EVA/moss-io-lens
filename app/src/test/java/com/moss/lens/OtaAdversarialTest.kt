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
 * 对抗性回路：让 [FakeGlasses] 做出真固件可能做、但不守规矩的事——重传、乱序、
 * 越界索要、谎报进度、中途报错、重复发安装信号——看 App 会不会把会话搞错、
 * 或者把不该发的固件字节发出去。
 *
 * 这里一半是断言「App 拒绝得对」，另一半是把 App 的真实行为钉下来（比如进度条会
 * 跟着眼镜的谎报走），方便以后改的时候知道动了什么。
 */
class OtaAdversarialTest {
    @get:Rule val temp = TemporaryFolder()
    private val bundled = File("src/main/assets", BuiltinFirmware.ASSET)
    private val inbox = ArrayDeque<ProtocolCodec.Frame>()
    private var caches = 0
    private lateinit var ota: OtaController

    private fun use(glasses: FakeGlasses): OtaController {
        ota = OtaController(
            temp.newFolder("cache-${caches++}"), null,
            { bytes, done ->
                glasses.feed(bytes).forEach { inbox.addLast(ProtocolCodec.StreamDecoder().append(it).single()) }
                done(Result.success(Unit))
            },
            {}, CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined,
        )
        return ota
    }

    @After fun close() { if (::ota.isInitialized) ota.close() }

    private fun pump(maxFrames: Int = Int.MAX_VALUE) {
        var processed = 0
        while (inbox.isNotEmpty() && processed < maxFrames) {
            ota.receive(inbox.removeFirst())
            check(++processed <= 200_000) { "协议对端没有收敛，App 停在 ${ota.stage}" }
        }
    }

    @Test fun aRetransmittedSliceIsServedTwiceAndTheFileStillChecksOut() {
        val glasses = FakeGlasses(slicePolicy = "duplicate")
        val ota = use(glasses)
        assertTrue(ota.start(bundled, BuiltinFirmware.VERSION, deviceAddress = "A"))
        pump()
        assertNull(glasses.error)
        assertEquals(23, glasses.received.size)
        assertEquals("installing", ota.stage)
        // 首片被要了两次，App 照发；累计发送量因此超过清单总量，进度靠 coerce 压在 100。
        val status = ota.status()
        assertTrue(status.getLong("sent") > status.getLong("total"))
        assertEquals(100, ota.progress)
    }

    @Test fun slicesArrivingInReverseOrderStillDeliverEveryByte() {
        val glasses = FakeGlasses(slicePolicy = "reverse")
        val ota = use(glasses)
        assertTrue(ota.start(bundled, BuiltinFirmware.VERSION, deviceAddress = "A"))
        pump()
        assertNull(glasses.error)
        assertEquals(23, glasses.received.size)
        assertEquals("installing", ota.stage)
        ZipFile(bundled).use { zip ->
            for ((name, bytes) in glasses.received) {
                val original = zip.getInputStream(zip.getEntry(name)).use { it.readBytes() }
                assertArrayEquals(name, original, bytes)
            }
        }
    }

    @Test fun illegalSliceRequestsAreRejectedWithoutSendingFirmware() {
        for (policy in listOf("oversize", "unknownFile", "negativeStart")) {
            inbox.clear()
            val glasses = FakeGlasses(slicePolicy = policy)
            val ota = use(glasses)
            assertTrue(ota.start(bundled, BuiltinFirmware.VERSION, deviceAddress = "A"))
            pump()
            assertEquals("$policy 应该被拒绝", "failed", ota.stage)
            assertTrue("$policy 不该收到任何固件字节", glasses.received.isEmpty())
            assertFalse("$policy 不该发出任何分片", glasses.transcript.contains(7))
            // App 会把错误回给眼镜，让它别停在传输页。
            assertTrue("$policy 应该通知眼镜", glasses.transcript.contains(10))
            ota.close()
        }
    }

    @Test fun aGlassesReportedProgressCannotFakeCompletion() {
        val glasses = FakeGlasses(progressSpam = true, failAfterSlices = 2)
        val ota = use(glasses)
        assertTrue(ota.start(bundled, BuiltinFirmware.VERSION, deviceAddress = "A"))
        pump()
        assertEquals("failed", ota.stage)
        assertTrue(glasses.received.isEmpty())
        // 眼镜每片都谎报 100%，但 App 每次发分片都会按实际发送量重算进度，
        // 所以谎报只在两次分片之间的间隙生效，停在失败时进度仍然是真实值。
        assertTrue("进度应该反映实际发送量，实际是 ${ota.progress}", ota.progress < 5)
    }

    @Test fun aManifestRequestWithoutAVersionIsStillServed() {
        val glasses = FakeGlasses(manifestWithoutVersion = true)
        val ota = use(glasses)
        assertTrue(ota.start(bundled, BuiltinFirmware.VERSION, deviceAddress = "A"))
        pump()
        // 眼镜不指定目标版本时 App 不做核对，直接发清单——版本核对只在对端开口时生效。
        assertEquals("installing", ota.stage)
        assertEquals(23, glasses.received.size)
    }

    @Test fun anErrorDuringPreflightStopsBeforeAnyFirmware() {
        val glasses = FakeGlasses(errorAtType = 2)
        val ota = use(glasses)
        assertTrue(ota.start(bundled, BuiltinFirmware.VERSION, deviceAddress = "A"))
        pump()
        assertEquals("failed", ota.stage)
        assertEquals(listOf(1, 2), glasses.transcript)
        assertTrue(glasses.received.isEmpty())
    }

    @Test fun aRepeatedInstallSignalDoesNotChangeTheSession() {
        val glasses = FakeGlasses(duplicateInstall = true)
        val ota = use(glasses)
        assertTrue(ota.start(bundled, BuiltinFirmware.VERSION, deviceAddress = "A"))
        pump()
        assertEquals("installing", ota.stage)
        ota.disconnected()
        glasses.reboot()
        ota.connected("A")
        pump()
        assertEquals("completed", ota.stage)
        assertFalse(ota.running)
    }

    @Test fun aDisconnectBeforeInstallFailsTheSession() {
        val glasses = FakeGlasses()
        val ota = use(glasses)
        assertTrue(ota.start(bundled, BuiltinFirmware.VERSION, deviceAddress = "A"))
        pump(6)
        ota.disconnected()
        assertEquals("failed", ota.stage)
        assertTrue(ota.error!!.contains("传输完成前连接中断"))
        // 断线之后对端再说什么都不会改变结论。
        pump()
        assertEquals("failed", ota.stage)
        assertFalse(glasses.transcript.contains(9))
    }

    @Test fun framesAfterCancelAreIgnored() {
        val glasses = FakeGlasses()
        val ota = use(glasses)
        assertTrue(ota.start(bundled, BuiltinFirmware.VERSION, deviceAddress = "A"))
        pump(6)
        ota.cancel()
        assertEquals("cancelled", ota.stage)
        pump()
        assertEquals("cancelled", ota.stage)
        assertFalse(ota.running)
    }
}
