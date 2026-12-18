package dev.a11y.bridge.gesture

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import dev.a11y.bridge.BridgeConfig
import dev.a11y.bridge.compat.RuntimeTuning
import dev.a11y.bridge.locator.NodeLocator
import dev.a11y.bridge.locator.ResolveOutcome
import dev.a11y.bridge.model.Bounds
import dev.a11y.bridge.model.BridgeError
import dev.a11y.bridge.model.GlobalAction
import dev.a11y.bridge.model.KeyRebind
import dev.a11y.bridge.model.PageSnapshot
import dev.a11y.bridge.model.ScrollDirection
import dev.a11y.bridge.model.StrokeSpec
import dev.a11y.bridge.model.Target
import dev.a11y.bridge.model.UiNode
import dev.a11y.bridge.tree.NodeTreeDumper
import dev.a11y.bridge.tree.Semantics
import dev.a11y.bridge.tree.WindowSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

data class InjectOutcome(
    val ok: Boolean,
    val rebound: KeyRebind? = null,
    val error: BridgeError? = null,
    val via: String = ""
)

/**
 * 注入层策略：手势优先 / 节点动作优先由 RuntimeTuning 决定，任一失败自动降级。
 * 所有手势串行执行、带最小间隔、避开系统手势区，回调统一挂起化并设超时。
 */
