# a11y-agent-bridge

面向 Agent 的 Android **无障碍自动化桥接库模块**。把 `AccessibilityNodeInfo` 节点树映射为不可变、可序列化、可定位的页面结构，并在这之上提供手势注入、页面状态监听与厂商 ROM 兼容。

> 与 Shizuku / ADB 方案的关系：Shizuku 能力更强，但首次初始化要开无线调试或连电脑，门槛高。无障碍服务是系统内置路径，用户只需在「设置 → 无障碍」里开启一次，无需 Root、无需 PC、无需开发者选项。**它仍然需要用户手动授权一次**，本库把这一步做成了引导 API，并让授权之后的全部操作可程序化。

---

## 一、它解决的四件事

1. **节点树 → 页面结构**：`PageSnapshot` + `UiNode`，带语义角色、动作位、0..1000 归一化坐标、结构指纹、稳定 key。
2. **稳定定位**：Selector DSL + 打分排序 + `stableKey` 分层 + 页面重建后的**重绑**（rebind），不缓存任何 `AccessibilityNodeInfo`。
3. **手势注入**：`dispatchGesture` 与节点 `performAction` 双通道自动降级，串行化、避开系统手势区、超时可控；文本输入兼容 `ACTION_SET_TEXT` 与剪贴板粘贴。
4. **状态监听**：把 ROM 的事件风暴去抖成「页面切换 / 内容变化 / 稳定空闲」三类信号，用结构指纹把纯滚动噪声单独标记。

---

## 二、设计原则

| 原则 | 做法 |
| --- | --- |
| 快照纯值化 | `UiNode` 不含任何系统节点引用；动作前一律重新 dump + `findLive()` 取活节点 |
| key 分层 | `structuralKey`（路径+id+兄弟序号）最稳，`key` 另加内容短签名；动态文本只取「形状」不进 key |
| 坐标设备无关 | Agent 下发 0..1000 归一化坐标，注入时再换算像素并按 ROM 内缩 |
| 能力探测优先 | ROM 表只给初值，`RuntimeTuning` 按手势/节点动作/取根成功率动态改策略 |
| 有预算 | 节点数、深度、耗时三重截断；WebView 子树单独限额，避免 ANR |
| 可解释失败 | 错误分 `NODE_STALE / NODE_NOT_FOUND / AMBIGUOUS / GESTURE_REJECTED / ROM_BLOCKED / TIMEOUT`，带 hint 与候选建议 |

---

## 三、目录

```
bridge/src/main/java/dev/a11y/bridge/
├── BridgeService.kt        AccessibilityService 入口 + WindowSource
├── AgentBridge.kt          全局门面、BridgeConfig、权限引导
├── model/                  页面/节点/Selector/动作/错误模型
├── tree/                   NodeTreeDumper + 语义推断/脱敏
├── locator/                NodeLocator（定位、重绑、失配建议）
├── gesture/                GestureInjector（点击/滑动/输入/全局键）
├── watcher/                PageStateWatcher（去抖、稳定帧、waitFor）
├── compat/                 RomCompat + RomProfile + RuntimeTuning
├── agent/                  AgentApi、SnapshotSerializer（JSON / 紧凑文本 / diff）
└── util/                   日志、哈希、单线程作用域、getprop
example/                    示意代码，不在 sourceSet，不参与编译
AUDIT.md                    静态审查报告（问题清单、修复记录、保留取舍）
```

---

## 四、接入

### 1. 依赖与 Manifest

把 `bridge` 作为 library module 引入宿主工程；`AndroidManifest.xml` 会合并出 `BridgeService` 声明，宿主**不需要**再写 service。

- `minSdk = 24`（`dispatchGesture` / `canPerformGestures` 自 24 起）
- `compileSdk = 34`，JDK 17，Kotlin 1.9.x，AGP 8.1.x（可按本地环境调整）
- 无第三方重依赖：`androidx.core` + `kotlinx-coroutines`，JSON 用系统自带 `org.json`

### 2. 引导用户开启

```kotlin
if (!AgentBridge.isServiceConnected()) {
    // isEnabledInSettings 只判断「已启用列表」，真实可用以 isServiceConnected() 为准
    AgentBridge.openAccessibilitySettings(context)   // 跳系统无障碍设置
}
```

