package com.openrayneo.android.local

/**
 * 显示仲裁器（纯 Kotlin，无 Android 依赖，可在 JVM 上单测）。
 *
 * 面板 540×220，切三区：
 *   ticker  y 0..34   一行 18sp，通知条
 *   main    y 34..220 主显示区，同一时刻只给一个插件
 *   overlay 整屏，临时（语音回答 / 断连提示 / 确认卡）
 *
 * 产品规则（已和用户确认）：
 *   1. 歌词永远不占主区，只以一行挂 ticker；
 *   2. 导航在场 → 歌词整条遮蔽（不是降级成 ticker）；
 *   3. 语音在听 / 助手在播报 → 歌词同样遮蔽；
 *   4. 被挤出 main 的插件按 fallback 降级或隐藏；
 *   5. overlay 到期即撤；确认类 overlay 不过期，等用户按。
 */
enum class Region { TICKER, MAIN, OVERLAY }
enum class Claim { MAIN, TICKER, OVERLAY, NONE }
enum class Fallback { TICKER, HIDE }

data class PluginDef(
    val id: String,
    val priority: Int,
    val claim: Claim,
    val fallback: Fallback,
    val kind: String = "display",
    val enabledByDefault: Boolean = true,
)

/** 一帧的渲染指令：谁占主区、通知条排队、谁被隐藏。 */
data class Frame(
    val main: String?,
    val tickerQueue: List<String>,
    val tickerIndex: Int,
    val overlay: String?,
    val hidden: List<String>,
) {
    val ticker: String? get() = tickerQueue.getOrNull(tickerIndex)
}

class DisplayArbiter(
    plugins: List<PluginDef>,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    companion object {
        const val TICKER_HOLD_MS = 6_000L
        const val TICKER_MAX = 5
        const val STALE_MS = 6_000L
        const val LYRICS = "lyrics"
        const val NAV = "nav"
    }

    private val defs: Map<String, PluginDef> = plugins.associateBy { it.id }
    private val expiry = HashMap<String, Long>()
    private val confirmPinned = HashSet<String>()
    private var voiceActive = false
    private var tickerSince = 0L
    private var lastQueue: List<String> = emptyList()

    fun activate(id: String, ttlMs: Long = 0L) {
        if (defs[id] == null) return
        expiry[id] = if (ttlMs > 0) clock() + ttlMs else 0L
        if (id == "assistant" && ttlMs <= 0) confirmPinned.add(id)
    }

    /** 确认卡：不过期，等用户按。 */
    fun activateConfirm(id: String = "assistant") {
        confirmPinned.add(id)
        expiry[id] = 0L
    }

    fun deactivate(id: String) {
        expiry.remove(id)
        confirmPinned.remove(id)
    }

    fun isActive(id: String): Boolean {
        val e = expiry[id] ?: return false
        return e == 0L || e > clock()
    }

    fun setVoiceActive(on: Boolean) { voiceActive = on }
    fun isVoiceActive(): Boolean = voiceActive

    fun sweepStale() {
        val now = clock()
        expiry.entries.removeAll { it.value != 0L && it.value <= now }
    }

    fun frame(): Frame {
        sweepStale()
        val active = defs.keys.filter { isActive(it) }
        val navOn = NAV in active

        val main = active.map { defs.getValue(it) }
            .filter { it.claim == Claim.MAIN }
            .maxByOrNull { it.priority }?.id

        val ticker = ArrayList<String>()
        val overlay = ArrayList<String>()
        val hidden = ArrayList<String>()
        for (id in active) {
            if (id == main) continue
            val def = defs.getValue(id)
            if (id == LYRICS) {
                if (navOn || voiceActive) hidden += id else ticker += id
                continue
            }
            when (def.claim) {
                Claim.OVERLAY -> overlay += id
                Claim.TICKER -> ticker += id
                Claim.MAIN -> if (def.fallback == Fallback.TICKER) ticker += id else hidden += id
                Claim.NONE -> {}
            }
        }
        ticker.sortWith(compareByDescending<String> { defs.getValue(it).priority })

        val queue = ticker.take(TICKER_MAX)
        if (queue != lastQueue) {
            lastQueue = queue
            tickerSince = clock()
        }
        val idx = if (queue.isEmpty()) 0
        else (((clock() - tickerSince) / TICKER_HOLD_MS).toInt()) % queue.size

        return Frame(
            main = main,
            tickerQueue = queue,
            tickerIndex = idx,
            overlay = overlay.maxByOrNull { defs.getValue(it).priority },
            hidden = hidden,
        )
    }

    fun snapshot(): Map<String, Long> = HashMap(expiry)
}