package dev.a11y.bridge.agent

import android.os.SystemClock
import dev.a11y.bridge.BridgeConfig
import dev.a11y.bridge.gesture.GestureInjector
import dev.a11y.bridge.gesture.InjectOutcome
import dev.a11y.bridge.locator.LocateResult
import dev.a11y.bridge.model.ActionResult
import dev.a11y.bridge.model.ActionSpec
import dev.a11y.bridge.model.BridgeError
import dev.a11y.bridge.model.PageSnapshot
import dev.a11y.bridge.model.SnapshotDiff
import dev.a11y.bridge.model.point
import dev.a11y.bridge.util.BridgeScope
import dev.a11y.bridge.watcher.PageStateWatcher

data class AgentObservation(
    val snapshot: PageSnapshot,
    val text: String,               // 可直接塞进 LLM prompt 的紧凑页面描述
    val json: String?,              // 可选全量 JSON
    val nodeCount: Int,
    val truncated: Boolean
)

/**
 * Agent 唯一需要面对的门面：observe 拿「页面是什么」，act 拿「做了之后变成什么」。
 * 每个动作自带前/后快照与结构化 diff，失败也给出可决策的错误类型。
 *
 * 所有入口统一在 BridgeScope 单线程上执行：dump 树、定位、取活节点、注入都在同一线程，
 * 避免与 watcher 的事件帧并发读 AccessibilityNodeInfo 造成节点回收竞态。
 */
class AgentApi(
    private val watcher: PageStateWatcher,
    private val injector: GestureInjector,
    private val config: BridgeConfig,
    private val isConnected: () -> Boolean
) {
    @Volatile private var previous: PageSnapshot? = null

    suspend fun observe(stable: Boolean = true, includeJson: Boolean = false): AgentObservation =
        BridgeScope.onBridge {
            val snap = if (stable) watcher.waitIdle(config.observeIdleTimeoutMs) else watcher.refresh()
            previous = snap
            val compact = SnapshotSerializer.compact(snap, config.observeCharBudget)
            AgentObservation(
                snapshot = snap,
                text = compact.text,
                json = if (includeJson) SnapshotSerializer.toJson(snap).toString() else null,
                nodeCount = snap.nodes.size,
                truncated = compact.truncated || snap.truncated
            )
        }

    suspend fun act(action: ActionSpec, verify: Boolean = true): ActionResult = BridgeScope.onBridge {
        val start = SystemClock.elapsedRealtime()
        if (!isConnected()) return@onBridge fail(action, null, BridgeError.ServiceNotConnected, start)

        // before 只用于 key 重绑（上一帧语义），after 才是本次动作的定位依据
        val before = previous ?: watcher.refresh()
        val after = watcher.refresh()

        val outcome: InjectOutcome = try {
            when (action) {
                is ActionSpec.Click -> injector.tap(action.target, before, after)
                is ActionSpec.LongClick -> injector.longPress(action.target, action.durationMs, before, after)
                is ActionSpec.DoubleTap -> injector.doubleTap(action.target, action.gapMs, before, after)
                is ActionSpec.InputText -> injector.input(
                    action.target, action.text, action.replace, action.imeFallback, before, after
                )
                is ActionSpec.Swipe -> injector.swipe(
                    action.from.x to action.from.y,
                    action.to.x to action.to.y,
                    action.durationMs, action.steps
                )
                is ActionSpec.Scroll -> injector.scroll(
                    action.direction, action.target, action.preferNodeAction, before, after
                )
                is ActionSpec.GlobalKey -> injector.global(action.key)
                is ActionSpec.CustomGesture -> injector.custom(action.strokes)
                is ActionSpec.TapPoint -> injector.tap(point(action.x, action.y), before, after)
                is ActionSpec.WaitFor -> {
                    when (val r = watcher.waitFor(action.selector, action.timeoutMs, action.stableMs)) {
                        is LocateResult.Found -> InjectOutcome(true, via = "wait_found")
                        is LocateResult.NotFound -> InjectOutcome(
                            false, error = BridgeError.Timeout("等待 ${action.selector.describe()}", action.timeoutMs)
                        )
                        is LocateResult.Ambiguous -> InjectOutcome(
                            false, error = BridgeError.Ambiguous(r.count, r.top)
                        )
                    }
                }
                is ActionSpec.WaitIdle -> {
                    watcher.waitIdle(action.timeoutMs)
                    InjectOutcome(true, via = "idle")
                }
            }
        } catch (t: Throwable) {
            InjectOutcome(false, error = BridgeError.Internal(t.message ?: t.javaClass.simpleName))
        }

        val settled = try {
            if (verify) watcher.waitIdle(config.postActionIdleMs) else watcher.refresh()
        } catch (_: Throwable) {
            watcher.refresh()
        }
        previous = settled
        val diff = SnapshotSerializer.diff(after, settled, config.maxDiffItems)
        // 结构指纹已含文本短哈希；再叠加 diff 兜底，避免"文本变了却判 page=same"
        val pageChanged = settled.structureFingerprint != after.structureFingerprint || !diff.empty

        ActionResult(
            ok = outcome.ok,
            action = action,
            beforeFingerprint = after.structureFingerprint,
            afterFingerprint = settled.structureFingerprint,
            pageChanged = pageChanged,
            diff = diff,
            rebound = outcome.rebound,
            error = outcome.error,
            durationMs = SystemClock.elapsedRealtime() - start,
            snapshotAfter = settled
        )
    }

    suspend fun actAll(actions: List<ActionSpec>, stopOnError: Boolean = true): List<ActionResult> {
        val out = ArrayList<ActionResult>(actions.size)
        for (a in actions) {
            val r = act(a)
            out += r
            if (stopOnError && !r.ok) break
        }
        return out
    }

    fun describe(snap: PageSnapshot): String =
        SnapshotSerializer.compact(snap, config.observeCharBudget).text

    private fun fail(
        action: ActionSpec, before: PageSnapshot?, error: BridgeError, start: Long
    ) = ActionResult(
        ok = false, action = action,
        beforeFingerprint = before?.structureFingerprint, afterFingerprint = null,
        pageChanged = false, diff = SnapshotDiff(), rebound = null, error = error,
        durationMs = SystemClock.elapsedRealtime() - start, snapshotAfter = null
    )
}
