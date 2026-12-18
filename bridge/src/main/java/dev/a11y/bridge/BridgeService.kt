package dev.a11y.bridge

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.os.Build
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import dev.a11y.bridge.compat.RomCompat
import dev.a11y.bridge.compat.RomProfile
import dev.a11y.bridge.model.Bounds
import dev.a11y.bridge.tree.RootCandidate
import dev.a11y.bridge.tree.WindowSource
import dev.a11y.bridge.util.BridgeLog
import dev.a11y.bridge.watcher.RawEvent

/**
 * 系统唯一入口。职责刻意保持很薄：
 * 1) 事件立刻拷成 RawEvent 转交（AccessibilityEvent 会被系统复用）；
 * 2) 实现 WindowSource，把多窗口/屏幕/输入法状态提供给 dumper；
 * 3) 按 RomCompat 的动态结果热更新 serviceInfo。
 */
class BridgeService : AccessibilityService(), WindowSource {

    @Volatile private var lastPkg: String? = null
    @Volatile private var lastActivity: String? = null
    @Volatile private var imeVisible = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        AgentBridge.attach(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        // 必须在本线程完成拷贝：事件对象是系统复用的，跨线程持有会读到脏数据
        val pkg = runCatching { event.packageName?.toString() }.getOrNull()
        val cls = runCatching { event.className?.toString() }.getOrNull()
        val type = event.eventType
        val windowId = runCatching { event.windowId }.getOrDefault(-1)
        if (!pkg.isNullOrBlank()) lastPkg = pkg
        if (!cls.isNullOrBlank()) lastActivity = cls
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_WINDOWS_CHANGED
        ) refreshIme()
        AgentBridge.onEvent(RawEvent(type, pkg, cls, windowId, System.currentTimeMillis()))
    }

    override fun onInterrupt() {
        AgentBridge.onInterrupt("onInterrupt")
    }

    override fun onKeyEvent(event: KeyEvent): Boolean = false // 不拦截物理按键

    override fun onUnbind(intent: Intent?): Boolean {
        AgentBridge.detach(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        AgentBridge.detach(this)
        super.onDestroy()
    }

    /** 运行时热更新 flags / eventTypes（RuntimeTuning 探测到 ROM 行为变化时回调）。 */
    internal fun applyServiceInfo(p: RomProfile) {
        val info = serviceInfo ?: return
        info.flags = RomCompat.flagsFor(p)
        info.eventTypes = RomCompat.eventTypesFor(p)
        info.notificationTimeout = p.contentDebounceMs.coerceIn(30L, 500L)
        info.packageNames = null   // 监听全部，包过滤放在 watcher 里做
        serviceInfo = info
        BridgeLog.d("serviceInfo updated: rom=${p.rom}, flags=${info.flags}")
    }

    // ---------- WindowSource ----------

    override fun screen(): Bounds = runCatching {
        if (Build.VERSION.SDK_INT >= 30) {
            val wm = getSystemService(WindowManager::class.java)
            val b = wm.currentWindowMetrics.bounds
            Bounds(b.left, b.top, b.right, b.bottom)
        } else {
            @Suppress("DEPRECATION")
            val dm = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
            Bounds(0, 0, dm.widthPixels, dm.heightPixels)
        }
    }.getOrDefault(Bounds(0, 0, 1080, 1920))

    @Suppress("DEPRECATION")
    override fun rotation(): Int = runCatching {
        (getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.defaultDisplay?.rotation ?: 0
    }.getOrDefault(0)

    override fun density(): Float = resources.displayMetrics.density

    override fun foregroundPackage(): String? {
        val rootPkg = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
        if (!rootPkg.isNullOrBlank()) return rootPkg
        // lastPkg 可能来自被忽略的系统 UI / 通知事件，不能直接拿来当页面包名
        return lastPkg?.takeIf { it !in AgentBridge.config.ignoredPackages }
    }

    override fun lastActivity(): String? = lastActivity

    override fun imeVisible(): Boolean = imeVisible

    override fun candidates(): List<RootCandidate> {
        val wins = runCatching { windows }.getOrNull()
        val out = ArrayList<RootCandidate>(wins?.size?.plus(1) ?: 1)
        if (!wins.isNullOrEmpty()) {
            var ime = false
            for (w in wins) {
                val root = runCatching { w.root }.getOrNull()
                val focused = runCatching { w.isFocused }.getOrDefault(false)
                val active = runCatching { w.isActive }.getOrDefault(false)
                val type = runCatching { w.type }.getOrDefault(AccessibilityWindowInfo.TYPE_APPLICATION)
                val id = runCatching { w.id }.getOrDefault(-1)
                if (type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && active) ime = true
                out += RootCandidate(id, root, type, focused, active)
            }
            imeVisible = ime
        } else {
            // 部分 ROM 关掉 interactive windows 后 windows 为空，退回 rootInActiveWindow
            val root = runCatching { rootInActiveWindow }.getOrNull()
            out += RootCandidate(
                runCatching { root?.windowId }.getOrNull() ?: -1,
                root, AccessibilityWindowInfo.TYPE_APPLICATION, true, true
            )
        }
        return out
    }

    private fun refreshIme() {
        val wins = runCatching { windows }.getOrNull().orEmpty()
        imeVisible = wins.any {
            runCatching { it.type }.getOrDefault(-1) == AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
                    runCatching { it.isActive }.getOrDefault(false)
        }
    }
}
