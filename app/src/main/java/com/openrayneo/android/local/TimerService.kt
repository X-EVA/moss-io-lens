package com.openrayneo.android.local

import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * 平台唯一计时服务（Moss 自制工具模块 · 规划 v1.2 §7.3）。
 *
 * 为什么是单例：健身组间休息、番茄钟、喝水提醒、打卡倒计时都要计时，各自实现会出现
 * 多份真相源、并发抢资源、到点行为不一致。这里做唯一实现，模块经 action、平台 UI 直调、
 * 手机 Agent 经 executeTool 三条入口共享它——三条入口、一个真相源。
 *
 * 一期语义：仅前台会话内计时，notifyOnComplete 恒 false，不做 timer.pause；
 * 切后台 pauseAll 冻结 remainingMs 不清零，回前台 resumeAll 基于剩余继续；进程死作废。
 * 不持久化（预留 TimerSnapshotStore 接口给二期后台计时切换点）。
 *
 * 命名：全限定 id = moduleId.timerId，模块 DSL 写局部 timerId、运行时由门面注入 moduleId。
 * sys.* / platform.* 保留给平台自身，模块使用即拒绝（防伪造全局计时）。
 */
object TimerService {

    private const val TAG = "VoiceDiag"

    /** 日志出口：testMode 下跳过 android.util.Log（JVM 单测无 mock）。 */
    private fun diag(msg: String) { if (!testMode) Log.i(TAG, msg) }
    private const val TICK_MS = 250L
    private val LOCAL_ID = Regex("[a-z0-9][a-z0-9_-]{0,63}")
    const val MAX_CONCURRENT = 8
    const val MAX_DURATION_SEC = 7200L // 2 小时

    /** 计时实例状态。 */
    enum class Status { RUNNING, PAUSED, COMPLETED, CANCELLED }

    data class TimerSnapshot(
        val qualifiedId: String,
        val ownerModuleId: String,
        val label: String,
        val durationMs: Long,
        val remainingMs: Long,
        val status: Status,
        val source: String,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("qualifiedId", qualifiedId)
            .put("ownerModuleId", ownerModuleId)
            .put("label", label)
            .put("durationMs", durationMs)
            .put("remainingMs", remainingMs)
            .put("status", status.name)
            .put("source", source)
    }

    private data class Entry(
        val qualifiedId: String,
        val ownerModuleId: String,
        val label: String,
        val durationMs: Long,
        var remainingMs: Long,
        var status: Status,
        val source: String,
        var startedAt: Long,
        var tickAt: Long,
    ) {
        fun snapshot() = TimerSnapshot(qualifiedId, ownerModuleId, label, durationMs, remainingMs, status, source)
    }

    /** 稳定错误码（与规划 §6.4 错误码命名空间分离：这些是运行期 code，不回喂模型）。 */
    enum class Err {
        TIMER_ID_INVALID, TIMER_DURATION_INVALID, TIMER_LIMIT_EXCEEDED, TIMER_ALREADY_RUNNING,
        TIMER_NOT_FOUND, TIMER_OWNER_MISMATCH, TIMER_RESERVERD_PREFIX,
    }

    // 单线程串行化：所有状态变更走 main looper，避免并发竞态。
    // 单测无 Android Looper 时用 testMode 关闭 handler 与 ticker（状态机逻辑仍可测）。
    @Volatile private var testMode = false
    private val main: Handler? by lazy { if (testMode) null else Handler(Looper.getMainLooper()) }
    private val registry = LinkedHashMap<String, Entry>()
    private val _done = MutableSharedFlow<TimerSnapshot>(extraBufferCapacity = 16)
    val doneEvents: SharedFlow<TimerSnapshot> = _done.asSharedFlow()

    // 进程级快照，供 UI collect（按 qualifiedId 索引）。
    private val _snapshots = MutableStateFlow<List<TimerSnapshot>>(emptyList())
    val snapshots: StateFlow<List<TimerSnapshot>> = _snapshots.asStateFlow()

