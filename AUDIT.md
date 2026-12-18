# 静态暴力审查报告

范围：`bridge/` 全部 Kotlin 源码、Gradle 配置、Manifest/资源、README 与 example 示意代码，共约 3000 行。
方法：逐文件精读 + 机械扫描（import 位置/未使用、括号平衡、符号引用计数）+ 跨文件一致性核对（structuralKey 生成路径、指纹语义、线程模型、API 常量）。**未编译、未真机验证**，按你的要求留给你本地跑。

结论：**初版有 9 个会导致错误行为或竞态的硬伤，已全部修掉**；另有若干误导性设计、死代码与工程配置问题，部分已修，部分作为取舍保留并在下面列明。

---

## P0 · 已修（会导致错点、丢节点、白等或竞态）

1. **跨线程并发读节点树，违背模块自己的设计原则**
   `AgentApi.observe/act`、`GestureInjector.doubleTap`、`PageStateWatcher.refresh` 从调用者线程直接 `dumper.dump()` / `findLive()` / `performAction`，而 watcher 的 publish 在 BridgeScope 单线程上也在遍历同一棵 `AccessibilityNodeInfo` 树。系统随时回收节点 → 竞态崩溃或读到脏数据。
   修：`BridgeScope` 暴露 `dispatcher()` 与 `onBridge{}`；`AgentApi` 两个入口整体切到单线程；`PageStateWatcher.onEvent` 只投递 `RawEvent`，状态与 dump 全在 `handle()` 里跑，非 volatile 的 `pendingJob/stableJob` 不再跨线程读写。

2. **rebind 会把滚动后的列表项绑错**
   `NodeLocator.rebind` 对 `structuralKey` 相同直接短路返回 900 分，但列表滚动/内容替换时同一结构位置已是另一条内容 → 点错条目。
   修：去掉短路，`structuralKey` 相等只作为 +300 分参与打分竞争，仍要过 `rebindScoreThreshold`；完整 key 相等才允许 1000 分直接返回。

3. **"形状"里混进了文本 hash**
   `shapeOf()` 把 `t.hashCode()` 与首尾字符写进结果，而它用于 `keyUsesTextShape` ROM 的 stableKey 内容签名 → `12:34→12:35` 就让 key 失效，与"动态文本不进 key"的宣称直接矛盾。
   修：只返回 `num|str:长度桶`。

4. **WebView 子树被容器吃掉**
   `NodeTreeDumper` 对 WebView 内不可见/无文本/不可交互的节点 `continue`，连带跳过了 children 入队。DOM 里一个无文本 `<div>` 就会让整棵子树从快照消失。
   修：改为 `keep` 判定，节点本身不进快照但 `enqueueChildren()` 仍把 children 排进 BFS；`parentKey` 挂到最近保留祖先，`parentStructural` 仍沿真实树路径传递，保证与 `findLive()` 的 structuralKey 计算一致。

5. **结构指纹不含文本，动作"看起来没生效"**
   `structureFingerprint` 只拼 `structuralKey/role/actionMask/checked`。`InputText`、计数器更新、勾选后指纹不变 → `ActionResult.pageChanged=false`、`publish` 判不出内容变化，而 diff 里却显示 `~N`，Agent 会误判动作失败。
   修：指纹加入文本+描述的短哈希与 `focused`（仍不含坐标，纯滚动依旧只变 `layoutFingerprint`）；`AgentApi` 再用 `!diff.empty` 兜底。

6. **waitIdle 白等超时**
   原实现盲等 `PageEvent.Stable`，但被 `maxEventsPerSecond` 限速丢掉的事件只更新 `lastEventAt`、不会触发 publish/scheduleStable → 没有 Stable 事件可达，固定等满 `postActionIdleMs`（默认 1.2s），每个无反馈动作都被拖慢。
   修：按「距最后事件超过 `idleWindowMs`」判定 + 短轮询，返回前 `refresh()` 一帧保证新鲜，不再依赖事件是否发出。

7. **lastPkg 被系统 UI/通知事件污染**
   `BridgeService` 用最近任意事件的包名更新 `lastPkg`，`ignoredPackages` 只在 watcher 层过滤事件，不影响 `lastPkg`。污染后 `UiNode.packageName` 和 structuralKey 前缀抖动，重绑失效。
   修：`dump()`/`findLive()` 优先取当前 `main.root.packageName`；`foregroundPackage()` 兜底时过滤掉忽略包。

8. **configure() 热更新是假的**
   原用 `config.copy()` 整体替换实例，但各层在 attach 时已持有旧 config 引用 → 注释宣称的"多数字段支持热更新"完全不生效。
   修：`config` 改为 `val` 单一实例，`configure` 就地 `apply`，各层共享同一对象。

9. **点击/长按手势路径可能是零长度**
   `dispatchTap` 用归一化 `+0.5f` 做微移，在部分屏宽换算成像素后与起点相同 → `Path` 长度为 0，手势可能被系统拒绝或点击无响应。
   修：`buildPath` 先换算到像素再去重，全同点时强制 `+1px`；单点/两点点击与长按都覆盖。

---

