@file:Suppress("unused", "UNUSED_PARAMETER", "UNUSED_VARIABLE")

package example

// 示意代码：放在 example/ 目录，不在 Gradle sourceSet 中，不参与编译。
// 真实接入时把这几行复制进宿主 App / 你的 Agent Runtime 即可。

import dev.a11y.bridge.AgentBridge
import dev.a11y.bridge.agent.AgentObservation
import dev.a11y.bridge.model.ActionResult
import dev.a11y.bridge.model.ActionSpec
import dev.a11y.bridge.model.BridgeError
import dev.a11y.bridge.model.KeyTarget
import dev.a11y.bridge.model.SelectorTarget
import dev.a11y.bridge.model.selector
import dev.a11y.bridge.model.selectorTarget

class AgentLoopExample {

    /** 一步 Agent 循环：观察 → LLM 决策 → 执行 → 结果回灌。 */
    suspend fun step(goal: String, history: String = ""): Pair<String, ActionResult> {
        if (!AgentBridge.isServiceConnected()) {
            error("无障碍服务未连接：先调用 AgentBridge.openAccessibilitySettings(context) 引导用户开启")
        }
        val api = AgentBridge.api()

        // 1) 观察：obs.text 是 LLM 友好的紧凑页面树，可直接拼 prompt
        val obs: AgentObservation = api.observe(stable = true)
        val prompt = buildPrompt(goal, history, obs.text)

        // 2) 决策：把 LLM 返回的 JSON 解析成 ActionSpec
        val action: ActionSpec = decide(prompt, obs)

        // 3) 执行：ActionResult 自带前后指纹、diff 与可决策错误
        var result = api.act(action)
        result = recover(api, action, result)

        // 4) 回灌，下一轮 LLM 看到「上一动作 + 页面变化」
        val feedback = "上一步：${result.toAgentText()}\n变化：${result.diff.changed.take(5).joinToString { it.field }}"
        return feedback to result
    }

    /** 连续动作示例：搜索框输入 → 等待结果 → 点第一个条目。 */
    suspend fun searchAndOpen(keyword: String): List<ActionResult> {
        val api = AgentBridge.api()
        return api.actAll(
            listOf(
                ActionSpec.Click(SelectorTarget(dev.a11y.bridge.model.byId("et_search"))),
                ActionSpec.InputText(
                    target = SelectorTarget(dev.a11y.bridge.model.byId("et_search")),
                    text = keyword
                ),
                ActionSpec.WaitFor(
                    selector { role(dev.a11y.bridge.model.SemanticRole.LIST); scrollable() },
                    timeoutMs = 6_000L
                ),
                ActionSpec.Click(
                    selectorTarget(selector {
                        role(dev.a11y.bridge.model.SemanticRole.LIST_ITEM)
                        clickable()
                        nth(0)
                    })
                )
            ),
            stopOnError = true
        )
    }

    // ---- 以下为占位：替换成你自己的 LLM 客户端 ----

    private fun buildPrompt(goal: String, history: String, page: String): String = """
        目标：$goal
        历史：$history
        当前页面（nN 为节点序号，k= 为稳定 key，坐标为 0..1000 归一化）：
        $page
        输出一个动作，例如：{"act":"click","key":"s_..."} / {"act":"input","text":"..."} / {"act":"back"}
    """.trimIndent()

    private fun decide(prompt: String, obs: AgentObservation): ActionSpec {
        // val json = llm.complete(prompt)
        // return ActionSpecParser.parse(json, obs.snapshot)
        // 示意：取页面里第一个可点击节点
        val first = obs.snapshot.nodes.firstOrNull { it.clickable && it.visible }
            ?: return ActionSpec.WaitIdle(2_000L)
        return ActionSpec.Click(KeyTarget(first.key))
    }

    private suspend fun recover(
        api: dev.a11y.bridge.agent.AgentApi,
        action: ActionSpec,
        failed: ActionResult
    ): ActionResult = when (failed.error) {
        is BridgeError.NodeStale, is BridgeError.NodeNotFound -> {
            // 页面跳了：重新观察，用语义 selector 再试一次，而不是拿旧 key 硬点
            api.observe(stable = true)
            api.act(
                ActionSpec.Click(
                    selectorTarget(selector { textContains("继续"); clickable() })
                )
            )
        }
        is BridgeError.GestureRejected, is BridgeError.RomBlocked -> {
            api.act(ActionSpec.WaitIdle(1_500L))
            api.act(action)
        }
        is BridgeError.Ambiguous -> failed      // 交给 LLM 收紧 selector
        is BridgeError.Timeout -> failed        // 页面可能还在加载，下一轮再观察
        else -> failed
    }

}
