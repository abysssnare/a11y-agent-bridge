package dev.a11y.bridge.tree

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import dev.a11y.bridge.model.Bounds
import dev.a11y.bridge.model.SemanticRole
import dev.a11y.bridge.util.clamp

object Semantics {

    /** 文本清洗：去不可见字符、折叠空白、限长，避免 LLM token 被长文本吃光。 */
    fun clean(raw: CharSequence?, maxLen: Int): String? {
        if (raw == null) return null
        var s = raw.toString().map { ch ->
            if (ch == '\u00A0' || (Character.isISOControl(ch) && ch != '\n' && ch != '\t')) ' ' else ch
        }.joinToString("")
        s = s.replace(Regex("\\s+"), " ").trim()
        if (s.isEmpty()) return null
        if (s.length > maxLen) s = s.take(maxLen) + "…"
        return s
    }

    /**
     * 脱敏。默认规则：isPassword、id/hint 含敏感词、宿主自定义正则（银行卡/手机号等）。
     * 返回 (可展示文本, 是否被脱敏)。
     */
    fun redact(
        text: String?,
        password: Boolean,
        resourceId: String?,
        hint: String?,
        customRules: List<Regex>
    ): Pair<String?, Boolean> {
        if (text == null) return null to false
        val idHint = "${resourceId.orEmpty()} ${hint.orEmpty()}".lowercase()
        val sensitiveWord = listOf("password", "passwd", "pwd", "pincode", "pin_code", "secret", "cvv", "验证码", "密码")
            .any { idHint.contains(it) }
        val ruleHit = customRules.any { it.containsMatchIn(text) }
        if (password || sensitiveWord || ruleHit) return "••••" to true
        return text to false
    }

    fun role(
        node: AccessibilityNodeInfo,
        className: String?,
        resourceId: String?,
        isRoot: Boolean
    ): SemanticRole {
        if (isRoot) return SemanticRole.ROOT
        val cls = className?.substringAfterLast('.')?.lowercase().orEmpty()
        val id = resourceId?.substringAfterLast('/')?.lowercase().orEmpty()
        val editable = safeBool { node.isEditable }
        val checkable = safeBool { node.isCheckable }
        val clickable = safeBool { node.isClickable } || safeBool { node.isLongClickable }
        val scrollable = safeBool { node.isScrollable }

        return when {
            cls.contains("webview") -> SemanticRole.WEB_VIEW
            cls.contains("edittext") || cls.contains("textinput") || editable -> SemanticRole.INPUT
            cls.contains("checkbox") || id.contains("checkbox") -> SemanticRole.CHECKBOX
            cls.contains("switch") || cls.contains("toggle") -> SemanticRole.SWITCH
            cls.contains("radiobutton") -> SemanticRole.RADIO
            cls.contains("recyclerview") || cls.contains("listview") || cls.contains("gridview") -> SemanticRole.LIST
            cls.contains("scrollview") || cls.contains("viewpager") || cls.contains("horizontal") -> SemanticRole.SCROLL_CONTAINER
            cls.contains("tablayout") || id.contains("tab") -> SemanticRole.TAB
            cls.contains("progress") -> SemanticRole.PROGRESS
            cls.contains("toolbar") || cls.contains("actionbar") -> SemanticRole.TOOLBAR
            cls.contains("bottomnavigation") || cls.contains("navigationview") -> SemanticRole.NAV_BAR
            cls.contains("dialog") || cls.contains("popup") -> SemanticRole.DIALOG
            cls.contains("button") || id.containsAny("btn", "button", "submit", "login", "send", "confirm") -> SemanticRole.BUTTON
            scrollable -> SemanticRole.SCROLL_CONTAINER
            checkable -> SemanticRole.TOGGLE
            clickable -> SemanticRole.BUTTON
            cls.contains("imageview") || cls.contains("image") -> SemanticRole.IMAGE
            cls.contains("textview") -> SemanticRole.TEXT
            else -> SemanticRole.UNKNOWN
        }
    }

    /** 部分 ROM 的 isVisibleToUser 不可信，改为纯几何判定。 */
    fun visible(node: AccessibilityNodeInfo, bounds: Bounds, screen: Bounds, trustFlag: Boolean): Boolean {
        val geometric = !bounds.empty &&
                bounds.intersects(screen) &&
                bounds.width * bounds.height >= 16 &&
                bounds.overlapRatio(screen) > 0f
        if (!trustFlag) return geometric
        val flag = safeBool { node.isVisibleToUser }
        return geometric && (flag || bounds.overlapRatio(screen) > 0.35f)
    }

    fun rectToBounds(r: Rect): Bounds = Bounds(r.left, r.top, r.right, r.bottom)

    /** 把归一化坐标换算回像素，并避开系统手势区。 */
    fun toPixel(
        xNorm: Float, yNorm: Float, screen: Bounds,
        insetLeft: Int, insetRight: Int, insetTop: Int, insetBottom: Int
    ): Pair<Int, Int> {
        val w = screen.width.coerceAtLeast(1)
        val h = screen.height.coerceAtLeast(1)
        val minX = screen.left + insetLeft
        val maxX = screen.right - insetRight
        val minY = screen.top + insetTop
        val maxY = screen.bottom - insetBottom
        val x = (screen.left + (xNorm / 1000f) * w).toInt().clamp(minX, maxX.coerceAtLeast(minX))
        val y = (screen.top + (yNorm / 1000f) * h).toInt().clamp(minY, maxY.coerceAtLeast(minY))
        return x to y
    }

    private inline fun safeBool(block: () -> Boolean): Boolean = try { block() } catch (_: Throwable) { false }
    private fun String.containsAny(vararg words: String) = words.any { contains(it) }
}