## P1 · 已修（误导性行为、死代码、健壮性）

10. 坐标输入（`PointHit`）点击后仍用**点击前**的快照找可编辑节点 → 改用 `dumper.dump()` 新帧；非编辑节点现在明确报 `目标节点不可编辑`，不再伪装成 "setText 与粘贴均失败"。
11. `NodeActions.CHECK` 定义了却从未置位，`hasAction(CHECK)` 恒 false → `read()` 里按 `checkable` 补位。
12. `Semantics.clean` 用 `Char.isISOControl()`（Kotlin 版本相关）→ 换成 `Character.isISOControl()`。
13. `redact` 的敏感词裸 `pin` 会误伤 `pinned`/`spin` → 改为 `pincode`/`pin_code`。
14. `RomCompat.refine` 用 `ro.miui.os.version.name` 区分 HyperOS，但该属性 MIUI 也有 → 小米全被判成 HyperOS（策略同值所以没造成实际偏差）；改为优先 `ro.build.version.hyperos`。
15. `RuntimeTuning` 的 streak 计数跨线程无保护 → 状态更新方法加 `@Synchronized`。
16. 删掉死代码 `timed()`、`Float.clamp`；`ShapeOf` 注释改成如实描述。

---

## P2 / 保留的取舍与未修项（需要你知情，不是遗漏）

- **`doubleTapGapMs`、`rootRetryMs` 仍是"配置但没接线"的字段**：双击间隔走 `ActionSpec.gapMs`；取根失败只调 profile 降速，没有真正的重试调度。要启用得改 `GestureInjector.doubleTap` 与 watcher 的取根路径，属于功能扩展而非 bug，保留。
- **边缘点击不可达**：`Semantics.toPixel` 按 ROM `safeInset` 内缩，Agent 下发 (0,0) 实际落在 (40,24) 左右。这是避开系统手势区的取舍；分屏/折叠屏/横竖屏切换后仍建议重新 `observe()`。
- **几何可见性**：`trustVisibleToUser=false` 的 ROM 上，弹窗后面的背景节点仍会被判可见并进入快照；`Selector` 默认 `requireVisible=true` 无法区分"被遮挡"。如需精确处理要引入窗口层级 z-order，本版没做。
- **Ambiguous 判定偏窄**：只有"单 matcher + 同分 + 未指定 ordinal"才报 `AMBIGUOUS`；两个以上 matcher 多命中时直接取最高分，可能误点。建议 Agent 侧靠 `Found.candidates` 自行消歧。
- **结构指纹含文本后，"内容变了"与"页面变了"合流**：`PageEvent.WindowChanged` 也会由纯文本更新触发（因为 `pageChanged` 判据就是指纹变化）。`ContentChanged.scrollOnly` 仍可区分滚动。若你要严格区分"跳转"，得单独引入 activity/window 变化判据。
- **`GestureDescription.Builder.addStroke` 部分失败**：多指手势中途抛异常会 break，已添加的 stroke 仍会注入。属于降级行为，未改。
- **`pasteViaClipboard` 还原剪贴板延迟 800ms**：期间服务被销毁，Handler 仍持主线程 looper 执行还原；剪贴板会有短暂占用，README 已注明。
- **`SystemProps` 的 `Runtime.exec` 不可取消**：`withTimeoutOrNull` 超时后进程可能仍在跑，`getprop` 本身很快，风险可忽略。
- **`consumer-rules.pro` 的 `-keep` 面偏宽**（保留整个 model/agent 包），无害但可按需收紧。
- **根目录有 `gradle/wrapper/gradle-wrapper.properties` 但没有 `gradlew` 与 `gradle-wrapper.jar`**：作为 module 引入宿主工程完全无影响；若想把这个目录当独立工程打开，需要自己补 wrapper 二进制或在宿主里构建。
- **`example/` 不在 sourceSet**：示意代码不参与编译，仅供复制粘贴，里面的 `decide()` 是占位 LLM 客户端。

---

## 编译前补充自检（接 README 第九节）

1. `BridgeScope.onBridge` 用 `withContext(dispatcher(), block)`，`return@onBridge` 是 lambda 隐式标签；若你改写成内联封装，注意标签会变。
2. `Character.isISOControl(ch)` 需要 JDK `java.lang.Character`，Android 全版本可用。
3. `NodeTreeDumper.enqueueChildren` 是私有普通方法（非 inline），`Frame` 是私有内部类；若做单测 mock `WindowSource`，注意 `findLive` 与 `dump` 的 structuralKey 现在都优先取 `root.packageName`。
4. `structureFingerprint` 现在含文本短哈希，任何依赖"指纹稳定"的回放/录制数据都会与旧版不兼容。
5. `PageStateWatcher.waitIdle` 不再发出对 `Stable` 事件的依赖，但仍会 emit `Stable` 供外部订阅者观察空闲帧。
6. 真机优先验证顺序不变：开启服务 → `observe()` → `Click(KeyTarget)` → `InputText`（重点看 Flutter/Compose/WebView 的 setText 降级）→ 长列表滚动去抖 → 最后跑 ROM 专属机型。