    private val ticker = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            val changed = mutableListOf<TimerSnapshot>()
            synchronized(registry) {
                val it = registry.values.iterator()
                while (it.hasNext()) {
                    val e = it.next()
                    if (e.status != Status.RUNNING) continue
                    val delta = now - e.tickAt
                    e.tickAt = now
                    e.remainingMs = (e.remainingMs - delta).coerceAtLeast(0)
                    if (e.remainingMs <= 0) {
                        e.status = Status.COMPLETED
                        changed += e.snapshot()
                        diag("TIMER done id=${e.qualifiedId} label=${e.label}")
                        it.remove()
                    }
                }
                _snapshots.value = registry.values.map { it.snapshot() }; refreshMirrors()
            }
            changed.forEach { _done.tryEmit(it) }
            main?.postDelayed(this, TICK_MS)
        }
    }
    private var ticking = false

    private fun qualify(moduleId: String, timerId: String): String = "$moduleId.$timerId"

    private fun validate(moduleId: String, timerId: String, seconds: Long): Err? = when {
        timerId.isBlank() || !LOCAL_ID.matches(timerId) -> Err.TIMER_ID_INVALID
        moduleId.isBlank() || !LOCAL_ID.matches(moduleId) -> Err.TIMER_ID_INVALID
        timerId.startsWith("sys.") || timerId.startsWith("platform.") -> Err.TIMER_RESERVERD_PREFIX
        seconds <= 0 || seconds > MAX_DURATION_SEC -> Err.TIMER_DURATION_INVALID
        else -> null
    }

    /** 启动计时。重复 start 幂等：running 忽略并返回快照；completed/cancelled 重建。 */
    fun start(moduleId: String, timerId: String, seconds: Long, label: String, source: String = "module"): Result<TimerSnapshot> {
        validate(moduleId, timerId, seconds)?.let { return Result.failure(IllegalArgumentException(it.name)) }
        val qid = qualify(moduleId, timerId)
        synchronized(registry) {
            registry[qid]?.let { existing ->
                if (existing.status == Status.RUNNING) return Result.success(existing.snapshot())
            }
            if (registry.size >= MAX_CONCURRENT && !registry.containsKey(qid))
                return Result.failure(IllegalArgumentException(Err.TIMER_LIMIT_EXCEEDED.name))
            val now = System.currentTimeMillis()
            val e = Entry(
                qualifiedId = qid, ownerModuleId = moduleId, label = label,
                durationMs = seconds * 1000L, remainingMs = seconds * 1000L,
                status = Status.RUNNING, source = source, startedAt = now, tickAt = now,
            )
            registry[qid] = e
            _snapshots.value = registry.values.map { it.snapshot() }; refreshMirrors()
            diag("TIMER start id=$qid sec=$seconds label=$label source=$source")
        }
        ensureTicking()
        return query(moduleId, timerId)
    }

    /**
     * 停止计时。owner 校验：非 owner 不可 stop 他人计时。
     * @param ownerModuleId 计时实例的 owner（声明时传入的 moduleId）
     * @param timerId 局部 timerId
     * @param callerModuleId 调用方 moduleId，缺省等于 owner；不等则拒绝（防越权 stop）
     */
    fun stop(ownerModuleId: String, timerId: String, callerModuleId: String = ownerModuleId): Result<TimerSnapshot> {
        val qid = qualify(ownerModuleId, timerId)
        synchronized(registry) {
            val e = registry[qid] ?: return Result.failure(IllegalArgumentException(Err.TIMER_NOT_FOUND.name))
            if (e.ownerModuleId != callerModuleId)
                return Result.failure(IllegalArgumentException(Err.TIMER_OWNER_MISMATCH.name))
            e.status = Status.CANCELLED
            val snap = e.snapshot()
            registry.remove(qid)
            _snapshots.value = registry.values.map { it.snapshot() }; refreshMirrors()
            diag("TIMER stop id=$qid")
            return Result.success(snap)
        }
    }

    /** 查询单个或某模块全部；不存在的 id 返回 TIMER_NOT_FOUND。 */
    fun query(moduleId: String, timerId: String? = null): Result<TimerSnapshot> {
        val qid = timerId?.let { qualify(moduleId, it) }
        synchronized(registry) {
            val e = if (qid != null) registry[qid] else registry.values.firstOrNull { it.ownerModuleId == moduleId }
            return e?.let { Result.success(it.snapshot()) }
                ?: Result.failure(IllegalArgumentException(Err.TIMER_NOT_FOUND.name))
        }
    }

    /** 某模块全部计时快照（供 query 列模式）。 */
    fun queryAll(moduleId: String? = null): List<TimerSnapshot> = synchronized(registry) {
        registry.values.filter { moduleId == null || it.ownerModuleId == moduleId }.map { it.snapshot() }
    }

    /**
     * 按 owner 订阅（规划 v1.2 角标契约）：台前工具卡角标 / BottomSheet「进行中计时」卡
     * 用 Flow<List<TimerSnapshot>> live 订阅；原 subscribe(timerId) 需预知 id、query 是一次性快照，
     * 都无法直接支撑 live 角标。
     */
    fun observeByOwner(moduleId: String): StateFlow<List<TimerSnapshot>> {
        // 进程内快照流按 owner 过滤：UI collect 它驱动台前卡角标与 BottomSheet 进度卡。
        // 按 moduleId 复用同一 mirror，重复订阅不泄漏；到点事件走 doneEvents。
        val mirror = synchronized(ownerMirrors) {
            ownerMirrors.getOrPut(moduleId) { MutableStateFlow(queryAll(moduleId)) }
        }
        return mirror.asStateFlow()
    }

    private val ownerMirrors = mutableMapOf<String, MutableStateFlow<List<TimerSnapshot>>>()

    /** 内部状态变更后刷新所有 owner 镜像。 */
    private fun refreshMirrors() {
        ownerMirrors.forEach { (owner, mirror) -> mirror.value = queryAll(owner) }
    }

    /** 应用切后台：冻结剩余时间、状态转 PAUSED，不清零。 */
    @Synchronized
    fun pauseAll() {
        synchronized(registry) {
            registry.values.forEach { if (it.status == Status.RUNNING) it.status = Status.PAUSED }
            _snapshots.value = registry.values.map { it.snapshot() }; refreshMirrors()
        }
        diag("TIMER pauseAll n=${registry.size}")
    }

    /** 应用回前台：基于 remainingMs 继续，不重新计时。 */
    @Synchronized
    fun resumeAll() {
        val now = System.currentTimeMillis()
        synchronized(registry) {
            registry.values.forEach {
                if (it.status == Status.PAUSED) { it.status = Status.RUNNING; it.tickAt = now }
            }
            _snapshots.value = registry.values.map { it.snapshot() }; refreshMirrors()
        }
        ensureTicking()
        diag("TIMER resumeAll n=${registry.size}")
    }

    /** 模块删除/停用/回滚：按 owner 前缀清理其实例，不影响其他模块。 */
    @Synchronized
    fun cancelByOwner(moduleId: String): Int {
        var n = 0
        synchronized(registry) {
            val it = registry.values.iterator()
            while (it.hasNext()) {
                if (it.next().ownerModuleId == moduleId) { it.remove(); n++ }
            }
            _snapshots.value = registry.values.map { it.snapshot() }; refreshMirrors()
        }
        diag("TIMER cancelByOwner module=$moduleId n=$n")
        return n
    }

    private fun ensureTicking() {
        if (!ticking) { ticking = true; main?.postDelayed(ticker, TICK_MS) }
    }

    /** 测试辅助：开启测试模式（无 Android Looper 时不创建 Handler），仅单测用。 */
    internal fun enableTestMode() { testMode = true }

    /** 测试辅助：清空全部状态（仅单测用）。 */
    internal fun resetForTest() {
        enableTestMode()
        synchronized(registry) {
            registry.clear()
            _snapshots.value = emptyList(); refreshMirrors()
        }
    }

    /** 诊断 JSON（供 MCP/日志核对，不记用户输入原文）。 */
    fun diagnosticsJson(): JSONObject = synchronized(registry) {
        val arr = JSONArray()
        registry.values.forEach { arr.put(it.snapshot().toJson()) }
        JSONObject().put("active", registry.size).put("max", MAX_CONCURRENT).put("timers", arr)
    }
}