class GestureInjector(
    private val service: AccessibilityService,
    private val source: WindowSource,
    private val dumper: NodeTreeDumper,
    private val locator: NodeLocator,
    private val tuning: RuntimeTuning,
    private val config: BridgeConfig
) {
    private val gestureMutex = Mutex()
    @Volatile private var lastGestureAt = 0L

    private data class Resolved(
        val xn: Float, val yn: Float, val node: UiNode?, val rebound: KeyRebind?
    )

    suspend fun tap(target: Target, before: PageSnapshot?, after: PageSnapshot): InjectOutcome {
        val r = locator.resolve(target, before, after)
        val res = toResolved(r) ?: return InjectOutcome(false, error = (r as ResolveOutcome.Miss).error)
        val p = tuning.profile
        val ok: Boolean
        val via: String
        if (p.preferNodeActionOverGesture && res.node != null) {
            ok = performNodeAction(res.node, AccessibilityNodeInfo.ACTION_CLICK) || dispatchTap(res.xn, res.yn)
            via = if (ok) "node-first" else "both-failed"
        } else {
            ok = dispatchTap(res.xn, res.yn) ||
                    (res.node?.let { performNodeAction(it, AccessibilityNodeInfo.ACTION_CLICK) } ?: false)
            via = if (ok) "gesture-or-node" else "both-failed"
        }
        return InjectOutcome(
            ok, res.rebound,
            if (ok) null else BridgeError.GestureRejected("点击失败（手势与节点动作均不可用）"), via
        )
    }

    suspend fun longPress(target: Target, durationMs: Long, before: PageSnapshot?, after: PageSnapshot): InjectOutcome {
        val r = locator.resolve(target, before, after)
        val res = toResolved(r) ?: return InjectOutcome(false, error = (r as ResolveOutcome.Miss).error)
        val viaGesture = gesture(
            listOf(StrokeSpec(listOf(res.xn to res.yn, res.xn + 0.5f to res.yn + 0.5f), 0, durationMs))
        )
        val ok = viaGesture ||
                (res.node?.let { performNodeAction(it, AccessibilityNodeInfo.ACTION_LONG_CLICK) } ?: false)
        return InjectOutcome(ok, res.rebound, if (ok) null else BridgeError.GestureRejected("长按失败"), "long")
    }

    suspend fun doubleTap(target: Target, gapMs: Long, before: PageSnapshot?, after: PageSnapshot): InjectOutcome {
        val first = tap(target, before, after)
        if (!first.ok) return first
        delay(maxOf(gapMs, tuning.profile.minGestureIntervalMs))
        val second = tap(target, after, dumper.dump())
        return InjectOutcome(
            second.ok, second.rebound ?: first.rebound,
            if (second.ok) null else BridgeError.GestureRejected("双击第二次失败"), "double"
        )
    }

    suspend fun input(
        target: Target, text: String, replace: Boolean, imeFallback: Boolean,
        before: PageSnapshot?, after: PageSnapshot
    ): InjectOutcome {
        val r = locator.resolve(target, before, after)
        val node: UiNode?
        val rebound: KeyRebind?
        when (r) {
            is ResolveOutcome.Miss -> return InjectOutcome(false, error = r.error)
            is ResolveOutcome.NodeHit -> {
                node = r.node
                rebound = r.rebound
            }
            is ResolveOutcome.PointHit -> {
                // 坐标目标没有可 setText 的节点：先点击聚焦，再用「点击后的新快照」找可编辑节点
                tap(target, before, after)
                val fresh = dumper.dump()
                node = fresh.nodes.firstOrNull { it.editable && it.visible && it.focused }
                    ?: fresh.nodes.firstOrNull { it.editable && it.visible }
                rebound = null
            }
        }
        if (node == null) {
            return InjectOutcome(false, error = BridgeError.GestureRejected("未找到可编辑节点，无法输入"))
        }

        val live = dumper.findLive(node.key)
            ?: return InjectOutcome(false, rebound, BridgeError.NodeStale(node.key))
        if (!safeNode { live.isEditable }) {
            return InjectOutcome(false, rebound, BridgeError.GestureRejected("目标节点不可编辑，无法输入"))
        }
        perform(live, AccessibilityNodeInfo.ACTION_FOCUS)

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        var ok = perform(live, AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        tuning.onNodeActionResult(ok)
        var via = "set_text"
        if (!ok && imeFallback && tuning.profile.imePasteFallback) {
            ok = pasteViaClipboard(live, text, replace)
            via = "clipboard_paste"
        }
        return InjectOutcome(
            ok, rebound,
            if (ok) null else BridgeError.RomBlocked(tuning.profile.rom.name, "setText 与粘贴均失败（Flutter/Compose/WebView 常见）"),
            via
        )
    }

    suspend fun swipe(from: Pair<Float, Float>, to: Pair<Float, Float>, durationMs: Long, steps: Int): InjectOutcome {
        val n = steps.coerceIn(2, 48)
        val pts = (0..n).map { i ->
            val t = i.toFloat() / n
            val e = if (t < 0.5f) 2f * t * t else 1f - 2f * (1f - t) * (1f - t)
            from.first + (to.first - from.first) * e to from.second + (to.second - from.second) * e
        }
        val ok = gesture(listOf(StrokeSpec(pts, 0, durationMs)))
        return InjectOutcome(ok, error = if (ok) null else BridgeError.GestureRejected("滑动被取消或超时"), via = "swipe")
    }

    /** DOWN = 手指向上滑、查看下方内容；UP 反之。 */
    suspend fun scroll(
        direction: ScrollDirection, target: Target?, preferNodeAction: Boolean,
        before: PageSnapshot?, after: PageSnapshot
    ): InjectOutcome {
        if (preferNodeAction && target != null) {
            val r = locator.resolve(target, before, after)
            val hit = r as? ResolveOutcome.NodeHit
            if (hit != null) {
                val scrollNode = findScrollable(hit.node, after) ?: hit.node
                val live = dumper.findLive(scrollNode.key)
                if (live != null) {
                    val forward = direction == ScrollDirection.DOWN || direction == ScrollDirection.RIGHT
                    val action = if (forward)
                        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    val ok = perform(live, action).also { tuning.onNodeActionResult(it) }
                    if (ok) return InjectOutcome(true, hit.rebound, via = "node_scroll")
                }
            }
        }
        val (from, to): Pair<Pair<Float, Float>, Pair<Float, Float>> = when (direction) {
            ScrollDirection.DOWN -> (500f to 780f) to (500f to 220f)
            ScrollDirection.UP -> (500f to 220f) to (500f to 780f)
            ScrollDirection.RIGHT -> (780f to 500f) to (220f to 500f)
            ScrollDirection.LEFT -> (220f to 500f) to (780f to 500f)
        }
        return swipe(from, to, tuning.profile.scrollDurationMs, 12)
    }

    suspend fun global(action: GlobalAction): InjectOutcome {
        val code: Int? = when (action) {
            GlobalAction.BACK -> AccessibilityService.GLOBAL_ACTION_BACK
            GlobalAction.HOME -> AccessibilityService.GLOBAL_ACTION_HOME
            GlobalAction.RECENTS -> AccessibilityService.GLOBAL_ACTION_RECENTS
            GlobalAction.NOTIFICATIONS -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            GlobalAction.QUICK_SETTINGS -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
            GlobalAction.LOCK_SCREEN -> AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
            GlobalAction.POWER_DIALOG -> AccessibilityService.GLOBAL_ACTION_POWER_DIALOG
            GlobalAction.TAKE_SCREENSHOT ->
                if (Build.VERSION.SDK_INT >= 28) AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT
                else return InjectOutcome(false, error = BridgeError.Unsupported("截屏全局动作", 28))
        }
        val ok = runCatching { service.performGlobalAction(code!!) }.getOrDefault(false)
        return InjectOutcome(
            ok,
            error = if (ok) null else BridgeError.RomBlocked(tuning.profile.rom.name, "performGlobalAction 返回 false"),
            via = "global"
        )
    }

    suspend fun custom(strokes: List<StrokeSpec>): InjectOutcome {
        if (strokes.isEmpty()) return InjectOutcome(false, error = BridgeError.GestureRejected("空手势"))
        val ok = gesture(strokes)
        return InjectOutcome(ok, error = if (ok) null else BridgeError.GestureRejected("自定义手势失败"), via = "custom")
    }

    // ---------- 内部 ----------

    private suspend fun dispatchTap(xn: Float, yn: Float): Boolean = gesture(
        listOf(StrokeSpec(listOf(xn to yn, xn + 0.5f to yn + 0.5f), 0L, 50L))
    )

    private suspend fun gesture(strokes: List<StrokeSpec>): Boolean {
        if (Build.VERSION.SDK_INT < 24) return false
        val p = tuning.profile
        if (strokes.size > 1 && !p.multiFingerOk) return false
        return gestureMutex.withLock {
            val wait = p.minGestureIntervalMs - (SystemClock.elapsedRealtime() - lastGestureAt)
            if (wait > 0) delay(wait)
            val builder = GestureDescription.Builder()
            var added = 0
            for (s in strokes) {
                if (s.points.isEmpty()) continue
                val path = buildPath(s.points)
                val stroke = StrokeDescription(path, s.startDelayMs, s.durationMs.coerceAtLeast(1L))
                if (runCatching { builder.addStroke(stroke); added++ }.isFailure) break
            }
            val desc = if (added > 0) runCatching { builder.build() }.getOrNull() else null
            val ok = desc?.let { dispatch(it, config.gestureTimeoutMs ?: p.gestureTimeoutMs) } ?: false
            lastGestureAt = SystemClock.elapsedRealtime()
            tuning.onGestureResult(ok)
            ok
        }
    }

    private suspend fun dispatch(desc: GestureDescription, timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) {
            withContext(Dispatchers.Main.immediate) {
                suspendCancellableCoroutine<Boolean> { cont ->
                    val cb = object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription) {
                            if (cont.isActive) cont.resume(true)
                        }
                        override fun onCancelled(gestureDescription: GestureDescription) {
                            if (cont.isActive) cont.resume(false)
                        }
                    }
                    val accepted = runCatching { service.dispatchGesture(desc, cb, null) }.getOrDefault(false)
                    if (!accepted && cont.isActive) cont.resume(false)
                }
            }
        } ?: false

    private fun buildPath(points: List<Pair<Float, Float>>): Path {
        val screen = runCatching { source.screen() }.getOrDefault(Bounds(0, 0, 1080, 1920))
        val inset = tuning.profile.safeInset
        // 归一化 0.5 在某些屏宽换算后是 0 像素差，先落到像素再去重
        val pixels = points.map { (xn, yn) ->
            Semantics.toPixel(xn, yn, screen, inset.left, inset.right, inset.top, inset.bottom)
        }
        val path = Path()
        if (pixels.isEmpty()) return path
        pixels.forEachIndexed { i, (x, y) ->
            if (i == 0) path.moveTo(x.toFloat(), y.toFloat()) else path.lineTo(x.toFloat(), y.toFloat())
        }
        // 点击/长按可能是单点或全同像素：保证 stroke 路径长度非零，否则系统可能拒绝手势
        if (pixels.distinct().size <= 1) {
            val (x, y) = pixels[0]
            path.lineTo(x + 1f, y + 1f)
        }
        return path
    }

    private fun performNodeAction(node: UiNode, action: Int, args: Bundle? = null): Boolean {
        val live = dumper.findLive(node.key) ?: return false
        return perform(live, action, args).also { tuning.onNodeActionResult(it) }
    }

    private fun perform(live: AccessibilityNodeInfo, action: Int, args: Bundle? = null): Boolean = try {
        if (args == null) live.performAction(action) else live.performAction(action, args)
    } catch (_: Throwable) {
        false
    }

    private fun pasteViaClipboard(live: AccessibilityNodeInfo, text: String, replace: Boolean): Boolean {
        val cm = service.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        val previous = runCatching { cm.primaryClip }.getOrNull()
        runCatching { cm.setPrimaryClip(ClipData.newPlainText("a11y-bridge", text)) }.getOrElse { return false }
        if (replace) {
            val clear = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
            }
            perform(live, AccessibilityNodeInfo.ACTION_SET_TEXT, clear)
        }
        val ok = perform(live, AccessibilityNodeInfo.ACTION_PASTE)
        // 用完还原剪贴板，避免污染用户内容
        Handler(Looper.getMainLooper()).postDelayed({
            previous?.let { runCatching { cm.setPrimaryClip(it) } }
        }, 800L)
        return ok
    }

    private fun findScrollable(node: UiNode, snap: PageSnapshot): UiNode? {
        var cur: UiNode? = node
        while (cur != null) {
            if (cur.scrollable) return cur
            cur = cur.parentKey?.let { snap.index[it] }
        }
        return snap.nodes.firstOrNull { it.scrollable && it.visible }
    }

    private fun toResolved(r: ResolveOutcome): Resolved? = when (r) {
        is ResolveOutcome.PointHit -> Resolved(r.x, r.y, null, null)
        is ResolveOutcome.NodeHit -> Resolved(
            r.node.boundsNorm.centerX.toFloat(),
            r.node.boundsNorm.centerY.toFloat(),
            r.node, r.rebound
        )
        is ResolveOutcome.Miss -> null
    }

    private inline fun safeNode(block: () -> Boolean): Boolean = try { block() } catch (_: Throwable) { false }
}
