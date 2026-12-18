package dev.a11y.bridge.agent

import dev.a11y.bridge.model.NodeDelta
import dev.a11y.bridge.model.PageSnapshot
import dev.a11y.bridge.model.SemanticRole
import dev.a11y.bridge.model.SnapshotDiff
import dev.a11y.bridge.model.UiNode
import dev.a11y.bridge.util.quantize
import org.json.JSONArray
import org.json.JSONObject

data class CompactPage(val text: String, val truncated: Boolean, val emitted: Int, val total: Int)

object SnapshotSerializer {

    /** 全量 JSON，供宿主持久化 / 回放 / 传给外部 Agent 服务。 */
    fun toJson(snap: PageSnapshot): JSONObject = JSONObject().apply {
        put("id", snap.id)
        put("ts", snap.timestamp)
        put("pkg", snap.packageName)
        putOpt("activity", snap.activityName)
        put("windowId", snap.windowId)
        put("rom", snap.rom)
        put("rotation", snap.rotation)
        put("imeVisible", snap.imeVisible)
        put("structureFingerprint", snap.structureFingerprint)
        put("layoutFingerprint", snap.layoutFingerprint)
        put("screen", JSONArray(listOf(snap.screen.left, snap.screen.top, snap.screen.right, snap.screen.bottom)))
        put("truncated", snap.truncated)
        put("nodes", JSONArray().also { arr -> snap.nodes.forEach { arr.put(nodeJson(it)) } })
    }

    private fun nodeJson(n: UiNode) = JSONObject().apply {
        put("n", n.ordinal)
        put("key", n.key)
        put("structuralKey", n.structuralKey)
        putOpt("parent", n.parentKey)
        put("children", JSONArray(n.childKeys))
        put("depth", n.depth)
        put("path", n.path)
        putOpt("id", n.resourceId)
        putOpt("cls", n.className)
        putOpt("text", n.text)
        putOpt("desc", n.contentDescription)
        putOpt("hint", n.hintText)
        put("role", n.role.name)
        put("bounds", JSONArray(listOf(n.bounds.left, n.bounds.top, n.bounds.right, n.bounds.bottom)))
        put("boundsNorm", JSONArray(listOf(n.boundsNorm.left, n.boundsNorm.top, n.boundsNorm.right, n.boundsNorm.bottom)))
        put("actions", n.actionMask)
        put("flags", JSONObject().apply {
            put("clickable", n.clickable)
            put("longClickable", n.longClickable)
            put("scrollable", n.scrollable)
            put("editable", n.editable)
            put("checked", n.checked)
            put("enabled", n.enabled)
            put("focused", n.focused)
            put("visible", n.visible)
            put("password", n.password)
            put("redacted", n.redacted)
        })
        put("structureHash", n.structureHash)
    }

    /**
     * 给 LLM 看的紧凑树：折叠无文本容器、保留 ordinal / key / 归一化坐标 / 可交互标记。
     * 字符预算内按树序输出，超出的标 truncated，不会静默丢关键节点。
     */
    fun compact(snap: PageSnapshot, charBudget: Int): CompactPage {
        val header = buildString {
            append("# ").append(snap.packageName)
            snap.activityName?.let { append('/').append(it.substringAfterLast('.')) }
            append(" fp=").append(snap.structureFingerprint.take(8))
            append(" rom=").append(snap.rom)
            append(" ime=").append(snap.imeVisible)
            append(" rot=").append(snap.rotation)
            append(" nodes=").append(snap.nodes.size)
            if (snap.truncated) append(" [DUMP_TRUNCATED]")
            append('\n')
        }

        val candidates = snap.nodes.filter { n ->
            n.visible && (n.interactive || !n.text.isNullOrBlank() || !n.contentDescription.isNullOrBlank() ||
                    n.role in setOf(
                        SemanticRole.WEB_VIEW, SemanticRole.DIALOG, SemanticRole.LIST,
                        SemanticRole.SCROLL_CONTAINER, SemanticRole.INPUT, SemanticRole.NAV_BAR
                    ))
        }
        val lines = ArrayList<String>(candidates.size + 2)
        var used = header.length
        var emitted = 0
        var cut = false
        for (n in candidates) {
            val line = render(n) + "\n"
            if (used + line.length > charBudget) { cut = true; break }
            lines.add(line)
            used += line.length
            emitted++
        }
        val tail = if (cut) "\n# ... ${candidates.size - emitted} nodes omitted (raise observeCharBudget)\n" else ""
        return CompactPage(header + lines.joinToString("") + tail, cut || snap.truncated, emitted, snap.nodes.size)
    }

