package dev.a11y.bridge.locator

import dev.a11y.bridge.compat.RuntimeTuning
import dev.a11y.bridge.model.BridgeError
import dev.a11y.bridge.model.KeyRebind
import dev.a11y.bridge.model.KeyTarget
import dev.a11y.bridge.model.Matcher
import dev.a11y.bridge.model.PageSnapshot
import dev.a11y.bridge.model.PointTarget
import dev.a11y.bridge.model.Selector
import dev.a11y.bridge.model.SelectorTarget
import dev.a11y.bridge.model.Target
import dev.a11y.bridge.model.UiNode
import dev.a11y.bridge.util.shapeOf
import kotlin.math.abs

data class Ranked(val node: UiNode, val score: Int)

sealed class LocateResult {
    data class Found(val node: UiNode, val candidates: List<Ranked>) : LocateResult()
    data class NotFound(val selectorText: String, val suggestions: List<String>) : LocateResult()
    data class Ambiguous(val count: Int, val top: List<String>) : LocateResult()
}

sealed class ResolveOutcome {
    data class NodeHit(val node: UiNode, val rebound: KeyRebind?) : ResolveOutcome()
    data class PointHit(val x: Float, val y: Float) : ResolveOutcome()
    data class Miss(val error: BridgeError) : ResolveOutcome()
}

/**
 * 定位层把「页面重建 / 节点失效」当作常态：
 * key 找不到时按结构 + 语义 + 位置相似度重绑，实在不行才报 NODE_STALE。
 */
class NodeLocator(private val tuning: RuntimeTuning) {

    fun locate(snap: PageSnapshot, selector: Selector): LocateResult {
        val ranked = snap.nodes.mapNotNull { n ->
            selector.evaluate(n, snap)?.let { Ranked(n, it) }
        }.sortedWith(compareByDescending<Ranked> { it.score }.thenBy { it.node.ordinal })

        if (ranked.isEmpty()) {
            return LocateResult.NotFound(selector.describe(), suggestions(snap, selector))
        }
        val hasExplicitKey = selector.matchers.any { it is Matcher.ByKey }
        if (!hasExplicitKey && selector.ordinal == 0 && ranked.size >= 2 &&
            selector.matchers.size < 2 && ranked[0].score == ranked[1].score
        ) {
            return LocateResult.Ambiguous(
                ranked.size,
                ranked.take(5).map { "n${it.node.ordinal}:${it.node.label.take(24)}" }
            )
        }
        val idx = selector.ordinal.coerceIn(0, ranked.lastIndex)
        return LocateResult.Found(ranked[idx].node, ranked.take(selector.maxCandidates))
    }

    /**
     * 动作执行前的统一解析：before 是上一帧快照（提供重绑依据），after 是刚 dump 的新快照。
     * 绝不复用 before 里的节点对象去 performAction。
     */
    fun resolve(target: Target, before: PageSnapshot?, after: PageSnapshot): ResolveOutcome = when (target) {
        is PointTarget -> ResolveOutcome.PointHit(target.x, target.y)
        is KeyTarget -> {
            val direct = after.index[target.key]
            if (direct != null) {
                ResolveOutcome.NodeHit(direct, null)
            } else {
                val old = before?.index?.get(target.key)
                val rebound = if (old != null) rebind(old, after) else null
                if (rebound != null) {
                    ResolveOutcome.NodeHit(
                        rebound.first,
                        KeyRebind(target.key, rebound.first.key, rebound.second)
                    )
                } else {
                    ResolveOutcome.Miss(BridgeError.NodeStale(target.key))
                }
            }
        }
        is SelectorTarget -> when (val r = locate(after, target.selector)) {
            is LocateResult.Found -> ResolveOutcome.NodeHit(r.node, null)
            is LocateResult.NotFound -> ResolveOutcome.Miss(
                BridgeError.NodeNotFound(r.selectorText, r.suggestions)
            )
            is LocateResult.Ambiguous -> ResolveOutcome.Miss(BridgeError.Ambiguous(r.count, r.top))
        }
    }

    /** 返回 (新节点, 得分)，低于阈值返回 null。 */
    fun rebind(old: UiNode, snap: PageSnapshot): Pair<UiNode, Int>? {
        // key 含内容短签名，完全一致可以放心直接用
        snap.index[old.key]?.let { return it to 1000 }

        var best: UiNode? = null
        var bestScore = Int.MIN_VALUE
        for (n in snap.nodes) {
            if (!n.visible || n.role != old.role) continue
            var s = 0
            // 同一结构位置只是强证据，不是决定性证据：列表滚动后该位置可能已换成另一条内容
            if (n.structuralKey == old.structuralKey) s += 300
            if (!old.resourceId.isNullOrBlank() && n.resourceId == old.resourceId) s += 120
            if (n.className != null && n.className == old.className) s += 40
            if (n.contentDescription != null && n.contentDescription == old.contentDescription) s += 40
            if (n.text != null && n.text == old.text) s += 60
            else if (shapeOf(n.text) == shapeOf(old.text)) s += 25
            val d = abs(n.boundsNorm.centerX - old.boundsNorm.centerX) +
                    abs(n.boundsNorm.centerY - old.boundsNorm.centerY)
            s += (100 - d / 8).coerceAtLeast(0)
            if (pathSuffixMatch(n.path, old.path)) s += 50
            if (n.windowId != old.windowId) s -= 80
            if (s > bestScore) { bestScore = s; best = n }
        }
        val threshold = tuning.profile.rebindScoreThreshold
        return if (best != null && bestScore >= threshold) best to bestScore else null
    }

    private fun pathSuffixMatch(a: String, b: String): Boolean {
        val sa = a.split('/').takeLast(3)
        val sb = b.split('/').takeLast(3)
        return sa == sb
    }

    /** 失配时给出「你可能想找的是」候选，让 Agent 能自我纠正而不是盲重试。 */
    private fun suggestions(snap: PageSnapshot, selector: Selector): List<String> {
        val queries = selector.matchers.mapNotNull { m ->
            when (m) {
                is Matcher.Text -> m.value
                is Matcher.Description -> m.value
                is Matcher.ResourceId -> m.value.substringAfterLast('/')
                else -> null
            }
        }
        val scored = snap.nodes.filter { it.visible && (it.interactive || !it.text.isNullOrBlank()) }
            .map { n ->
                val label = n.label
                val sim = queries.maxOfOrNull { q -> similarity(label, q) } ?: 0
                n to sim + (if (n.interactive) 10 else 0)
            }
            .sortedByDescending { it.second }
            .take(5)
        return scored.map { (n, _) -> "n${n.ordinal}:${n.label.take(28)}[${n.role.name.lowercase()}]" }
    }

    private fun similarity(a: String, b: String): Int {
        if (a.contains(b, true) || b.contains(a, true)) return 100
        val sa = a.lowercase().toSet()
        val sb = b.lowercase().toSet()
        if (sb.isEmpty()) return 0
        return (sa.intersect(sb).size * 100 / sb.size)
    }
}
