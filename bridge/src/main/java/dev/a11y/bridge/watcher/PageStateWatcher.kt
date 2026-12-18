package dev.a11y.bridge.watcher

import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import dev.a11y.bridge.BridgeConfig
import dev.a11y.bridge.compat.RuntimeTuning
import dev.a11y.bridge.locator.LocateResult
import dev.a11y.bridge.locator.NodeLocator
import dev.a11y.bridge.model.PageEvent
import dev.a11y.bridge.model.PageSnapshot
import dev.a11y.bridge.model.Selector
import dev.a11y.bridge.tree.NodeTreeDumper
import dev.a11y.bridge.util.BridgeScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** 事件对象由系统复用，必须在 Service 线程里立刻拷成值再跨线程传递。 */
data class RawEvent(
    val type: Int,
    val packageName: String?,
    val className: String?,
    val windowId: Int,
    val at: Long
)

private enum class Kind { WINDOW, CONTENT, SCROLL, IGNORE }

/**
 * 把厂商 ROM 的「事件风暴」整理成 Agent 能用的三种信号：
 * 页面切换 / 内容变化 / 稳定空闲。滚动噪声用结构指纹过滤。
 *
 * 全部状态与 dump 都在 BridgeScope 单线程上，Service 回调只负责投递 RawEvent。
 */
