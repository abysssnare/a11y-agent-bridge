package dev.a11y.bridge

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import dev.a11y.bridge.agent.AgentApi
import dev.a11y.bridge.compat.RomCompat
import dev.a11y.bridge.compat.RomProfile
import dev.a11y.bridge.compat.RuntimeTuning
import dev.a11y.bridge.gesture.GestureInjector
import dev.a11y.bridge.locator.NodeLocator
import dev.a11y.bridge.tree.NodeTreeDumper
import dev.a11y.bridge.util.BridgeLog
import dev.a11y.bridge.util.BridgeScope
import dev.a11y.bridge.watcher.PageStateWatcher
import dev.a11y.bridge.watcher.RawEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 宿主配置。建议在 attach 前 configure()；带 var 的字段多数支持热更新，
 * romProfileOverride 改变后需重新走一次 attach 或调用 applyServiceInfo。
 */
data class BridgeConfig(
    var maxTextLength: Int = 120,
    /** 额外脱敏规则，例如 Regex("\\d{16,19}") 屏蔽银行卡号。 */
    var redactRules: List<Regex> = emptyList(),
    var ignoredPackages: Set<String> = emptySet(),
    var nodeBudget: Int? = null,
    var keyGrid: Int? = null,
    var dumpTimeoutMs: Long? = null,
    var gestureTimeoutMs: Long? = null,
    var observeIdleTimeoutMs: Long = 3_000L,
    var postActionIdleMs: Long = 1_200L,
    var observeCharBudget: Int = 6_000,
    var maxDiffItems: Int = 20,
    var logLevel: BridgeLog.Level = BridgeLog.Level.INFO,
    var romProfileOverride: RomProfile? = null
)

/**
 * 全局门面：组装各层、暴露连接状态、提供权限引导。
 * 只持有 Service 引用（本身就是 Context），不持有 Activity，避免泄漏。
 */
object AgentBridge {

    private val _connected = MutableStateFlow(false)
    val connected = _connected.asStateFlow()

    /** 各层持有同一实例，configure 就地改字段才能热更新；不要 copy() 替换。 */
    val config: BridgeConfig = BridgeConfig()

    @Volatile private var apiRef: AgentApi? = null
    @Volatile private var watcherRef: PageStateWatcher? = null
    @Volatile private var serviceRef: BridgeService? = null

    fun configure(block: BridgeConfig.() -> Unit) {
        config.apply(block)
        BridgeLog.level = config.logLevel
    }

    internal fun attach(service: BridgeService) {
        // 系统可能用新 Service 实例重连，必须无条件清理上一轮状态
        watcherRef?.stop("reattached")
        _connected.value = false
        apiRef = null
        watcherRef = null
        serviceRef = null
        BridgeScope.close()

        BridgeLog.level = config.logLevel
        val scope = BridgeScope.open()

        val fastRom = RomCompat.detectFast()
        val initialProfile = config.romProfileOverride ?: RomCompat.profile(fastRom)
        val tuning = RuntimeTuning(initialProfile)
        tuning.onProfileChanged = { p -> runCatching { service.applyServiceInfo(p) } }

        val locator = NodeLocator(tuning)
        val dumper = NodeTreeDumper(service, tuning, config)
        val injector = GestureInjector(service, service, dumper, locator, tuning, config)
        val watcher = PageStateWatcher(dumper, locator, tuning, config)
        val api = AgentApi(watcher, injector, config) { _connected.value }

        apiRef = api
        watcherRef = watcher
        serviceRef = service
        _connected.value = true

        runCatching { service.applyServiceInfo(initialProfile) }
        watcher.start()

        // 系统属性精修 ROM 判定（MIUI→HyperOS、EMUI→HarmonyOS 等）
        scope.launch {
            val refined = RomCompat.refine(fastRom)
            if (refined != fastRom) {
                BridgeLog.i("ROM refined: $fastRom -> $refined")
                tuning.override(config.romProfileOverride ?: RomCompat.profile(refined))
            }
        }
        BridgeLog.i("attached, rom=$fastRom, flags=${RomCompat.flagsFor(initialProfile)}")
    }

    internal fun detach(service: BridgeService) {
        if (serviceRef !== service) return
        watcherRef?.stop("service detached")
        _connected.value = false
        apiRef = null
        watcherRef = null
        serviceRef = null
        BridgeScope.close()
        BridgeLog.i("detached")
    }

    internal fun onEvent(raw: RawEvent) { watcherRef?.onEvent(raw) }
    internal fun onInterrupt(reason: String) { watcherRef?.interrupt(reason) }

    fun api(): AgentApi = apiRef
        ?: error("无障碍服务未连接。请先在系统设置开启，再调用 AgentBridge.api()")
    fun apiOrNull(): AgentApi? = apiRef
    fun isServiceConnected(): Boolean = _connected.value

    /** 只判断「已启用列表」，真实可用以 connected / isServiceConnected() 为准。 */
    fun isEnabledInSettings(context: Context): Boolean {
        val raw = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        }.getOrNull() ?: return false
        val cn = ComponentName(context, BridgeService::class.java)
        return raw.split(':').any {
            it.equals(cn.flattenToString(), true) || it.equals(cn.flattenToShortString(), true)
        }
    }

    /** 打开系统无障碍设置；失败时退到应用详情页。各厂商二级入口由用户手动进入。 */
    fun openAccessibilitySettings(context: Context): Boolean {
        val primary = runCatching {
            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
        if (primary) return true
        return runCatching {
            val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(i)
            true
        }.getOrDefault(false)
    }
}