MIUI / HyperOS：设置 → 更多设置 → 无障碍 → 已下载的服务；EMUI / HarmonyOS：辅助功能 → 无障碍；ColorOS / OriginOS：其他设置 → 无障碍。部分 ROM 会杀后台，建议同时引导用户把宿主加入电池白名单/自启动。

### 3. 配置（建议在 Service 连接前）

```kotlin
AgentBridge.configure {
    observeCharBudget = 8000
    maxTextLength = 100
    ignoredPackages = setOf("com.android.systemui")
    redactRules = listOf(Regex("""\d{16,19}"""))   // 银行卡号等额外脱敏
    logLevel = BridgeLog.Level.DEBUG
    // romProfileOverride = RomCompat.profile(Rom.EMUI).copy(minGestureIntervalMs = 240L)
}
```

`BridgeService` 由系统在用户开启后自动连接，无需手动 startService。

---

## 五、Agent 循环

```kotlin
val api = AgentBridge.api()

// 1) 观察：直接把 text 塞进 LLM prompt
val obs = api.observe(stable = true)
println(obs.text)

// 2) 动作：key / selector / 坐标三种目标
val r1 = api.act(ActionSpec.Click(KeyTarget("s_1a2b3c4d5e6-9f0a1b")))
val r2 = api.act(ActionSpec.InputText(
    target = SelectorTarget(byId("et_phone")),
    text = "13800138000"
))
val r3 = api.act(ActionSpec.WaitFor(
    selector { textContains("登录"); clickable() },
    timeoutMs = 8_000
))

// 3) 结果自带前后 diff，可回灌给 LLM 判断是否继续
println(r3.toAgentText())
// OK WaitFor | page=changed +12 -3 ~5 | 812ms
```

`obs.text` 示例（无文本的纯容器被折叠）：

```
# com.example.app/.MainActivity fp=a1b2c3d4 rom=MIUI ime=false rot=0 nodes=137
n1 ROOT 0,0-1000,1000 k=s_9ab...-1f2e
  n2 TOOLBAR "购物车" 0,0-1000,90 k=s_...
    n3 BUTTON "返回" [click] 20,20-90,80 k=s_...
  n4 LIST 0,90-1000,900 k=s_...
    n5 LIST_ITEM "¥29.9 拿铁" [click] 20,100-980,200 k=s_...
    n6 INPUT hint="手机号" [edit] 20,240-980,320 k=s_...
    n7 BUTTON "登录" [click] 120,760-880,840 k=s_...
```

需要全量结构化数据时用 `api.observe(includeJson = true).json`；需要回放/外部服务时用 `SnapshotSerializer.toJson(snap)`。

### Selector 速查

```kotlin
byKey("s_...")                     // 最稳，来自上一帧快照
byText("登录") / byId("btn_login") / byDesc("返回") / byRole(SemanticRole.INPUT)
byText("确认", TextMode.CONTAINS)
selector {
    textContains("加入"); role(SemanticRole.BUTTON); clickable()
    under { resourceId("rv_goods") }   // 限定在某个容器内
    nth(1)                             // 多命中取第 2 个
}
```

多命中按分数排序；同分且条件过宽时返回 `AMBIGUOUS` 并附 top 候选，让 Agent 收紧条件而不是乱点。

### 动作一览

`Click` / `LongClick` / `DoubleTap` / `TapPoint` / `Swipe` / `Scroll` / `InputText` / `GlobalKey(BACK|HOME|RECENTS|…)` / `CustomGesture` / `WaitFor` / `WaitIdle`。

`ScrollDirection.DOWN` = 手指向上滑、查看下方内容；`UP` 反之。优先对可滚动节点发 `ACTION_SCROLL_*`，失败再退手势滑动。

---

## 六、厂商 ROM 兼容

`RomCompat` 提供初始经验值，`RuntimeTuning` 依据运行时成功率自动微调；宿主可用 `romProfileOverride` 整体覆盖。