class PageStateWatcher(
    private val dumper: NodeTreeDumper,
    private val locator: NodeLocator,
    private val tuning: RuntimeTuning,
    private val config: BridgeConfig
) {
    private val _snapshots = MutableStateFlow<PageSnapshot?>(null)
    val snapshots = _snapshots.asStateFlow()

    private val _events = MutableSharedFlow<PageEvent>(
        replay = 0, extraBufferCapacity = 64,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST
    )
    val events = _events.asSharedFlow()

    @Volatile private var connected = false
    @Volatile private var lastEventAt = 0L
    @Volatile private var firstPendingAt = 0L
    @Volatile private var lastPublishAt = 0L
    // 以下字段只在 BridgeScope 单线程读写
    private var pendingJob: Job? = null
    private var stableJob: Job? = null

    /** 连续事件流不能无限推迟发布，超过 1s 强制出帧。 */
    private val maxPendingMs = 1_000L

    fun start() {
        connected = true
        BridgeScope.get().launch {
            val s = dumper.dump()
            _snapshots.value = s
            lastEventAt = SystemClock.elapsedRealtime()
            lastPublishAt = lastEventAt
            _events.tryEmit(PageEvent.WindowChanged(System.currentTimeMillis(), s))
        }
    }

    /** onInterrupt：系统临时打断，服务仍处于连接态，只取消待处理帧。 */
    fun interrupt(reason: String) {
        _events.tryEmit(PageEvent.Interrupted(System.currentTimeMillis(), reason))
        BridgeScope.get().launch {
            pendingJob?.cancel()
            stableJob?.cancel()
        }
    }

    fun stop(reason: String = "service detached") {
        connected = false
        interrupt(reason)
    }

    /** 由 BridgeService.onAccessibilityEvent 调用：只投递，不在这条线程碰状态或 dump。 */
    fun onEvent(raw: RawEvent) {
        if (!connected) return
        if (raw.packageName != null && raw.packageName in config.ignoredPackages) return
        val kind = classify(raw.type)
        if (kind == Kind.IGNORE) return
        BridgeScope.get().launch { handle(kind) }
    }

    private fun handle(kind: Kind) {
        val now = SystemClock.elapsedRealtime()
        lastEventAt = now
        val minGap = 1000L / tuning.profile.maxEventsPerSecond.coerceAtLeast(1)
        if (kind != Kind.WINDOW && now - lastPublishAt < minGap) return

        // 已有待发布任务且未超过最长等待：不再重置 debounce，避免事件风暴把出帧饿死
        if (pendingJob?.isActive == true && now - firstPendingAt < maxPendingMs) {
            stableJob?.cancel()
            return
        }
        firstPendingAt = now
        pendingJob?.cancel()
        stableJob?.cancel()
        pendingJob = BridgeScope.get().launch {
            delay(if (kind == Kind.WINDOW) 60L else tuning.profile.contentDebounceMs)
            publish(kind)
            scheduleStable()
        }
    }

    fun current(): PageSnapshot? = _snapshots.value

    /** 强制重新 dump 一帧。只能在 BridgeScope 单线程 / onBridge 内调用。 */
    fun refresh(): PageSnapshot = dumper.dump().also { _snapshots.value = it }

    /**
     * 等页面进入空闲。不依赖 Stable 事件是否发出（限速丢弃的事件不会触发 publish），
     * 直接按「距最后事件超过 idleWindowMs」判定，返回前再 dump 一帧保证新鲜。
     */
    suspend fun waitIdle(timeoutMs: Long): PageSnapshot {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs.coerceAtLeast(0L)
        val idle = tuning.profile.idleWindowMs.coerceAtLeast(1L)
        while (true) {
            val since = SystemClock.elapsedRealtime() - lastEventAt
            if (since >= idle) return refresh()
            val remain = deadline - SystemClock.elapsedRealtime()
            if (remain <= 0) return refresh()
            delay(minOf(remain, (idle - since).coerceAtLeast(20L)))
        }
    }

    suspend fun waitFor(selector: Selector, timeoutMs: Long, stableMs: Long = 0L): LocateResult =
        withTimeoutOrNull(timeoutMs) {
            repeat(Int.MAX_VALUE) {
                val snap = refresh()
                val r = locator.locate(snap, selector)
                if (r is LocateResult.Found) {
                    if (stableMs > 0L) {
                        delay(stableMs)
                        val again = locator.locate(refresh(), selector)
                        if (again is LocateResult.Found) return@withTimeoutOrNull again
                    } else {
                        return@withTimeoutOrNull r
                    }
                }
                delay(200L)
            }
            LocateResult.NotFound(selector.describe(), emptyList())
        } ?: LocateResult.NotFound(selector.describe(), emptyList())

    private suspend fun publish(kind: Kind) {
        val prev = _snapshots.value
        val snap = dumper.dump()
        val scrollOnly = prev != null &&
                prev.structureFingerprint == snap.structureFingerprint &&
                prev.layoutFingerprint != snap.layoutFingerprint
        val pageChanged = prev == null || prev.structureFingerprint != snap.structureFingerprint
        _snapshots.value = snap
        lastPublishAt = SystemClock.elapsedRealtime()
        val ev: PageEvent = if (kind == Kind.WINDOW || pageChanged) {
            PageEvent.WindowChanged(System.currentTimeMillis(), snap)
        } else {
            PageEvent.ContentChanged(System.currentTimeMillis(), snap, scrollOnly || kind == Kind.SCROLL)
        }
        _events.tryEmit(ev)
    }

    private fun scheduleStable() {
        stableJob?.cancel()
        stableJob = BridgeScope.get().launch {
            delay(tuning.profile.idleWindowMs)
            val snap = dumper.dump()
            _snapshots.value = snap
            _events.tryEmit(
                PageEvent.Stable(System.currentTimeMillis(), snap, tuning.profile.idleWindowMs)
            )
        }
    }

    private fun classify(type: Int): Kind = when (type) {
        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
        AccessibilityEvent.TYPE_WINDOWS_CHANGED -> Kind.WINDOW
        AccessibilityEvent.TYPE_VIEW_SCROLLED -> Kind.SCROLL
        AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> Kind.IGNORE
        AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
        AccessibilityEvent.TYPE_VIEW_CLICKED,
        AccessibilityEvent.TYPE_VIEW_FOCUSED,
        AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
        AccessibilityEvent.TYPE_VIEW_SELECTED -> Kind.CONTENT
        else -> Kind.IGNORE
    }
}
