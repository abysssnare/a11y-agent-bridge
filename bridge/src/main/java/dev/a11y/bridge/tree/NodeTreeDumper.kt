package dev.a11y.bridge.tree

import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import dev.a11y.bridge.BridgeConfig
import dev.a11y.bridge.compat.RuntimeTuning
import dev.a11y.bridge.model.Bounds
import dev.a11y.bridge.model.NodeActions
import dev.a11y.bridge.model.PageSnapshot
import dev.a11y.bridge.model.SemanticRole
import dev.a11y.bridge.model.UiNode
import dev.a11y.bridge.util.quantize
import dev.a11y.bridge.util.sha1
import dev.a11y.bridge.util.shapeOf
import java.util.ArrayDeque

/** dumper 只依赖这个窄接口，便于脱离 Service 做单测 / 录屏回放。 */
interface WindowSource {
    fun screen(): Bounds
    fun rotation(): Int
    fun density(): Float
    fun foregroundPackage(): String?
    fun lastActivity(): String?
    fun imeVisible(): Boolean
    fun candidates(): List<RootCandidate>
}

data class RootCandidate(
    val windowId: Int,
    val root: AccessibilityNodeInfo?,
    val type: Int,
    val focused: Boolean,
    val active: Boolean
)

/**
 * 把 AccessibilityNodeInfo 树映射成不可变的 PageSnapshot。
 *
 * 三条硬约束：
 * 1. 绝不把 AccessibilityNodeInfo 存进快照（系统随时回收，跨线程必炸）；
 * 2. 每次动作前重新 dump，定位靠 stableKey 重绑，不靠缓存节点；
 * 3. 有预算：节点数 / 深度 / 耗时三重截断，WebView 与 Compose 长列表不会拖垮 ANR。
 */
