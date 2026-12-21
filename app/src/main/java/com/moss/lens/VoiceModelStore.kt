// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import android.content.Context
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Per-model voice assets, downloaded on demand.
 *
 * Why this exists: the open-source build used to ship every model inside the APK (CAM++ alone is
 * 28 MB, SenseVoice is 240 MB). Anyone who only wants cloud transcription had no way to opt out,
 * and anyone who wanted offline recognition had to run a shell script. Each pack now has its own
 * button, its own file, and its own delete.
 *
 * Files land in `filesDir/voice-models/`. sherpa-onnx accepts an absolute path wherever it also
 * accepts an asset path, so loaders resolve through [path] and keep working either way.
 *
 * VAD and GTCRN stay bundled in the APK: every recognition path needs VAD, so making it optional
 * would only produce a broken install. They are listed in the UI as 内置 and cannot be deleted.
 */
internal object VoiceModelStore {
    private const val TAG = "Moss"
    const val DIR = "voice-models"

    data class Asset(val name: String, val urls: List<String>, val bytes: Long = 0L)

    data class Pack(
        val id: String,
        val label: String,
        val detail: String,
        val assets: List<Asset>,
        /** true: shipped in the APK and cannot be deleted. */
        val bundled: Boolean = false,
    ) {
        val approxBytes: Long get() = assets.sumOf { it.bytes }
    }

    private fun hf(repo: String, file: String) = listOf(
        "https://huggingface.co/$repo/resolve/main/$file",
        "https://hf-mirror.com/$repo/resolve/main/$file",
    )

    private const val SENSE_VOICE = "csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17"

    val PACKS: List<Pack> = listOf(
        Pack(
            id = "asr",
            label = "语音识别 · SenseVoice",
            detail = "断网转写的核心；中英日韩粤，int8 量化",
            assets = listOf(
                Asset("model.int8.onnx", hf(SENSE_VOICE, "model.int8.onnx"), 239_233_841L),
                Asset("tokens.txt", hf(SENSE_VOICE, "tokens.txt"), 315_894L),
            ),
        ),
        Pack(
            id = "speaker",
            label = "说话人 · CAM++",
            detail = "认人、区分谁在说话；会议纪要里的“张三/未知”靠它",
            assets = listOf(
                Asset(
                    "campplus-zh-16k.onnx",
                    hf("csukuangfj/speaker-embedding-models", "3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx"),
                    28_281_139L,
                ),
            ),
        ),
        Pack(
            id = "diarize",
            label = "分段 · pyannote 3.0",
            detail = "把一段录音切成“谁说了哪几句”，需同时装 CAM++",
            assets = listOf(
                Asset(
                    "segmentation.onnx",
                    hf("csukuangfj/sherpa-onnx-pyannote-segmentation-3-0", "model.onnx"),
                    5_992_913L,
                ),
            ),
        ),
        Pack(
            id = "vad",
            label = "人声检测 · Silero VAD",
            detail = "切句用，随机附带的保底组件",
            assets = listOf(Asset("silero-vad.onnx", emptyList(), 643_854L)),
            bundled = true,
        ),
        Pack(
            id = "denoise",
            label = "降噪 · GTCRN",
            detail = "地铁、车里这类噪声下的增强，缺了就走原始音频",
            assets = listOf(Asset("gtcrn_simple.onnx", emptyList(), 535_638L)),
            bundled = true,
        ),
    )

    fun dir(context: Context): File = File(context.filesDir, DIR).apply { mkdirs() }

    fun file(context: Context, name: String): File = File(dir(context), name)

    /** Downloaded copies win; anything not downloaded falls back to the copy packed into the APK. */
    fun path(context: Context, name: String): String {
        val local = file(context, name)
        return if (local.isFile && local.length() > 0) local.absolutePath else "$DIR/$name"
    }

    /** Where a model really comes from. Loaders must pick the matching AssetManager, see SherpaEngines. */
    enum class Origin { FILE, ASSET, MISSING }

