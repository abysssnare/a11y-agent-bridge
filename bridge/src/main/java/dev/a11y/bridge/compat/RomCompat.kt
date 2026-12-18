package dev.a11y.bridge.compat

import android.accessibilityservice.AccessibilityServiceInfo
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import dev.a11y.bridge.util.SystemProps

enum class Rom {
    AOSP, MIUI, HYPEROS, EMUI, HARMONYOS, COLOROS, ORIGINOS,
    ONEUI, OXYGENOS, FLYME, UNKNOWN
}

data class Insets(val left: Int = 0, val right: Int = 0, val top: Int = 0, val bottom: Int = 0)

/**
 * 一组经验默认值。原则：ROM 只作为「初始猜测」，真正生效的策略由
 * RuntimeTuning 依据运行时成功率动态微调；宿主可整体覆盖。
 */
data class RomProfile(
    val rom: Rom,
    val contentDebounceMs: Long = 140L,
    val idleWindowMs: Long = 380L,
    val maxEventsPerSecond: Int = 12,
    val trustVisibleToUser: Boolean = true,
    val viewIdsReliable: Boolean = true,
    val retrieveInteractiveWindows: Boolean = true,
    val includeNotImportantViews: Boolean = true,
    val maxNodes: Int = 600,
    val maxDepth: Int = 40,
    val dumpTimeoutMs: Long = 700L,
    val webViewMaxNodes: Int = 120,
    val keyBoundsGrid: Int = 8,
    val keyUsesTextShape: Boolean = false,
    val rebindScoreThreshold: Int = 150,
    val safeInset: Insets = Insets(left = 24, right = 24, top = 24, bottom = 64),
    val minGestureIntervalMs: Long = 90L,
    val multiFingerOk: Boolean = true,
    val preferNodeActionOverGesture: Boolean = false,
    val gestureTimeoutMs: Long = 3_000L,
    val doubleTapGapMs: Long = 140L,
    val scrollDurationMs: Long = 350L,
    val imePasteFallback: Boolean = true,
    val rootRetryMs: Long = 120L
)

object RomCompat {
    /** 同步快速判定：onServiceConnected 立即需要一份可用配置。 */
    fun detectFast(): Rom {
        val m = Build.MANUFACTURER.orEmpty().lowercase()
        val b = Build.BRAND.orEmpty().lowercase()
        val s = "$m $b ${Build.DISPLAY.orEmpty().lowercase()}"
        return when {
            listOf("xiaomi", "redmi", "poco").any { s.contains(it) } -> Rom.MIUI
            listOf("huawei", "honor").any { s.contains(it) } -> Rom.EMUI
            s.contains("oppo") || s.contains("realme") -> Rom.COLOROS
            s.contains("vivo") || s.contains("iqoo") -> Rom.ORIGINOS
            s.contains("samsung") -> Rom.ONEUI
            s.contains("oneplus") -> Rom.OXYGENOS
            s.contains("meizu") -> Rom.FLYME
            s.contains("google") || s.contains("android") -> Rom.AOSP
            else -> Rom.UNKNOWN
        }
    }

    /** 异步精修：读系统属性区分 MIUI/HyperOS、EMUI/HarmonyOS、ColorOS/OxygenOS。 */
    suspend fun refine(base: Rom): Rom = when (base) {
        Rom.MIUI -> {
            // ro.miui.* 在 MIUI 与 HyperOS 上都存在，不能拿它区分；优先看 HyperOS 专属属性
            val hyper = SystemProps.get("ro.build.version.hyperos")
                ?: SystemProps.get("ro.build.version.miui")?.takeIf { it.contains("hyper", true) }
            if (hyper != null) Rom.HYPEROS else Rom.MIUI
        }
        Rom.EMUI ->
            if (SystemProps.get("ro.harmony.os.version") != null ||
                SystemProps.get("ro.build.version.harmonyos") != null
            ) Rom.HARMONYOS else Rom.EMUI
        Rom.OXYGENOS ->
            if (SystemProps.get("ro.build.version.opporom") != null) Rom.COLOROS else Rom.OXYGENOS
        else -> base
    }