    private fun render(n: UiNode): String = buildString {
        append("  ".repeat(n.depth.coerceAtMost(8)))
        append('n').append(n.ordinal).append(' ')
        append(n.role.name)
        val label = when {
            !n.text.isNullOrBlank() -> "\"${n.text.take(48)}\""
            !n.contentDescription.isNullOrBlank() -> "desc=\"${n.contentDescription.take(32)}\""
            !n.hintText.isNullOrBlank() -> "hint=\"${n.hintText.take(32)}\""
            !n.resourceId.isNullOrBlank() -> "id=${n.resourceId.substringAfterLast('/')}"
            else -> ""
        }
        if (label.isNotEmpty()) append(' ').append(label)
        val flags = mutableListOf<String>()
        if (n.clickable) flags += "click"
        if (n.longClickable) flags += "long"
        if (n.scrollable) flags += "scroll"
        if (n.editable) flags += "edit"
        if (n.checkable) flags += if (n.checked) "checked" else "unchecked"
        if (!n.enabled) flags += "disabled"
        if (n.password || n.redacted) flags += "redacted"
        if (flags.isNotEmpty()) append(" [").append(flags.joinToString(",")).append(']')
        append(' ').append(n.boundsNorm.left).append(',').append(n.boundsNorm.top)
        append('-').append(n.boundsNorm.right).append(',').append(n.boundsNorm.bottom)
        append(" k=").append(n.key)
    }

    /** 用 structuralKey 对齐两帧（页面重建后也能对齐），输出结构化差异。 */
    fun diff(before: PageSnapshot, after: PageSnapshot, maxItems: Int): SnapshotDiff {
        val b = keyed(before.nodes)
        val a = keyed(after.nodes)
        val added = ArrayList<NodeDelta>()
        val removed = ArrayList<NodeDelta>()
        val changed = ArrayList<NodeDelta>()
        var overflow = false

        for ((k, n) in a) {
            val old = b[k]
            if (old == null) {
                added += NodeDelta(k, n.ordinal, "node", null, "added", n.label)
            } else {
                if (old.text != n.text) changed += NodeDelta(k, n.ordinal, "text", old.text, n.text, n.label)
                if (old.contentDescription != n.contentDescription)
                    changed += NodeDelta(k, n.ordinal, "desc", old.contentDescription, n.contentDescription, n.label)
                if (old.checked != n.checked)
                    changed += NodeDelta(k, n.ordinal, "checked", old.checked.toString(), n.checked.toString(), n.label)
                if (old.focused != n.focused)
                    changed += NodeDelta(k, n.ordinal, "focus", old.focused.toString(), n.focused.toString(), n.label)
                if (old.role != n.role)
                    changed += NodeDelta(k, n.ordinal, "role", old.role.name, n.role.name, n.label)
                val moved = old.boundsNorm.top.quantize(16) != n.boundsNorm.top.quantize(16) ||
                        old.boundsNorm.left.quantize(16) != n.boundsNorm.left.quantize(16)
                if (moved) changed += NodeDelta(k, n.ordinal, "bounds", null, null, n.label)
            }
        }
        for ((k, n) in b) {
            if (k !in a) removed += NodeDelta(k, n.ordinal, "node", "removed", null, n.label)
        }

        fun cap(list: List<NodeDelta>): List<NodeDelta> =
            if (list.size > maxItems) {
                overflow = true
                list.take(maxItems)
            } else list

        return SnapshotDiff(
            added = cap(added),
            removed = cap(removed),
            changed = cap(changed),
            truncated = overflow
        )
    }

    /** 同一 structuralKey 可能对应多个兄弟节点，用出现序号消歧。 */
    private fun keyed(nodes: List<UiNode>): Map<String, UiNode> = buildMap {
        nodes.groupBy { it.structuralKey }.forEach { (k, list) ->
            list.forEachIndexed { i, n -> put("$k#$i", n) }
        }
    }
}

private fun JSONObject.putOpt(key: String, value: Any?) = put(key, value ?: JSONObject.NULL)