    /**
     * A local file only counts as usable when its size is in the right ballpark. The manifest
     * sizes are estimates (tokens.txt ships at 315,894 B against a listed 300,000), so the check
     * is aimed at catching truncation and mismatched files, not at matching bytes exactly:
     * a short file rides the asset path or is reported missing instead of reaching sherpa-onnx,
     * which treats an unreadable model as fatal and kills the process from native code.
     */
    internal fun resolveOrigin(length: Long, expected: Long, assetExists: Boolean): Origin {
        val usable = length > 0 && (
            expected <= 0 || (length >= expected * 95 / 100 && length <= expected * 130 / 100)
            )
        return when {
            usable -> Origin.FILE
            assetExists -> Origin.ASSET
            else -> Origin.MISSING
        }
    }

    fun origin(context: Context, name: String): Origin {
        val local = file(context, name)
        val length = if (local.isFile) local.length() else 0L
        val expected = PACKS.asSequence().flatMap { it.assets.asSequence() }
            .firstOrNull { it.name == name }?.bytes ?: 0L
        val resolved = resolveOrigin(length, expected, assetExists(context, name))
        if (length > 0 && resolved != Origin.FILE) {
            Log.w(TAG, "模型 $name 大小异常（$length / $expected），本次不走本地副本")
        }
        return resolved
    }

    fun available(context: Context, name: String): Boolean = origin(context, name) != Origin.MISSING

    private fun assetExists(context: Context, name: String): Boolean = runCatching {
        context.assets.open("$DIR/$name").use { true }
    }.getOrDefault(false)

    fun installed(context: Context, pack: Pack): Boolean =
        pack.assets.all { available(context, it.name) }

    fun localBytes(context: Context, pack: Pack): Long =
        pack.assets.sumOf { file(context, it.name).takeIf(File::isFile)?.length() ?: 0L }

    fun onDisk(context: Context, pack: Pack): Boolean =
        pack.assets.any { file(context, it.name).isFile }

    /** Removes the downloaded copies only; bundled assets cannot be removed from an installed APK. */
    fun delete(context: Context, pack: Pack): Boolean =
        pack.assets.all { file(context, it.name).delete() || !it.let { f -> file(context, f.name).isFile } }

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            // 8s: huggingface.co is unreachable on some networks, and we want to fall through to
            // the mirror quickly instead of leaving the user staring at 0% for half a minute
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Downloads every asset of [pack]; each file falls back to the next mirror when a host is
     * unreachable (huggingface.co is blocked on some networks, hf-mirror.com is not).
     * [progress] receives (packBytesDone, packBytesTotal). Blocking: call from a worker thread.
     */
    fun download(context: Context, pack: Pack, progress: (Long, Long) -> Unit): Result<Unit> {
        val total = pack.assets.sumOf { it.bytes }
        var done = 0L
        for (asset in pack.assets) {
            val target = file(context, asset.name)
            if (target.isFile && target.length() > 0) { done += target.length(); progress(done, total); continue }
            val part = File(target.parentFile, "${asset.name}.part")
            var lastError: Throwable? = null
            var ok = false
            for (url in asset.urls) {
                try {
                    val request = Request.Builder().url(url).build()
                    client.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) error("HTTP ${response.code} $url")
                        val body = response.body ?: error("空响应 $url")
                        val length = body.contentLength()
                        part.delete()
                        part.outputStream().use { out ->
                            body.byteStream().use { input ->
                                val buffer = ByteArray(256 * 1024)
                                var read: Int
                                var written = 0L
                                while (input.read(buffer).also { read = it } > 0) {
                                    out.write(buffer, 0, read)
                                    written += read
                                    progress(done + written, if (total > 0) total else length)
                                }
                            }
                        }
                    }
                    if (part.length() <= 0) error("下载到空文件 $url")
                    if (!part.renameTo(target)) error("无法写入 ${target.name}")
                    done += target.length()
                    progress(done, total)
                    ok = true
                    break
                } catch (error: Throwable) {
                    lastError = error
                    part.delete()
                    Log.w(TAG, "模型下载失败 ${asset.name} @ $url：${error.message}")
                }
            }
            if (!ok) return Result.failure(lastError ?: IllegalStateException("没有可用的下载地址"))
        }
        return Result.success(Unit)
    }

    fun sizeText(bytes: Long): String = when {
        bytes >= 1_000_000_000 -> String.format("%.1f GB", bytes / 1_000_000_000.0)
        bytes >= 1_000_000 -> String.format("%.0f MB", bytes / 1_000_000.0)
        else -> String.format("%.0f KB", bytes / 1000.0)
    }
}