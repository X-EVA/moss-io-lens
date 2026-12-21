// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Offline path for wake audio: Silero VAD cuts utterances, SenseVoice int8 decodes them
 * locally. No cloud key and no network, so the glasses round still answers when the
 * DashScope ASR key is not configured.
 */
internal class LocalAsr(
    private val context: Context,
    config: JSONObject,
    private val sentence: (String, Long, Long, String, List<SpeechWord>) -> Unit,
    private val failed: (String) -> Unit,
    private val completed: () -> Unit,
    private val partial: (String) -> Unit = {},
) {
    private val dir = folder(context, config)
    private val model = File(dir, "model.int8.onnx")
    private val tokens = File(dir, "tokens.txt")
    private val nativeOff = EmulatorDetect.isEmulator
    private val vadModelPath = VoiceModelStore.path(context.applicationContext, "silero-vad.onnx")
    private val vad by lazy { Vad(if (vadModelPath.startsWith("/")) null else context.assets, VadModelConfig(
        // 0.35/0.2 会把 0.2 秒的气口、咳嗽切成一段独立语音，出来就是"嗯""The."这类幻觉片段。
        // 抬到 0.5/0.3：短于 0.3 秒的 burst 不算语音，静音 0.5 秒才断句。
        sileroVadModelConfig = SileroVadModelConfig(vadModelPath,
            minSilenceDuration = 0.5f, minSpeechDuration = 0.3f, maxSpeechDuration = 10f),
        sampleRate = 16000, numThreads = 1)) }
    private val worker = Executors.newSingleThreadExecutor()
    private val window = FloatArray(512)
    private var windowSize = 0
    private var recognizer: OfflineRecognizer? = null
    private val streamDir = File(dir, "stream")
    private val onlineLock = Any()
    private var online: OnlineRecognizer? = null
    private var onlineStream: OnlineStream? = null
    private var partialPending = false
    private var partialAt = 0L
    private var partialText = ""
    private var ended = false
    private var finishing = false
    private var queued = 0

    @Synchronized fun start() {
        if (nativeOff) {
            ended = true
            failed("模拟器无 x86_64 语音原生库，本轮跳过离线识别（真机与眼镜不受影响）")
            return
        }
        if (!model.isFile || !tokens.isFile) {
            ended = true
            failed("离线识别模型未就绪：请把 model.int8.onnx 与 tokens.txt 放到 $dir")
            return
        }
        worker.execute { ensureRecognizer(); ensureOnline() }
        android.util.Log.i("Moss", "本地识别启动 dir=$dir model=${model.length() / 1024 / 1024}MB")
    }

    @Synchronized fun canAcceptAudio() = !ended && !finishing

    @Synchronized fun append(samples: FloatArray) {
        if (nativeOff || ended || finishing) return
        var index = 0
        while (index < samples.size) {
            val take = minOf(512 - windowSize, samples.size - index)
            samples.copyInto(window, windowSize, index, index + take)
            windowSize += take; index += take
            if (windowSize < 512) continue
            val chunk = window.copyOf(512); windowSize = 0
            vad.acceptWaveform(chunk)
            feedOnline(chunk)
            drain()
        }
    }

    @Synchronized fun finish() {
        if (nativeOff || ended || finishing) return
        finishing = true
        if (windowSize > 0) {
            val chunk = FloatArray(512).also { window.copyInto(it, endIndex = windowSize) }
            windowSize = 0; vad.acceptWaveform(chunk)
        }
        vad.flush(); drain()
        // 这里没有任何一段解码结束，只是看一眼「是不是已经没有在解码的了」。
        // 以前这里也减一次计数：flush 刚排进去的最后一段还没解码，计数就归零、本轮被标成结束，
        // 解出来的文字随后被 !ended 挡掉 —— 停止收音时还在解码的那一句（常常是唯一一句）就丢了。
        finished(decoded = false)
    }

    @Synchronized fun cancel() {
        if (ended) return
        ended = true; queued = 0
        worker.execute { release() }
    }

    private fun drain() {
        if (nativeOff) return
        while (!vad.empty()) {
            val speech = vad.front()
            val audio = speech.samples
            val begin = speech.start * 1000 / 16000
            val end = begin + audio.size * 1000L / 16000
            vad.pop()
            if (audio.size < 3_200) continue
            queued++
            worker.execute {
                try {
                    val text = decode(audio)
                    android.util.Log.i("Moss", "本地识别 ${begin}~${end}ms 音频${audio.size}点 → 「$text」")
                    if (text.isNotBlank() && !ended) sentence(text, begin, end, "local-" + UUID.randomUUID(), emptyList())
                } catch (error: Exception) {
                    if (!ended) failed("离线识别失败：${error.message}")
                } finally { finished() }
            }
        }
    }

    /** [decoded]：一段解码刚结束（成功或失败）。本轮在「不再进音频」且「没有在解码的段」时才算完。 */
    private fun finished(decoded: Boolean = true) {
        val done = synchronized(this) {
            if (decoded) queued--
            finishing && queued <= 0 && !ended
        }
        if (done) { ended = true; completed() }
    }

    /** Live captions: prefer streaming Paraformer (higher zh accuracy) if installed; else zipformer. */
    private fun ensureOnline(): Boolean = synchronized(onlineLock) {
        if (onlineStream != null) return true
        val paraformerDir = File(streamDir, "paraformer")
        val paraEncoder = File(paraformerDir, "encoder.int8.onnx")
        val paraDecoder = File(paraformerDir, "decoder.int8.onnx")
        val paraTokens = File(paraformerDir, "tokens.txt")
        val useParaformer = paraEncoder.isFile && paraDecoder.isFile && paraTokens.isFile
        val encoder = File(streamDir, "encoder.int8.onnx"); val decoder = File(streamDir, "decoder.int8.onnx")
        val joiner = File(streamDir, "joiner.int8.onnx"); val tokens = File(streamDir, "tokens.txt")
        if (!useParaformer && (!encoder.isFile || !decoder.isFile || !joiner.isFile || !tokens.isFile)) return false
        try {
            val modelConfig = if (useParaformer) {
                OnlineModelConfig(
                    paraformer = OnlineParaformerModelConfig(paraEncoder.absolutePath, paraDecoder.absolutePath),
                    tokens = paraTokens.absolutePath, numThreads = 2, provider = "cpu", modelType = "paraformer")
            } else {
                OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(encoder.absolutePath, decoder.absolutePath, joiner.absolutePath),
                    tokens = tokens.absolutePath, numThreads = 2, provider = "cpu", modelType = "zipformer")
            }
            val engine = OnlineRecognizer(null as android.content.res.AssetManager?, OnlineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                modelConfig = modelConfig,
                decodingMethod = "greedy_search", enableEndpoint = true))
            online = engine; onlineStream = engine.createStream("")
            val label = if (useParaformer) "Paraformer" else "Zipformer"
            val sizeMb = (if (useParaformer) paraEncoder.length() + paraDecoder.length() else encoder.length() + decoder.length() + joiner.length()) / 1024 / 1024
            android.util.Log.i("Moss", "流式字幕已加载 $label ${sizeMb}MB")
            true
        } catch (error: Exception) {
            android.util.Log.i("Moss", "流式字幕加载失败 ${error.message}"); false
        }
    }

    private fun feedOnline(chunk: FloatArray) {
        val stream = onlineStream ?: return
        synchronized(onlineLock) { runCatching { stream.acceptWaveform(chunk, 16000) } }
        val now = System.currentTimeMillis()
        if (partialPending || now - partialAt < 250) return
        partialAt = now; partialPending = true
        worker.execute {
            try {
                val text = synchronized(onlineLock) {
                    val engine = online; val st = onlineStream
                    if (engine == null || st == null) "" else {
                        while (engine.isReady(st)) engine.decode(st)
                        val result = engine.getResult(st).text.trim()
                        if (engine.isEndpoint(st)) { engine.reset(st); partialText = "" }
                        result
                    }
                }
                if (text.isNotEmpty() && text != partialText && !ended) { partialText = text; partial(text) }
            } catch (_: Exception) {} finally { partialPending = false }
        }
    }

    private fun ensureRecognizer(): OfflineRecognizer? = recognizer ?: try {
        // Absolute paths need a null asset manager, otherwise native code tries the asset
        // manager first and aborts the process when tokens.txt is missing from assets.
        OfflineRecognizer(null as android.content.res.AssetManager?, OfflineRecognizerConfig(
            modelConfig = OfflineModelConfig(
                senseVoice = OfflineSenseVoiceModelConfig(model = model.absolutePath, language = "auto",
                    useInverseTextNormalization = true),
                tokens = tokens.absolutePath, numThreads = 2, provider = "cpu"),
            decodingMethod = "greedy_search")).also { recognizer = it; android.util.Log.i("Moss", "离线模型已加载") }
    } catch (error: Exception) {
        if (!ended) failed("离线识别模型加载失败：${error.message}")
        null
    }

    private fun decode(audio: FloatArray): String {
        val engine = ensureRecognizer() ?: return ""
        val stream = engine.createStream()
        return try {
            stream.acceptWaveform(audio, 16000)
            engine.decode(stream)
            engine.getResult(stream).text.trim()
        } finally { stream.release() }
    }

    private fun release() {
        synchronized(onlineLock) {
            try { onlineStream?.release() } catch (_: Exception) {}
            onlineStream = null
            try { online?.release() } catch (_: Exception) {}
            online = null
        }
        try { recognizer?.release() } catch (_: Exception) {}
        recognizer = null
        if (!nativeOff) try { vad.release() } catch (_: Exception) {}
        worker.shutdown()
    }

    companion object {
        /** Folders that may hold model.int8.onnx and tokens.txt, most specific first. */
        fun candidates(context: Context, config: JSONObject): List<File> {
            val list = mutableListOf<File>()
            config.optString("localModelDir").takeIf { it.isNotBlank() }?.let { list += File(it) }
            context.getExternalFilesDir(null)?.let { list += File(it, "voice-models") }
            list += File(context.filesDir, "voice-models")
            return list
        }

        private fun holds(dir: File) = File(dir, "model.int8.onnx").isFile && File(dir, "tokens.txt").isFile

        /** Absolute folder holding the offline model, preferring one that is actually readable. */
        fun folder(context: Context, config: JSONObject): String {
            val all = candidates(context, config)
            return (all.firstOrNull { holds(it) } ?: all.first()).absolutePath
        }

        /** True when the offline model is on disk, so live audio needs no cloud key. */
        fun ready(context: Context, config: JSONObject) = candidates(context, config).any { holds(it) }
    }
}