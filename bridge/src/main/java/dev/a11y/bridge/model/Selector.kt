package dev.a11y.bridge.model

import kotlin.math.abs

enum class TextMode { EXACT, CONTAINS, PREFIX, SUFFIX, REGEX }

sealed class Matcher {
    /** 返回 null = 不匹配；返回 Int = 匹配置信度加分。 */
    abstract fun score(node: UiNode, snap: PageSnapshot): Int?
    abstract fun describe(): String

    protected fun match(value: String?, wanted: String, mode: TextMode, ignoreCase: Boolean): Int? {
        val v = value ?: return null
        val w = if (ignoreCase) wanted.lowercase() else wanted
        val s = if (ignoreCase) v.lowercase() else v
        if (w.isEmpty()) return null
        return when (mode) {
            TextMode.EXACT -> if (s == w) 200 else null
            TextMode.CONTAINS -> if (s.contains(w)) 120 else null
            TextMode.PREFIX -> if (s.startsWith(w)) 140 else null
            TextMode.SUFFIX -> if (s.endsWith(w)) 140 else null
            TextMode.REGEX -> if (runCatching { Regex(w, RegexOption.IGNORE_CASE).containsMatchIn(s) }.getOrDefault(false)) 150 else null
        }
    }

    data class ByKey(val key: String) : Matcher() {
        override fun score(node: UiNode, snap: PageSnapshot) = if (node.key == key) 1000 else null
        override fun describe() = "key=$key"
    }

    data class Text(val value: String, val mode: TextMode = TextMode.EXACT, val ignoreCase: Boolean = true) : Matcher() {
        override fun score(node: UiNode, snap: PageSnapshot) = match(node.text, value, mode, ignoreCase)
        override fun describe() = "text[$mode]=$value"
    }

    data class Description(val value: String, val mode: TextMode = TextMode.EXACT) : Matcher() {
        override fun score(node: UiNode, snap: PageSnapshot) = match(node.contentDescription, value, mode, true)
        override fun describe() = "desc[$mode]=$value"
    }

    data class Hint(val value: String, val mode: TextMode = TextMode.EXACT) : Matcher() {
        override fun score(node: UiNode, snap: PageSnapshot) = match(node.hintText, value, mode, true)
        override fun describe() = "hint=$value"
    }

    data class ResourceId(val value: String) : Matcher() {
        override fun score(node: UiNode, snap: PageSnapshot): Int? {
            val id = node.resourceId ?: return null
            val short = id.substringAfterLast('/')
            val wantShort = value.substringAfterLast('/')
            return if (id == value || short.equals(wantShort, true)) 180 else null
        }
        override fun describe() = "id=$value"
    }

    data class ClassName(val value: String, val mode: TextMode = TextMode.CONTAINS) : Matcher() {
        override fun score(node: UiNode, snap: PageSnapshot) =
            match(node.className, value, mode, false)?.let { it / 4 }
        override fun describe() = "class[$mode]=$value"
    }

    data class Role(val role: SemanticRole) : Matcher() {
        override fun score(node: UiNode, snap: PageSnapshot) = if (node.role == role) 90 else null
        override fun describe() = "role=${role.name}"
    }

    data class Flag(val name: String, val weight: Int, val expected: Boolean, val read: (UiNode) -> Boolean) : Matcher() {
        override fun score(node: UiNode, snap: PageSnapshot) = if (read(node) == expected) weight else null
        override fun describe() = "$name=$expected"
    }

    /** 空间约束：距离目标节点中心越近分越高（0..1000 坐标系）。 */
    data class Near(val key: String, val maxDistance: Int = 150) : Matcher() {
        override fun score(node: UiNode, snap: PageSnapshot): Int? {
            val target = snap.index[key] ?: return null
            val d = abs(node.boundsNorm.centerX - target.boundsNorm.centerX) +
                    abs(node.boundsNorm.centerY - target.boundsNorm.centerY)
            return if (d <= maxDistance) (100 - d / 3).coerceAtLeast(1) else null
        }
        override fun describe() = "near($key,${maxDistance})"
    }

    data class BoundsIn(val area: Bounds) : Matcher() {
        override fun score(node: UiNode, snap: PageSnapshot) =
            if (node.boundsNorm.intersects(area)) 30 else null
        override fun describe() = "boundsIn=${area.left},${area.top},${area.right},${area.bottom}"
    }
}

/**
 * 定位表达式。所有 matcher 默认 AND；any() 切换为 OR。
 * 多命中按 score 降序 + ordinal 升序排列，ordinal 指定取第几个。
 */
