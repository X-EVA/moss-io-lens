// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Guards the rule that keeps a downloaded voice pack from killing the process.
 *
 * sherpa-onnx reads a model through the AssetManager it is handed: null means the filesystem,
 * non-null means the APK. Passing a non-null AssetManager with an absolute path is fatal in
 * native code, so a model may only be reported as FILE when the local copy is complete; anything
 * shorter is treated as absent (or delegated to the bundled copy) instead of being handed over.
 */
class VoiceModelOriginTest {
    private val campplus = 28_281_139L

    @Test fun `complete download is used from the filesystem`() {
        assertEquals(VoiceModelStore.Origin.FILE,
            VoiceModelStore.resolveOrigin(length = campplus, expected = campplus, assetExists = false))
    }

    @Test fun `manifest estimate that is off by five percent still counts`() {
        // tokens.txt ships at 315,894 B against a listed 300,000 B.
        assertEquals(VoiceModelStore.Origin.FILE,
            VoiceModelStore.resolveOrigin(length = 315_894L, expected = 300_000L, assetExists = false))
    }

    @Test fun `half downloaded file is reported missing instead of reaching native`() {
        assertEquals(VoiceModelStore.Origin.MISSING,
            VoiceModelStore.resolveOrigin(length = campplus / 2, expected = campplus, assetExists = false))
    }

    @Test fun `half downloaded file falls back to the bundled copy`() {
        assertEquals(VoiceModelStore.Origin.ASSET,
            VoiceModelStore.resolveOrigin(length = campplus / 2, expected = campplus, assetExists = true))
    }

    @Test fun `zero length file never counts as a download`() {
        assertEquals(VoiceModelStore.Origin.MISSING,
            VoiceModelStore.resolveOrigin(length = 0L, expected = campplus, assetExists = false))
    }

    @Test fun `strictly larger file is rejected too`() {
        assertEquals(VoiceModelStore.Origin.MISSING,
            VoiceModelStore.resolveOrigin(length = campplus * 2, expected = campplus, assetExists = false))
    }

    @Test fun `unknown manifest size accepts any non empty file`() {
        assertEquals(VoiceModelStore.Origin.FILE,
            VoiceModelStore.resolveOrigin(length = 1_234L, expected = 0L, assetExists = false))
    }

    @Test fun `bundled only model resolves to assets`() {
        assertEquals(VoiceModelStore.Origin.ASSET,
            VoiceModelStore.resolveOrigin(length = 0L, expected = 643_854L, assetExists = true))
    }

    @Test fun `nothing anywhere is missing`() {
        assertEquals(VoiceModelStore.Origin.MISSING,
            VoiceModelStore.resolveOrigin(length = 0L, expected = 0L, assetExists = false))
    }
}
