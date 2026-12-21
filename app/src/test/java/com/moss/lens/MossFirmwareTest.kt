// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import com.moss.lens.glassly.GlasslyWire
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the glasses run is asked on a worker and can take seconds. An answer must only ever be
 * published for the connection it was asked on: the firmware page and the verdict of a finished
 * update (see [OtaEvidence]) both read it.
 */
class MossFirmwareTest {
    private val r111 = GlasslyWire.Ident(
        version = 1, width = 640, height = 480, maxChunk = 480, storeKiB = 0, revision = 111, flags = 0,
        name = BuiltinFirmware.IDENT,
    )
    private lateinit var moss: MossFirmware
    /** Every state that was published, in order. */
    private val published = CopyOnWriteArrayList<MossFirmwareState>()

    @After fun close() { if (::moss.isInitialized) moss.close() }

    private fun settled(): MossFirmwareState {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            val state = moss.state
            if (state.checked && !state.busy) return state
            Thread.sleep(10)
        }
        error("the probe did not end: ${moss.state}")
    }

    /** No link: the Moss query cannot be written, so each probe goes straight to the Glassly channel. */
    private fun firmware(glassly: (call: Int) -> GlasslyWire.Ident?): MossFirmware {
        val calls = AtomicInteger()
        moss = MossFirmware(
            send = { _, done -> done(Result.failure(IllegalStateException("no link"))) },
            log = {}, changed = { published += moss.state },
            glasslyProbe = { glassly(calls.incrementAndGet()) },
        )
        return moss
    }

    @Test fun anAnswerIsPublishedWhenNothingChangedMeanwhile() {
        firmware { r111 }.refresh()
        val state = settled()
        assertTrue(state.glassly)
        assertEquals(BuiltinFirmware.IDENT, state.firmwareVersion)
    }

    @Test fun aProbeOfThePreviousConnectionIsNotPublishedForTheNextOne() {
        val asking = CountDownLatch(1)
        val answer = CountDownLatch(1)
        // First probe: glasses that run r111, slow to answer. Second probe: other glasses, no Glassly.
        firmware { call ->
            if (call == 1) {
                asking.countDown()
                answer.await(5, TimeUnit.SECONDS)
                r111
            } else null
        }
        moss.refresh()
        assertTrue(asking.await(5, TimeUnit.SECONDS))
        // The link changes while the first probe is still waiting for its answer.
        moss.connected()
        assertTrue("the new connection is probed although the old probe had not ended", moss.state.busy)
        answer.countDown()
        val state = settled()
        assertEquals("stock", state.kind)
        // Not for a moment either: the page and the verdict of an update read what is published.
        assertFalse("the old connection's identity must not be reported for the new one", published.any { it.glassly })
    }

    @Test fun aLostLinkLeavesNoProbeResultBehind() {
        val asking = CountDownLatch(1)
        val answer = CountDownLatch(1)
        firmware {
            asking.countDown()
            answer.await(5, TimeUnit.SECONDS)
            r111
        }
        moss.refresh()
        assertTrue(asking.await(5, TimeUnit.SECONDS))
        moss.disconnected()
        answer.countDown()
        Thread.sleep(200)
        assertEquals(MossFirmwareState(), moss.state)
        // And the next probe is not refused as "one is already running".
        moss.refresh()
        assertTrue(settled().glassly)
    }
}
