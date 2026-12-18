package dev.a11y.bridge.util

import kotlinx.coroutines.CloseableCoroutineDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import java.security.MessageDigest
import java.util.concurrent.Executors

/** 可插拔日志：宿主可把日志接到自己的文件/上报通道，默认 Logcat。 */
object BridgeLog {
    enum class Level { DEBUG, INFO, WARN, ERROR, OFF }

    var level: Level = Level.INFO
    var sink: (Level, String, String, Throwable?) -> Unit = { lv, tag, msg, tr ->
        when (lv) {
            Level.DEBUG -> android.util.Log.d(tag, msg, tr)
            Level.INFO -> android.util.Log.i(tag, msg, tr)
            Level.WARN -> android.util.Log.w(tag, msg, tr)
            Level.ERROR -> android.util.Log.e(tag, msg, tr)
            Level.OFF -> Unit
        }
    }

    private const val TAG = "A11yBridge"

    fun d(msg: String) = emit(Level.DEBUG, msg, null)
    fun i(msg: String) = emit(Level.INFO, msg, null)
    fun w(msg: String, tr: Throwable? = null) = emit(Level.WARN, msg, tr)
    fun e(msg: String, tr: Throwable? = null) = emit(Level.ERROR, msg, tr)

    private fun emit(lv: Level, msg: String, tr: Throwable?) {
        if (level.ordinal <= lv.ordinal) sink(lv, TAG, msg, tr)
    }
}

fun sha1(input: String): String {
    val bytes = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8))
    val sb = StringBuilder(bytes.size * 2)
    for (b in bytes) {
        val v = b.toInt() and 0xff
        sb.append(Character.forDigit(v ushr 4, 16))
        sb.append(Character.forDigit(v and 0x0f, 16))
    }
    return sb.toString()
}

/**
 * 动态文本（时间、计数、价格）不进 stableKey，只保留「形状」。
 * 严禁把文本内容或其 hashCode 放进来：否则 12:34→12:35 就会让 key 失效。
 */
fun shapeOf(text: String?): String {
    if (text.isNullOrBlank()) return "-"
    val t = text.trim()
    val digitsOnly = t.all { it.isDigit() || it == '.' || it == ',' || it == ':' || it == '%' || it == '-' || it == '+' }
    return (if (digitsOnly) "num" else "str") + ":" + (t.length / 8)
}

fun Int.clamp(lo: Int, hi: Int): Int = if (this < lo) lo else if (this > hi) hi else this

/** 量化到网格，抵抗厂商 ROM 重建节点树时 1~2px 的抖动。 */
fun Int.quantize(grid: Int = 8): Int = (this / grid) * grid

/**
 * 单线程调度器：dump 树、事件合并、动作串行化都在同一线程，避免并发读
 * AccessibilityNodeInfo 造成的节点回收竞态。attach 时创建，detach 时释放。
 */
object BridgeScope {
    private var dispatcher: CloseableCoroutineDispatcher? = null
    private var scope: CoroutineScope? = null

    @Synchronized
    fun open(): CoroutineScope {
        close()
        val d = Executors.newSingleThreadExecutor { r -> Thread(r, "a11y-bridge").apply { isDaemon = true } }
            .asCoroutineDispatcher()
        dispatcher = d
        scope = CoroutineScope(SupervisorJob() + d)
        return scope!!
    }

    @Synchronized
    fun get(): CoroutineScope = scope ?: error("Bridge is not attached. Call AgentBridge / BridgeService first.")

    /** 不带 SupervisorJob 的调度器，供 withContext 使用，保证取消语义来自调用方。 */
    @Synchronized
    fun dispatcher(): CoroutineDispatcher = dispatcher
        ?: error("Bridge is not attached. Call AgentBridge / BridgeService first.")

    /** 把任意 Agent 调用统一切到 a11y-bridge 单线程，杜绝跨线程并发遍历节点树。 */
    suspend fun <T> onBridge(block: suspend CoroutineScope.() -> T): T =
        withContext(dispatcher(), block)

    @Synchronized
    fun close() {
        scope?.cancel()
        scope = null
        dispatcher?.close()
        dispatcher = null
    }
}

/** getprop 的安全读取：带缓存与超时，失败一律降级为 null，不抛给上层。 */
object SystemProps {
    private val cache = HashMap<String, String>()

    suspend fun get(key: String, timeoutMs: Long = 200L): String? =
        synchronized(cache) { cache[key] }?.takeIf { it.isNotEmpty() }
            ?: withContext(Dispatchers.IO) {
                withTimeoutOrNull(timeoutMs) {
                    runCatching {
                        val p = Runtime.getRuntime().exec(arrayOf("/system/bin/getprop", key))
                        val v = p.inputStream.bufferedReader().use { it.readLine()?.trim() }
                        p.destroy()
                        v
                    }.getOrNull()
                }.also { v -> synchronized(cache) { cache[key] = v.orEmpty() } }
            }
}
