package net.ankio.ledger.assistant

import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.StreamingMode
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Part
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** 一轮运行的结果；卡片已在运行过程中通过回调交给本地页面。 */
data class AssistantResult(
    val status: String,
    val explanation: String = "",
    val error: String = "",
    /** 诊断码：异常简单类名，仅失败时展示，方便远程定位问题。 */
    val detail: String = "",
)

/**
 * 一轮对话的编排：构造 Agent、限定预算、收集本地卡片、把纯文本解释回传。
 * 每轮使用独立 ADK 会话，历史只以“用户问题 + 受控状态”的摘要重新注入。
 */
class AssistantRuntime(
    private val queryService: AssistantQueryService,
    private val transport: AssistantTransport,
) {
    suspend fun run(
        baseUrl: String,
        apiKey: String,
        model: String,
        question: String,
        history: List<Pair<String, String>> = emptyList(),
        previous: JSONObject? = null,
        /** 用户在澄清卡上点选的候选条件。 */
        selection: JSONObject? = null,
        onCard: (JSONObject) -> Unit,
        /** 解释文本的增量回调，用于页面边生成边显示。 */
        onText: (String) -> Unit = {},
        /** 本轮最后一次查询的继承条件，由调用方随轮次保存。 */
        onCarry: (JSONObject) -> Unit = {},
        /** 条件有多个匹配时回传候选。 */
        onChoice: (JSONObject) -> Unit = {},
    ): AssistantResult {
        val toolsUsed = AtomicInteger(0)
        var lastStatus = "ok"
        var localAnswer = ""
        // 内容类问题（吃了什么、买了什么）只用文字回答；即使模型为了归纳去调统计工具，
        // 也不把卡片交给页面。条件仍在本地合并，因此追问继承不受影响。
        val suppressCards = isContentQuestion(question)
        val tools = AssistantTools.all(
            queryService, previous,
            onCard = { card -> if (!suppressCards) onCard(card) },
            onCarry = onCarry,
            selection = selection,
            onChoice = onChoice,
            onResult = { name, result ->
                lastStatus = result.getString("status")
                localAnswer = when {
                    lastStatus != "ok" -> result.optString("message")
                    name == "ledger_list" -> listAnswer(result.getJSONObject("card"))
                    suppressCards -> "请按商户或分类重新询问账单明细。"
                    else -> ""
                }
            },
        ).map { tool ->
            object : com.google.adk.kt.tools.FunctionTool(tool.name, tool.description) {
                override fun declaration() = tool.declaration()
                override suspend fun execute(ctx: com.google.adk.kt.tools.ToolContext, args: Map<String, Any?>): Any {
                    // 工具调用次数硬上限：超出后不再查账，直接回不可用。
                    if (toolsUsed.incrementAndGet() > MAX_TOOL_CALLS) return mapOf("status" to "unavailable")
                    return tool.execute(ctx, args)
                }
            }
        }
        val agent = LlmAgent.builder()
            .name(AGENT_NAME)
            .model(AssistantModel(transport, baseUrl, apiKey, model, tools.map { it.declaration() }, onText))
            .instruction(AssistantPrompt.INSTRUCTION)
            .tools(tools)
            .build()
        val runner = InMemoryRunner(agent, APP_NAME)
        try {
            val sessionId = UUID.randomUUID().toString()
            runner.sessionService.createSession(SessionKey(APP_NAME, USER_ID, sessionId))
            val prompt = replay(history, question)
            // 45 秒总预算覆盖所有模型请求与工具调用；取消时由调用方取消协程。
            val events = withTimeout(TIMEOUT_MS) {
                runner.runAsync(
                    APP_NAME, USER_ID, sessionId,
                    Content(role = "user", parts = listOf(Part(text = prompt))),
                    emptyMap(),
                    RunConfig(streamingMode = StreamingMode.SSE, maxLlmCalls = MAX_LLM_CALLS),
                ).toList()
            }
            val error = events.firstNotNullOfOrNull { it.errorMessage?.takeIf(String::isNotBlank) }
            if (error != null) {
                // 上游错误只进日志，页面看到受控状态；卡片已由工具回调渲染，保持不变。
                android.util.Log.w("Assistant", "ADK 事件错误: $error，事件数=${events.size}")
                return AssistantResult(status = "failed", error = "解释没有返回，可查看下方卡片或重试", detail = "EventError")
            }
            if (toolsUsed.get() > 0) return AssistantResult(status = lastStatus, explanation = localAnswer)
            val explanation = events.mapNotNull { event -> event.content?.parts?.mapNotNull { it.text }?.joinToString("") }
                .joinToString("").trim()
            return AssistantResult(status = lastStatus, explanation = explanation)
        } finally {
            runner.close()
        }
    }

    /** 明细文字由本机按账单生成；不引用备注，也不把支付渠道当作商户。 */
    private fun listAnswer(card: JSONObject): String {
        val rows = card.getJSONArray("rows")
        val seen = linkedSetOf<String>()
        var unknown = false
        for (i in 0 until rows.length()) {
            val merchant = rows.getJSONObject(i).optString("merchant").trim()
            if (merchant.isEmpty() || merchant in GENERIC_MERCHANTS) unknown = true else seen += merchant
        }
        return buildList {
            if (seen.isNotEmpty()) add("查到的商户：${seen.joinToString("、")}。")
            if (unknown) add("部分账单未记录具体商户。")
            add("账单未记录具体商品或菜品。")
        }.joinToString("\n")
    }

    /**
     * 内容类问法：问「吃了什么、是不是吃了火锅」而不是金额、笔数、排行或对比。
     * 只要出现吃买喝类动词且没有统计口径词就判为内容类，避免把「吃饭花了多少」误判。
     */
    private fun isContentQuestion(question: String): Boolean {
        val contentVerb = listOf("吃", "买", "喝", "逛", "玩").any { question.contains(it) }
        val asksAmount = listOf("多少", "几笔", "几项", "几次", "排行", "最多", "占比", "对比", "比上", "合计", "总额", "花多", "花了", "支出", "开销", "贵了")
            .any { question.contains(it) }
        return contentVerb && !asksAmount
    }

    /** 可回放上下文只保留用户问句与受控状态，裁剪到最近 6 个完整轮次。 */
    private fun replay(history: List<Pair<String, String>>, question: String): String {
        if (history.isEmpty()) return question
        val recent = history.takeLast(MAX_HISTORY_TURNS)
        return buildString {
            appendLine("最近对话（仅供理解追问，不包含任何金额数据）：")
            for ((q, status) in recent) appendLine("- 用户：$q（结果：$status）")
            appendLine()
            append("本轮问题：$question")
        }
    }

    private companion object {
        const val APP_NAME = "huayoupu_ledger"
        const val AGENT_NAME = "ledger_assistant"
        const val USER_ID = "local"
        // 本地结果不回传，轮次上限只用于防止模型重复查询。
        const val TIMEOUT_MS = 90_000L
        const val MAX_LLM_CALLS = 16
        const val MAX_TOOL_CALLS = 12
        const val MAX_HISTORY_TURNS = 6
        val GENERIC_MERCHANTS = setOf("支付宝支出", "微信支付", "导入账单", "给商家看订单")
    }
}
