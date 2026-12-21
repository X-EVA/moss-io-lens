// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserGtcrnModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserModelConfig
import com.k2fsa.sherpa.onnx.OnlineSpeechDenoiser
import com.k2fsa.sherpa.onnx.OnlineSpeechDenoiserConfig
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Stateful 16 kHz speech denoiser using the same sherpa-onnx runtime as LocalAsr.
 * The GTCRN model is ~0.5 MB and runs on CPU; if it is unavailable this class
 * degrades to a pass-through so the ASR path keeps working unchanged.
 */
internal class SpeechDenoiser(context: Context, private val model: String = MODEL) {
    private var engine: OnlineSpeechDenoiser? = null
    @Volatile private var broken = false

    init {
        if (!EmulatorDetect.isEmulator) {
            try {
                val resolved = when {
                    model.startsWith("/") -> model
                    else -> VoiceModelStore.path(context.applicationContext, model)
                }
                // Absolute paths need a null asset manager; see SpeakerEngine.assetsFor.
                val assets = if (resolved.startsWith("/")) null else context.applicationContext.assets
                engine = OnlineSpeechDenoiser(assets,
                    OnlineSpeechDenoiserConfig(model = OfflineSpeechDenoiserModelConfig(
                        gtcrn = OfflineSpeechDenoiserGtcrnModelConfig(model = resolved),
                        numThreads = 1, provider = "cpu")))
                if (announced.compareAndSet(false, true)) Log.i("Moss", "GTCRN 降噪已启用 model=$resolved")
            } catch (error: Throwable) {
                broken = true
                Log.w("Moss", "GTCRN 降噪不可用，使用原始音频：${error.message}")
            }
        } else broken = true
    }

    @Synchronized fun process(samples: FloatArray): FloatArray {
        val active = engine ?: return samples
        if (samples.isEmpty()) return samples
        return try {
            active.run(samples, SAMPLE_RATE).samples
        } catch (error: Throwable) {
            broken = true
            engine = null
            Log.w("Moss", "GTCRN 降噪运行失败，回退原始音频：${error.message}")
            samples
        }
    }

    @Synchronized fun flush(): FloatArray {
        val active = engine ?: return FloatArray(0)
        return try {
            active.flush().samples
        } catch (error: Throwable) {
            broken = true
            engine = null
            Log.w("Moss", "GTCRN 降噪收尾失败：${error.message}")
            FloatArray(0)
        }
    }

    @Synchronized fun release() {
        try { engine?.release() } catch (_: Throwable) {}
        engine = null
    }

    companion object {
        const val MODEL = "gtcrn_simple.onnx"
        private const val SAMPLE_RATE = 16000
        private val announced = AtomicBoolean(false)
    }
}