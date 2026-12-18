package dev.a11y.bridge.model

/**
 * 全部模型都是「值快照」：不持有任何 AccessibilityNodeInfo 引用。
 * 系统随时会回收节点对象，任何一次动作都必须重新 dump + 重新定位。
 */

data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val empty: Boolean get() = width <= 0 || height <= 0

    /** 映射到 0..1000 的设备无关坐标，供 Agent 下发手势使用。 */
    fun normalized(screen: Bounds): Bounds {
        if (screen.width <= 0 || screen.height <= 0) return Bounds(0, 0, 0, 0)
        fun nx(x: Int) = ((x - screen.left).toLong() * 1000L / screen.width).toInt()
        fun ny(y: Int) = ((y - screen.top).toLong() * 1000L / screen.height).toInt()
        return Bounds(nx(left), ny(top), nx(right), ny(bottom))
    }

    fun intersects(other: Bounds): Boolean =
        left < other.right && right > other.left && top < other.bottom && bottom > other.top

    fun overlapRatio(other: Bounds): Float {
        val w = minOf(right, other.right) - maxOf(left, other.left)
        val h = minOf(bottom, other.bottom) - maxOf(top, other.top)
        if (w <= 0 || h <= 0) return 0f
        return (w.toLong() * h).toFloat() / (width.toLong() * height).coerceAtLeast(1).toFloat()
    }

    companion object {
        val ZERO = Bounds(0, 0, 0, 0)
    }
}

enum class SemanticRole {
    ROOT, BUTTON, INPUT, TEXT, IMAGE, CHECKBOX, SWITCH, RADIO, LIST, LIST_ITEM,
    TAB, DIALOG, NAV_BAR, TOOLBAR, WEB_VIEW, SCROLL_CONTAINER, PROGRESS, TOGGLE, UNKNOWN
}

/** 节点支持的动作位，避免 Agent 猜测「能不能点」。 */
object NodeActions {
    const val CLICK = 1 shl 0
    const val LONG_CLICK = 1 shl 1
    const val SCROLL = 1 shl 2
    const val SET_TEXT = 1 shl 3
    const val FOCUS = 1 shl 4
    const val CHECK = 1 shl 5
    const val EXPAND = 1 shl 6
}

data class UiNode(
    /** 稳定 key：structuralKey + 内容短签名。页面重建后可由 Locator 重绑。 */
    val key: String,
    /** 纯结构 key，不含文本/坐标，跨重建最稳定。 */
    val structuralKey: String,
    /** 快照内序号 n1、n2……，Agent 可用它指代节点。 */
    val ordinal: Int,
    val parentKey: String?,
    val childKeys: List<String>,
    val depth: Int,
    /** className[index]/className[index]/... 的可读结构路径。 */
    val path: String,
    val packageName: String,
    val windowId: Int,
    val resourceId: String?,
    val className: String?,
    val text: String?,              // 已脱敏、已清洗、已截断
    val contentDescription: String?,
    val hintText: String?,
    val role: SemanticRole,
    val bounds: Bounds,             // 屏幕像素
    val boundsNorm: Bounds,         // 0..1000
    val clickable: Boolean,
    val longClickable: Boolean,
    val scrollable: Boolean,
    val editable: Boolean,
    val checkable: Boolean,
    val checked: Boolean,
    val enabled: Boolean,
    val focused: Boolean,
    val visible: Boolean,
    val password: Boolean,
    val redacted: Boolean,
    val actionMask: Int,
    /** 子树结构指纹，用于 diff 与「页面是否真的变了」判断。 */
    val structureHash: String
) {
    val label: String
        get() = when {
            !text.isNullOrBlank() -> text
            !contentDescription.isNullOrBlank() -> contentDescription
            !hintText.isNullOrBlank() -> "hint:${hintText}"
            !resourceId.isNullOrBlank() -> resourceId.substringAfterLast('/')
            else -> className?.substringAfterLast('.') ?: role.name.lowercase()
        }

    val interactive: Boolean
        get() = clickable || longClickable || scrollable || editable || checkable || focused

    fun hasAction(flag: Int) = actionMask and flag != 0
}