    fun profile(rom: Rom): RomProfile = when (rom) {
        Rom.MIUI, Rom.HYPEROS -> RomProfile(
            rom = rom,
            contentDebounceMs = 180L,
            idleWindowMs = 450L,
            maxEventsPerSecond = 10,
            keyBoundsGrid = 16,
            rebindScoreThreshold = 130,
            safeInset = Insets(left = 40, right = 40, top = 24, bottom = 96),
            minGestureIntervalMs = 140L,
            rootRetryMs = 160L,
            dumpTimeoutMs = 800L
        )
        Rom.EMUI, Rom.HARMONYOS -> RomProfile(
            rom = rom,
            contentDebounceMs = 220L,
            idleWindowMs = 520L,
            maxEventsPerSecond = 8,
            trustVisibleToUser = false,        // 部分版本 isVisibleToUser 误报 false
            viewIdsReliable = false,           // resourceId 常为空，定位别只靠 id
            includeNotImportantViews = true,
            keyBoundsGrid = 16,
            keyUsesTextShape = true,
            rebindScoreThreshold = 120,
            safeInset = Insets(left = 48, right = 48, top = 24, bottom = 110),
            minGestureIntervalMs = 180L,
            multiFingerOk = false,
            preferNodeActionOverGesture = true, // dispatchGesture 被系统拦时优先 performAction
            gestureTimeoutMs = 4_000L,
            rootRetryMs = 200L
        )
        Rom.COLOROS, Rom.ORIGINOS -> RomProfile(
            rom = rom,
            contentDebounceMs = 160L,
            idleWindowMs = 420L,
            minGestureIntervalMs = 130L,
            safeInset = Insets(left = 36, right = 36, top = 24, bottom = 88),
            keyBoundsGrid = 12,
            rootRetryMs = 150L
        )
        Rom.ONEUI -> RomProfile(
            rom = rom,
            contentDebounceMs = 120L,
            safeInset = Insets(left = 28, right = 28, top = 24, bottom = 72),
            minGestureIntervalMs = 100L
        )
        Rom.OXYGENOS, Rom.AOSP -> RomProfile(rom = rom)
        Rom.FLYME -> RomProfile(rom = rom, contentDebounceMs = 180L, minGestureIntervalMs = 140L)
        Rom.UNKNOWN -> RomProfile(
            rom = rom,
            trustVisibleToUser = false,
            viewIdsReliable = false,
            keyUsesTextShape = true,
            rebindScoreThreshold = 120
        )
    }

    fun flagsFor(p: RomProfile): Int {
        var f = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_REQUEST_ENHANCED_WEB_ACCESSIBILITY
        if (p.retrieveInteractiveWindows) f = f or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        if (p.includeNotImportantViews) f = f or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        return f
    }

    fun eventTypesFor(p: RomProfile): Int =
        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                AccessibilityEvent.TYPE_WINDOWS_CHANGED or
                AccessibilityEvent.TYPE_VIEW_SCROLLED or
                AccessibilityEvent.TYPE_VIEW_CLICKED or
                AccessibilityEvent.TYPE_VIEW_FOCUSED or
                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED or
                AccessibilityEvent.TYPE_VIEW_SELECTED
}

/**
 * 运行时自适应。厂商硬编码表只能猜个大概：真正决定是否走手势、
 * 是否关掉 interactive windows 的，是这台机器此刻的成功率。
 */
class RuntimeTuning(initial: RomProfile) {
    @Volatile
    var profile: RomProfile = initial
        private set

    /** profile 变化后由 BridgeService 重新 setServiceInfo。 */
    var onProfileChanged: ((RomProfile) -> Unit)? = null

    private var gestureFailStreak = 0
    private var nodeActionFailStreak = 0
    private var rootMissStreak = 0

    @Synchronized
    fun onGestureResult(success: Boolean) {
        gestureFailStreak = if (success) 0 else gestureFailStreak + 1
        if (gestureFailStreak >= 3 && !profile.preferNodeActionOverGesture) {
            update(profile.copy(preferNodeActionOverGesture = true))
            gestureFailStreak = 0
        } else if (gestureFailStreak >= 2) {
            update(profile.copy(minGestureIntervalMs = (profile.minGestureIntervalMs + 60L).coerceAtMost(400L)))
        }
    }

    @Synchronized
    fun onNodeActionResult(success: Boolean) {
        nodeActionFailStreak = if (success) 0 else nodeActionFailStreak + 1
        if (nodeActionFailStreak >= 4 && profile.preferNodeActionOverGesture) {
            update(profile.copy(preferNodeActionOverGesture = false))
            nodeActionFailStreak = 0
        }
    }

    @Synchronized
    fun onRootMissing() {
        rootMissStreak++
        if (rootMissStreak == 2 && profile.retrieveInteractiveWindows) {
            // 某些 ROM 开 interactive windows 后 rootInActiveWindow 反而为空
            update(profile.copy(retrieveInteractiveWindows = false))
        }
        if (rootMissStreak >= 4) {
            update(profile.copy(rootRetryMs = (profile.rootRetryMs + 80L).coerceAtMost(400L)))
        }
    }

    @Synchronized
    fun onRootOk() { rootMissStreak = 0 }

    /** 供 ROM 精修 / 宿主显式覆盖使用。 */
    @Synchronized
    fun override(next: RomProfile) = update(next)

    private fun update(next: RomProfile) {
        profile = next
        onProfileChanged?.invoke(next)
    }
}
