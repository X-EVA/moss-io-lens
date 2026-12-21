// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import com.moss.lens.glassly.GlasslyLink
import com.moss.lens.glassly.GlasslyWire
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The session life cycle of [GlasslyLink] against a peer that answers like the firmware's
 * link.c: QUERY → IDENT, PAGE_OPEN / PAGE_CLOSE → PAGE.
 *
 * The controller keeps one link for the life of the service and ends a session with
 * [GlasslyLink.close] every time the mirror is switched off, so a closed link has to serve
 * the next session. Before this was fixed the second `start` of the mirror, and the firmware
 * page's Glassly probe after any `stop`, failed with "链路已关闭" until the process restarted.
 */
class GlasslyLinkTest {
    private class Glasses : GlasslyLink.Transport {
        lateinit var link: GlasslyLink
        val controls = mutableListOf<Int>()
        private var sequence = 0

        override fun send(payload: ByteArray, rewrite: ((ByteArray, Int) -> ByteArray)?, completion: (Result<Int>) -> Unit) {
            val number = sequence++ and 0xffff
            val body = rewrite?.invoke(payload, number) ?: payload
            completion(Result.success(number))
            if (body[0].toInt() and GlasslyWire.OPT_CONTROL == 0) return
            controls += body[2].toInt()
            when (body[2].toInt()) {
                GlasslyWire.CTRL_QUERY -> link.onFrame(ident())
                GlasslyWire.CTRL_PAGE_OPEN -> link.onFrame(byteArrayOf(GlasslyWire.RPL_PAGE.toByte(), 1, 0))
                GlasslyWire.CTRL_PAGE_CLOSE -> link.onFrame(byteArrayOf(GlasslyWire.RPL_PAGE.toByte(), 0, 4))
            }
        }

        /** `[11][ver][w][h][maxChunk][storeKiB][revision][flags]"GLASSLYCFW-IO/111"[00][lineHeight]`. */
        private fun ident(): ByteArray {
            fun le16(value: Int) = byteArrayOf((value and 0xff).toByte(), (value ushr 8).toByte())
            return byteArrayOf(GlasslyWire.RPL_IDENT.toByte(), 16) + le16(540) + le16(220) + le16(240) +
                le16(256) + le16(111) + byteArrayOf(0xff.toByte()) + "GLASSLYCFW-IO/111".toByteArray() + byteArrayOf(0, 22)
        }
    }

    private fun link(glasses: Glasses) = GlasslyLink(glasses) {}.also { glasses.link = it }

    @Test fun aSessionOpensAndClosesAPage() {
        val glasses = Glasses()
        val link = link(glasses)
        assertEquals("GLASSLYCFW-IO/111", link.query()?.name)
        link.openPage()
        assertTrue(link.pageOpen)
        link.closePage()
        assertFalse(link.pageOpen)
        assertEquals(listOf(GlasslyWire.CTRL_QUERY, GlasslyWire.CTRL_PAGE_OPEN, GlasslyWire.CTRL_PAGE_CLOSE), glasses.controls)
    }

    @Test fun aClosedLinkServesTheNextSession() {
        val glasses = Glasses()
        val link = link(glasses)
        assertNotNull(link.query())
        link.openPage()
        link.closePage()
        link.close()

        // The mirror is switched on again, or the firmware page asks which firmware runs.
        val again = link.query()
        assertEquals(111, again?.revision)
        link.openPage()
        assertTrue(link.pageOpen)
    }

    @Test fun closingASessionForgetsWhatTheLastGlassesSaid() {
        val glasses = Glasses()
        val link = link(glasses)
        assertNotNull(link.query())
        link.openPage()
        link.close()
        // Nothing of the old session may be taken for the state of the next one: the glasses
        // may have been reflashed or swapped in between.
        assertNull(link.ident)
        assertFalse(link.pageOpen)
    }
}