data class PageSnapshot(
    val id: String,
    val timestamp: Long,
    val packageName: String,
    /** 最近一次窗口事件上报的组件名，不保证是精确 Activity。 */
    val activityName: String?,
    val windowId: Int,
    val screen: Bounds,
    val rotation: Int,
    val density: Float,
    val imeVisible: Boolean,
    val rom: String,
    /** 不含坐标：用于区分「内容/页面变了」与「只是滚动」。 */
    val structureFingerprint: String,
    /** 含坐标：用于检测布局变化。 */
    val layoutFingerprint: String,
    val nodes: List<UiNode>,
    val rootKey: String?,
    val truncated: Boolean,
    val dumpDurationMs: Long,
    val index: Map<String, UiNode> = nodes.associateBy { it.key }
) {
    fun node(key: String?): UiNode? = key?.let { index[it] }
    fun byOrdinal(n: Int): UiNode? = nodes.firstOrNull { it.ordinal == n }
}

sealed class PageEvent {
    abstract val at: Long

    data class WindowChanged(override val at: Long, val snapshot: PageSnapshot) : PageEvent()
    data class ContentChanged(override val at: Long, val snapshot: PageSnapshot, val scrollOnly: Boolean) : PageEvent()
    data class Stable(override val at: Long, val snapshot: PageSnapshot, val idleMs: Long) : PageEvent()
    data class Interrupted(override val at: Long, val reason: String) : PageEvent()
}

sealed interface Target
data class KeyTarget(val key: String) : Target
data class SelectorTarget(val selector: Selector) : Target
/** 归一化坐标，0..1000。 */
data class PointTarget(val x: Float, val y: Float) : Target

enum class ScrollDirection { UP, DOWN, LEFT, RIGHT }
enum class GlobalAction {
    BACK, HOME, RECENTS, NOTIFICATIONS, QUICK_SETTINGS, LOCK_SCREEN, TAKE_SCREENSHOT, POWER_DIALOG
}

data class StrokeSpec(
    val points: List<Pair<Float, Float>>,
    val startDelayMs: Long = 0L,
    val durationMs: Long = 350L
)

sealed class ActionSpec {
    data class Click(val target: Target) : ActionSpec()
    data class LongClick(val target: Target, val durationMs: Long = 600L) : ActionSpec()
    data class DoubleTap(val target: Target, val gapMs: Long = 140L) : ActionSpec()
    data class InputText(
        val target: Target,
        val text: String,
        val replace: Boolean = true,
        val imeFallback: Boolean = true
    ) : ActionSpec()
    data class Swipe(
        val from: PointTarget,
        val to: PointTarget,
        val durationMs: Long = 350L,
        val steps: Int = 12
    ) : ActionSpec()
    data class Scroll(
        val target: Target? = null,
        val direction: ScrollDirection,
        val preferNodeAction: Boolean = true
    ) : ActionSpec()
    data class GlobalKey(val key: GlobalAction) : ActionSpec()
    data class WaitFor(val selector: Selector, val timeoutMs: Long = 5_000L, val stableMs: Long = 0L) : ActionSpec()
    data class WaitIdle(val timeoutMs: Long = 3_000L) : ActionSpec()
    data class CustomGesture(val strokes: List<StrokeSpec>) : ActionSpec()
    data class TapPoint(val x: Float, val y: Float) : ActionSpec()
}

data class NodeDelta(
    val key: String,
    val ordinal: Int?,
    val field: String,
    val before: String?,
    val after: String?,
    val label: String
)

data class SnapshotDiff(
    val added: List<NodeDelta> = emptyList(),
    val removed: List<NodeDelta> = emptyList(),
    val changed: List<NodeDelta> = emptyList(),
    val truncated: Boolean = false
) {
    val empty: Boolean get() = added.isEmpty() && removed.isEmpty() && changed.isEmpty()
}