data class Selector(
    val matchers: List<Matcher> = emptyList(),
    val requiresAll: Boolean = true,
    val excludes: List<Matcher> = emptyList(),
    val scopeKey: String? = null,
    val ancestor: Selector? = null,
    val requireVisible: Boolean = true,
    val requireEnabled: Boolean = true,
    val requireClickable: Boolean = false,
    val ordinal: Int = 0,
    val maxCandidates: Int = 8
) {
    fun evaluate(node: UiNode, snap: PageSnapshot): Int? {
        if (requireVisible && !node.visible) return null
        if (requireEnabled && !node.enabled) return null
        if (requireClickable && !node.clickable) return null

        var total = 0
        if (requiresAll) {
            if (matchers.isEmpty()) return null
            for (m in matchers) total += m.score(node, snap) ?: return null
        } else {
            var any = false
            for (m in matchers) {
                val s = m.score(node, snap)
                if (s != null) { any = true; total += s }
            }
            if (!any) return null
        }
        if (excludes.any { it.score(node, snap) != null }) return null

        if (scopeKey != null) {
            val root = snap.index[scopeKey] ?: return null
            if (node.key == root.key) return null
            var cur: UiNode? = node
            var inside = false
            while (cur != null) {
                if (cur.parentKey == root.key) { inside = true; break }
                cur = cur.parentKey?.let { snap.index[it] }
            }
            if (!inside) return null
            total += 40
        }

        if (ancestor != null) {
            var cur = node.parentKey?.let { snap.index[it] }
            var found = false
            while (cur != null) {
                if (ancestor.evaluate(cur, snap) != null) { found = true; break }
                cur = cur.parentKey?.let { snap.index[it] }
            }
            if (!found) return null
            total += 50
        }
        return total
    }

    fun describe(): String = buildString {
        append(matchers.joinToString(if (requiresAll) " & " else " | ") { it.describe() })
        if (excludes.isNotEmpty()) append(" !").append(excludes.joinToString { it.describe() })
        scopeKey?.let { append(" in:").append(it.take(10)) }
        ancestor?.let { append(" under:(").append(it.describe()).append(')') }
        if (requireVisible) append(" visible")
        if (requireEnabled) append(" enabled")
        if (requireClickable) append(" clickable")
        if (ordinal != 0) append(" #").append(ordinal)
    }
}

class SelectorBuilder {
    private val matchers = mutableListOf<Matcher>()
    private val excludes = mutableListOf<Matcher>()
    var requiresAll = true
    var scopeKey: String? = null
    var ancestor: Selector? = null
    var requireVisible = true
    var requireEnabled = true
    var requireClickable = false
    var ordinal = 0
    var maxCandidates = 8

    fun text(v: String, mode: TextMode = TextMode.EXACT, ignoreCase: Boolean = true) =
        matchers.add(Matcher.Text(v, mode, ignoreCase))
    fun textContains(v: String) = matchers.add(Matcher.Text(v, TextMode.CONTAINS))
    fun textMatches(regex: String) = matchers.add(Matcher.Text(regex, TextMode.REGEX))
    fun desc(v: String, mode: TextMode = TextMode.EXACT) = matchers.add(Matcher.Description(v, mode))
    fun hint(v: String) = matchers.add(Matcher.Hint(v))
    fun resourceId(v: String) = matchers.add(Matcher.ResourceId(v))
    fun className(v: String, mode: TextMode = TextMode.CONTAINS) = matchers.add(Matcher.ClassName(v, mode))
    fun role(r: SemanticRole) = matchers.add(Matcher.Role(r))
    fun clickable(v: Boolean = true) = matchers.add(Matcher.Flag("clickable", 60, v) { it.clickable })
    fun longClickable(v: Boolean = true) = matchers.add(Matcher.Flag("longClickable", 40, v) { it.longClickable })
    fun editable(v: Boolean = true) = matchers.add(Matcher.Flag("editable", 70, v) { it.editable })
    fun scrollable(v: Boolean = true) = matchers.add(Matcher.Flag("scrollable", 50, v) { it.scrollable })
    fun checked(v: Boolean = true) = matchers.add(Matcher.Flag("checked", 40, v) { it.checked })
    fun enabled(v: Boolean = true) = matchers.add(Matcher.Flag("enabled", 20, v) { it.enabled })
    fun focused(v: Boolean = true) = matchers.add(Matcher.Flag("focused", 30, v) { it.focused })
    fun hasText() = matchers.add(Matcher.Flag("hasText", 25, true) { !it.text.isNullOrBlank() })
    fun near(key: String, maxDistance: Int = 150) = matchers.add(Matcher.Near(key, maxDistance))
    fun boundsIn(l: Int, t: Int, r: Int, b: Int) = matchers.add(Matcher.BoundsIn(Bounds(l, t, r, b)))
    fun key(k: String) = matchers.add(Matcher.ByKey(k))
    fun not(m: Matcher) = excludes.add(m)
    fun any() { requiresAll = false }
    fun scope(k: String) { scopeKey = k }
    fun under(block: SelectorBuilder.() -> Unit) { ancestor = selector(block) }
    fun nth(n: Int) { ordinal = n }
    fun m(matcher: Matcher) = matchers.add(matcher)

    fun build() = Selector(
        matchers.toList(), requiresAll, excludes.toList(), scopeKey, ancestor,
        requireVisible, requireEnabled, requireClickable, ordinal, maxCandidates
    )
}

inline fun selector(block: SelectorBuilder.() -> Unit): Selector = SelectorBuilder().apply(block).build()

fun byKey(key: String) = Selector(matchers = listOf(Matcher.ByKey(key)))
fun byText(text: String, mode: TextMode = TextMode.EXACT) = Selector(matchers = listOf(Matcher.Text(text, mode)))
fun byId(id: String) = Selector(matchers = listOf(Matcher.ResourceId(id)))
fun byDesc(desc: String) = Selector(matchers = listOf(Matcher.Description(desc)))
fun byRole(role: SemanticRole) = Selector(matchers = listOf(Matcher.Role(role)))
fun keyTarget(key: String): Target = KeyTarget(key)
fun selectorTarget(s: Selector): Target = SelectorTarget(s)
fun point(x: Float, y: Float): Target = PointTarget(x, y)