class NodeTreeDumper(
    private val source: WindowSource,
    private val tuning: RuntimeTuning,
    private val config: BridgeConfig
) {
    private class Frame(
        val node: AccessibilityNodeInfo,
        val parentKey: String?,
        val parentStructural: String?,
        val parentRole: SemanticRole,
        val depth: Int,
        val path: String,
        val seg: String,
        val webDepth: Int
    )

    private data class Raw(
        val structuralKey: String,
        val key: String,
        val resourceId: String?,
        val className: String?,
        val text: String?,
        val desc: String?,
        val hint: String?,
        val role: SemanticRole,
        val bounds: Bounds,
        val boundsNorm: Bounds,
        val visible: Boolean,
        val clickable: Boolean,
        val longClickable: Boolean,
        val scrollable: Boolean,
        val editable: Boolean,
        val checkable: Boolean,
        val checked: Boolean,
        val enabled: Boolean,
        val focused: Boolean,
        val password: Boolean,
        val redacted: Boolean,
        val actionMask: Int
    )

    fun dump(): PageSnapshot {
        val start = SystemClock.elapsedRealtime()
        val p = tuning.profile
        val maxNodes = config.nodeBudget ?: p.maxNodes
        val budgetMs = config.dumpTimeoutMs ?: p.dumpTimeoutMs
        val grid = config.keyGrid ?: p.keyBoundsGrid
        val screen = source.screen()
        val ime = runCatching { source.imeVisible() }.getOrDefault(false)
        val candidates = runCatching { source.candidates() }.getOrDefault(emptyList())
        val main = pickMain(candidates)
        val root = main?.root
        // 包名必须来自当前节点树，不能用「最近一次事件」的包名：系统 UI/通知事件会污染它，
        // 进而让 structuralKey 的前缀与 UiNode.packageName 抖动、重绑失效。
        val pkg = runCatching { root?.packageName?.toString() }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: source.foregroundPackage().orEmpty()

        if (root == null) {
            tuning.onRootMissing()
            return emptySnapshot(start, pkg, screen, ime, p.rom.name)
        }
        tuning.onRootOk()

        val windowId = main.windowId
        val queue = ArrayDeque<Frame>()
        queue.addLast(Frame(root, null, null, SemanticRole.ROOT, 0, "root", "root", 0))

        val rawNodes = ArrayList<UiNode>(minOf(maxNodes, 256))
        val childrenMap = HashMap<String, MutableList<String>>()
        var ordinal = 1
        var truncated = false
        var webBudget = p.webViewMaxNodes

        while (queue.isNotEmpty()) {
            if (rawNodes.size >= maxNodes || SystemClock.elapsedRealtime() - start > budgetMs) {
                truncated = true
                break
            }
            val f = queue.removeFirst()

            // WebView DOM 可能上千节点：只保留可交互 / 有文本 / 有描述的节点。
            if (f.webDepth > 0) {
                webBudget--
                if (webBudget <= 0) { truncated = true; continue }
            }

            val raw = read(f, screen, pkg, windowId, grid) ?: continue
            val meaningful = raw.clickable || raw.editable || raw.scrollable ||
                    raw.text != null || raw.desc != null
            // WebView DOM 容器本身不进快照，但它的子节点必须继续遍历，
            // 否则一个无文本的 <div> 就会把整棵子树吃掉。
            val keep = f.webDepth == 0 || (raw.visible && meaningful)

            val role = if (f.parentRole == SemanticRole.LIST && raw.role == SemanticRole.TEXT && raw.clickable)
                SemanticRole.LIST_ITEM else raw.role

            val node: UiNode? = if (keep) {
                val n = UiNode(
                    key = raw.key,
                    structuralKey = raw.structuralKey,
                    ordinal = ordinal++,
                    parentKey = f.parentKey,
                    childKeys = emptyList(),          // 后置填充
                    depth = f.depth,
                    path = f.path,
                    packageName = pkg,
                    windowId = windowId,
                    resourceId = raw.resourceId,
                    className = raw.className,
                    text = raw.text,
                    contentDescription = raw.desc,
                    hintText = raw.hint,
                    role = role,
                    bounds = raw.bounds,
                    boundsNorm = raw.boundsNorm,
                    clickable = raw.clickable,
                    longClickable = raw.longClickable,
                    scrollable = raw.scrollable,
                    editable = raw.editable,
                    checkable = raw.checkable,
                    checked = raw.checked,
                    enabled = raw.enabled,
                    focused = raw.focused,
                    visible = raw.visible,
                    password = raw.password,
                    redacted = raw.redacted,
                    actionMask = raw.actionMask,
                    structureHash = ""                // 后置计算
                )
                rawNodes.add(n)
                f.parentKey?.let { childrenMap.getOrPut(it) { ArrayList(4) }.add(n.key) }
                n
            } else null

            if (f.depth >= p.maxDepth) continue
            enqueueChildren(
                f,
                parentKey = node?.key ?: f.parentKey,   // 快照里的父子关系挂到最近保留祖先
                parentStructural = raw.structuralKey,   // structuralKey 必须沿真实树路径算，与 findLive 一致
                parentRole = role,
                rawRole = raw.role,
                queue = queue
            )
        }

        // 自底向上补 childKeys 与子树指纹；同时剔除指向被截断子树的引用。
        val knownKeys = rawNodes.mapTo(HashSet(rawNodes.size)) { it.key }
        val hashes = HashMap<String, String>(rawNodes.size)
        for (i in rawNodes.indices.reversed()) {
            val n = rawNodes[i]
            val kids = childrenMap[n.key].orEmpty().filter { it in knownKeys }
            val h = sha1(
                n.structuralKey + "|" + n.role + "|" + n.actionMask + "|" + n.checked + "|" +
                        kids.joinToString(",") { hashes[it].orEmpty() }
            )
            hashes[n.key] = h
            rawNodes[i] = n.copy(childKeys = kids, structureHash = h)
        }

        val signature = rawNodes.filter {
            it.visible && (it.interactive || !it.text.isNullOrBlank() || !it.contentDescription.isNullOrBlank())
        }
        // 含文本短哈希、不含坐标：文本更新算「页面变了」，纯滚动不算。
        val structureFingerprint = sha1(signature.joinToString(";") {
            val content = sha1(it.text.orEmpty() + it.contentDescription.orEmpty()).take(6)
            "${it.structuralKey}:${it.role}:${it.actionMask}:${it.checked}:${it.focused}:$content"
        })
        val layoutFingerprint = sha1(signature.joinToString(";") {
            "${it.structuralKey}:${it.boundsNorm.left.quantize(16)},${it.boundsNorm.top.quantize(16)}," +
                    "${it.boundsNorm.width.quantize(16)},${it.boundsNorm.height.quantize(16)}"
        })

        return PageSnapshot(
            id = "p_${System.currentTimeMillis()}_${structureFingerprint.take(8)}",
            timestamp = System.currentTimeMillis(),
            packageName = pkg,
            activityName = runCatching { source.lastActivity() }.getOrNull(),
            windowId = windowId,
            screen = screen,
            rotation = runCatching { source.rotation() }.getOrDefault(0),
            density = runCatching { source.density() }.getOrDefault(1f),
            imeVisible = ime,
            rom = p.rom.name,
            structureFingerprint = structureFingerprint,
            layoutFingerprint = layoutFingerprint,
            nodes = rawNodes,
            rootKey = rawNodes.firstOrNull()?.key,
            truncated = truncated,
            dumpDurationMs = SystemClock.elapsedRealtime() - start
        )
    }

    /** 抽出入队逻辑：被 WebView 过滤掉的节点也要把 children 继续排进 BFS 队列。 */
    private fun enqueueChildren(
        f: Frame,
        parentKey: String?,
        parentStructural: String,
        parentRole: SemanticRole,
        rawRole: SemanticRole,
        queue: ArrayDeque<Frame>
    ) {
        val children = safe<List<AccessibilityNodeInfo>>(emptyList()) {
            (0 until f.node.childCount).mapNotNull { i -> f.node.getChild(i) }
        }
        val counters = HashMap<String, Int>()
        for (child in children) {
            val cls = safe("View") { child.className?.toString()?.substringAfterLast('.') ?: "View" }
            val idx = counters[cls] ?: 0
            counters[cls] = idx + 1
            val seg = "$cls#$idx"
            val nextWebDepth = if (rawRole == SemanticRole.WEB_VIEW || f.webDepth > 0) f.webDepth + 1 else 0
            queue.addLast(
                Frame(child, parentKey, parentStructural, parentRole, f.depth + 1,
                    "${f.path}/$seg", seg, nextWebDepth)
            )
        }
    }

    private fun pickMain(candidates: List<RootCandidate>): RootCandidate? {
        val apps = candidates.filter {
            it.root != null && (it.type == AccessibilityWindowInfo.TYPE_APPLICATION || it.type == 0)
        }
        val ranked = apps.sortedByDescending { (if (it.focused) 2 else 0) + (if (it.active) 1 else 0) }
        return ranked.firstOrNull() ?: candidates.firstOrNull { it.root != null }
    }

    private fun read(f: Frame, screen: Bounds, pkg: String, windowId: Int, grid: Int): Raw? {
        val n = f.node
        val className = safe<String?>(null) { n.className?.toString() }
        val resourceId = safe<String?>(null) { n.viewIdResourceName }
        val rawText = safe<String?>(null) { n.text?.toString() }
        val rawDesc = safe<String?>(null) { n.contentDescription?.toString() }
        val rawHint = if (Build.VERSION.SDK_INT >= 26) safe<String?>(null) { n.hintText?.toString() } else null
        val password = safe(false) { n.isPassword }

        val (cleanText, redacted) = Semantics.redact(
            Semantics.clean(rawText, config.maxTextLength),
            password, resourceId, rawHint, config.redactRules
        )
        val text = cleanText
        val desc = Semantics.clean(rawDesc, config.maxTextLength)
        val hint = Semantics.clean(rawHint, config.maxTextLength)

        val rect = Rect()
        safe(Unit) { n.getBoundsInScreen(rect) }
        val bounds = Semantics.rectToBounds(rect)
        val boundsNorm = bounds.normalized(screen)

        val clickable = safe(false) { n.isClickable }
        val longClickable = safe(false) { n.isLongClickable }
        val scrollable = safe(false) { n.isScrollable }
        val editable = safe(false) { n.isEditable }
        val checkable = safe(false) { n.isCheckable }
        val checked = safe(false) { n.isChecked }
        val enabled = safe(true) { n.isEnabled }
        val focused = safe(false) { n.isFocused }
        val visible = Semantics.visible(n, bounds, screen, tuning.profile.trustVisibleToUser)
        val actions = safe(0) { n.actions }
        val actionMask = mapActions(actions) or (if (checkable) NodeActions.CHECK else 0)
        val role = Semantics.role(n, className, resourceId, isRoot = f.depth == 0)

        val structural = listOf(
            pkg, windowId.toString(), f.parentStructural.orEmpty(), f.seg,
            if (tuning.profile.viewIdsReliable) resourceId.orEmpty() else ""
        ).joinToString("|")
        val sKey = "s_" + sha1(structural).take(12)
        val contentSig = buildString {
            append(role).append('|')
            append(bounds.left.quantize(grid)).append(',').append(bounds.top.quantize(grid))
            append(',').append(bounds.width.quantize(grid)).append(',').append(bounds.height.quantize(grid))
            append('|').append(checked).append('|').append(enabled)
            if (tuning.profile.keyUsesTextShape) append('|').append(shapeOf(text)).append(shapeOf(desc))
        }
        val key = "$sKey-${sha1(contentSig).take(6)}"

        return Raw(
            structuralKey = sKey, key = key, resourceId = resourceId, className = className,
            text = text, desc = desc, hint = hint, role = role, bounds = bounds, boundsNorm = boundsNorm,
            visible = visible, clickable = clickable, longClickable = longClickable,
            scrollable = scrollable, editable = editable, checkable = checkable, checked = checked,
            enabled = enabled, focused = focused, password = password, redacted = redacted,
            actionMask = actionMask
        )
    }

    private fun mapActions(a: Int): Int {
        var m = 0
        if (a and AccessibilityNodeInfo.ACTION_CLICK != 0) m = m or NodeActions.CLICK
        if (a and AccessibilityNodeInfo.ACTION_LONG_CLICK != 0) m = m or NodeActions.LONG_CLICK
        if (a and AccessibilityNodeInfo.ACTION_SCROLL_FORWARD != 0 ||
            a and AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD != 0
        ) m = m or NodeActions.SCROLL
        if (a and AccessibilityNodeInfo.ACTION_SET_TEXT != 0) m = m or NodeActions.SET_TEXT
        if (a and AccessibilityNodeInfo.ACTION_FOCUS != 0) m = m or NodeActions.FOCUS
        if (a and AccessibilityNodeInfo.ACTION_EXPAND != 0) m = m or NodeActions.EXPAND
        return m
    }

    private fun emptySnapshot(
        start: Long, pkg: String, screen: Bounds, ime: Boolean, rom: String
    ) = PageSnapshot(
        id = "p_${System.currentTimeMillis()}_EMPTY",
        timestamp = System.currentTimeMillis(),
        packageName = pkg, activityName = null, windowId = -1,
        screen = screen, rotation = 0, density = 1f, imeVisible = ime, rom = rom,
        structureFingerprint = "EMPTY", layoutFingerprint = "EMPTY",
        nodes = emptyList(), rootKey = null, truncated = false,
        dumpDurationMs = SystemClock.elapsedRealtime() - start
    )

    /**
     * 按 stableKey 的结构部分，在「当前」节点树上重新取回一个可 performAction 的活节点。
     * 这是 resolve 与节点动作之间的桥：快照不可执行，活节点不可缓存。
     */
    fun findLive(key: String): AccessibilityNodeInfo? {
        val wanted = key.substringBefore('-')
        val p = tuning.profile
        val main = pickMain(runCatching { source.candidates() }.getOrDefault(emptyList())) ?: return null
        val root = main.root ?: return null
        val pkg = runCatching { root.packageName?.toString() }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: source.foregroundPackage().orEmpty()

        fun structural(parent: String, seg: String, id: String?): String =
            "s_" + sha1(
                listOf(pkg, main.windowId.toString(), parent, seg,
                    if (p.viewIdsReliable) id.orEmpty() else "").joinToString("|")
            ).take(12)

        val rootId = safe<String?>(null) { root.viewIdResourceName }
        if (structural("", "root", rootId) == wanted) return root

        val queue = ArrayDeque<LiveFrame>()
        queue.addLast(LiveFrame(root, structural("", "root", rootId), "root", 0))
        var visited = 0
        while (queue.isNotEmpty() && visited++ < 4096) {
            val f = queue.removeFirst()
            if (f.depth >= p.maxDepth) continue
            val children = safe<List<AccessibilityNodeInfo>>(emptyList()) {
                (0 until f.node.childCount).mapNotNull { i -> f.node.getChild(i) }
            }
            val counters = HashMap<String, Int>()
            for (child in children) {
                val cls = safe("View") { child.className?.toString()?.substringAfterLast('.') ?: "View" }
                val idx = counters[cls] ?: 0
                counters[cls] = idx + 1
                val seg = "$cls#$idx"
                val id = safe<String?>(null) { child.viewIdResourceName }
                val sKey = structural(f.structuralKey, seg, id)
                if (sKey == wanted) return child
                queue.addLast(LiveFrame(child, sKey, "${f.path}/$seg", f.depth + 1))
            }
        }
        return null
    }

    private class LiveFrame(
        val node: AccessibilityNodeInfo,
        val structuralKey: String,
        val path: String,
        val depth: Int
    )

    private inline fun <T> safe(default: T, block: () -> T): T =
        try { block() } catch (_: Throwable) { default }
}