data class KeyRebind(val oldKey: String, val newKey: String, val score: Int)

data class ActionResult(
    val ok: Boolean,
    val action: ActionSpec,
    val beforeFingerprint: String?,
    val afterFingerprint: String?,
    val pageChanged: Boolean,
    val diff: SnapshotDiff,
    val rebound: KeyRebind?,
    val error: BridgeError?,
    val durationMs: Long,
    val snapshotAfter: PageSnapshot?
) {
    fun toAgentText(): String = buildString {
        append(if (ok) "OK" else "FAIL").append(' ').append(action::class.java.simpleName)
        append(" | page=").append(if (pageChanged) "changed" else "same")
        if (diff.added.isNotEmpty()) append(" +").append(diff.added.size)
        if (diff.removed.isNotEmpty()) append(" -").append(diff.removed.size)
        if (diff.changed.isNotEmpty()) append(" ~").append(diff.changed.size)
        rebound?.let { append(" | rebound ${it.oldKey.take(10)}→${it.newKey.take(10)}(${it.score})") }
        error?.let { append(" | ").append(it.code).append(':').append(it.message).append(" | hint=").append(it.hint) }
        append(" | ${durationMs}ms")
    }
}

/** 结构化错误，方便 Agent 决定「重试 / 换 selector / 换动作 / 放弃」。 */
sealed class BridgeError {
    abstract val code: String
    abstract val message: String
    open val hint: String = ""
    open val retryable: Boolean = false

    data object ServiceNotConnected : BridgeError() {
        override val code = "SERVICE_NOT_CONNECTED"
        override val message = "无障碍服务未连接"
        override val hint = "引导用户在系统设置中开启本服务，或检查是否被系统回收"
    }
    data class NodeNotFound(val selectorText: String, val suggestions: List<String>) : BridgeError() {
        override val code = "NODE_NOT_FOUND"
        override val message = "未找到匹配节点：$selectorText"
        override val hint = "候选：${suggestions.joinToString().take(200)}；可放宽 matcher 或先 WaitFor"
        override val retryable = true
    }
    data class NodeStale(val key: String) : BridgeError() {
        override val code = "NODE_STALE"
        override val message = "节点已失效，重绑失败：$key"
        override val hint = "页面可能已跳转；重新 observe() 取新 key"
        override val retryable = true
    }
    data class Ambiguous(val count: Int, val top: List<String>) : BridgeError() {
        override val code = "AMBIGUOUS"
        override val message = "命中 $count 个节点且无法安全消歧"
        override val hint = "加 resourceId / 祖先约束 / ordinal；top=${top.joinToString().take(160)}"
        override val retryable = true
    }
    data class GestureRejected(val reason: String) : BridgeError() {
        override val code = "GESTURE_REJECTED"
        override val message = reason
        override val hint = "检查手势是否落在系统手势区；可改用节点 performAction 或降低连续手势频率"
        override val retryable = true
    }
    data class Unsupported(val feature: String, val minApi: Int) : BridgeError() {
        override val code = "UNSUPPORTED"
        override val message = "$feature 需要 API $minApi+"
        override val hint = "改用降级动作（节点 action / 全局键）"
    }
    data class Timeout(val what: String, val ms: Long) : BridgeError() {
        override val code = "TIMEOUT"
        override val message = "$what 超时 ${ms}ms"
        override val hint = "页面可能卡在加载；可增大超时或先 WaitIdle"
        override val retryable = true
    }
    data class RomBlocked(val rom: String, val detail: String) : BridgeError() {
        override val code = "ROM_BLOCKED"
        override val message = "$rom：$detail"
        override val hint = "切换降级策略；必要时提示用户关闭省电限制/手势导航"
        override val retryable = true
    }
    data class Internal(val detail: String) : BridgeError() {
        override val code = "INTERNAL"
        override val message = detail
        override val hint = "查看 Logcat tag=A11yBridge"
        override val retryable = true
    }
}