| 差异 | 表现 | 策略 |
| --- | --- | --- |
| 事件风暴 | RecyclerView 滚动每秒几十个 CONTENT_CHANGED | 去抖 + 最长 1s 强制出帧 + 结构指纹区分滚动 |
| `isVisibleToUser` 不可信 | EMUI 部分版本误报 false | 改用纯几何可见判定 |
| resourceId 缺失 | 定位只能靠文本/路径 | key 弱化 id 依赖，重绑阈值放宽 |
| `dispatchGesture` 被拦 | 手势回调 onCancelled | 连续失败 3 次自动切节点动作优先 |
| interactive windows | 开启后 `rootInActiveWindow` 反为空 | 连续取根失败自动关掉该 flag 并热更新 serviceInfo |
| 系统手势区 | 边缘点击被返回手势吞掉 | 坐标按 ROM 内缩；连续手势最小间隔 |
| 文本输入失效 | Flutter / Compose / WebView 不响应 setText | 剪贴板 + `ACTION_PASTE`，用完还原剪贴板 |

---

## 七、已知限制（务必读）

- **仍需用户授权一次**，且可能被系统在省电/内存回收后断开；用 `AgentBridge.connected` 监听并在断开时重新引导。
- `activityName` 来自最近一次窗口事件的 `className`，**不保证是精确 Activity**；系统没有可靠 API 直接取。
- API 23 及以下只能用节点 `performAction` 与全局键，无手势注入；模块 `minSdk=24`。
- 系统锁屏、安全支付页、`FLAG_SECURE` 窗口、主动检测并拒绝无障碍的银行/支付类 App，可能返回空树或拒绝动作。**本库不提供任何绕过手段**，如需这类场景请回到 Shizuku/ADB 方案并自行评估合规性。
- Android 14 起应用可用 `accessibilityDataSensitive` 标记敏感视图；本库默认对 `isPassword`、id/hint 含敏感词的字段脱敏，密码文本不会进入快照。
- 浏览器 WebView 内部 DOM 受系统 Web 无障碍实现影响，节点可能被裁剪（有预算保护，快照会标 `truncated`）。
- 剪贴板粘贴会短暂占用剪贴板，代码里会在 800ms 后恢复原内容。
- 手势是**按坐标**注入的，分屏/折叠屏/多窗口时 `screen()` 取当前窗口指标，横竖屏切换后建议重新 `observe()`。

---

## 八、合规边界

仅用于**本人设备**上的辅助操作、UI 自动化测试与 Agent 研究。默认不在库内做任何网络上传；日志、快照 JSON 是否外发由宿主决定。请勿用于绕过验证码、批量营销、窃取凭据或读取他人设备内容。

---

## 九、未编译验证 · 首次集成自检清单

本模块按可直接落地的源码编写，**未在沙盒内执行 Gradle 编译**（按你的要求留给你本地验证）。首次 `assembleDebug` 建议按下面顺序核对：

1. AGP / Kotlin / Gradle / JDK 版本是否与宿主工程一致（`build.gradle.kts`、`gradle-wrapper.properties`）。
2. `compileSdk` ≥ 34（用到 `WindowManager.currentWindowMetrics`、`GLOBAL_ACTION_TAKE_SCREENSHOT` 等 API）；若降到 33，删掉截屏分支或加条件编译。
3. `BridgeService` 的 `android:exported="true"` + `BIND_ACCESSIBILITY_SERVICE` 在 Android 12+ 必需；`strings.xml` 与 `res/xml/accessibility_service_config.xml` 是否随 library 合并进宿主。
4. `SystemProps` 走 `/system/bin/getprop`；若目标 ROM 禁用该命令，会得到 `UNKNOWN` profile（不影响运行，只是策略变保守）。
5. `Dispatchers.Main.immediate` 依赖 `kotlinx-coroutines-android`；`GestureResultCallback` 的覆盖签名如与你本地 SDK 有出入，按编译提示调整可空性。
6. `buildMap`、`ArrayDeque`、`withTimeoutOrNull` 需要 Kotlin 1.5+；若用更老版本，替换为 `mutableMapOf` 写法。
7. 真机验证顺序：开启服务 → `api.observe()` 看紧凑树 → `Click(KeyTarget(...))` → `InputText` → 进一个长列表验证滚动去抖 → 最后再跑 ROM 专属机型。
