package net.ankio.ledger.assistant

import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.tools.FunctionTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.json.JSONObject

/**
 * ADK 的模型实现。每次调用都经 [AssistantOutbound] 重建请求并校验，
 * 因此本地卡片和候选不可能通过框架的默认序列化漏出去。
 */
class AssistantModel(
    private val transport: AssistantTransport,
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String,
    private val declarations: List<FunctionDeclaration>,
    /** 文本增量回调；上游不支持流式时不会触发。 */
    private val onDelta: ((String) -> Unit)? = null,
) : Model {
    override val name: String get() = model

    override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> = flow {
        val url = baseUrl.trimEnd('/') + "/chat/completions"
        val body = AssistantOutbound.request(model, request, declarations, stream)
        AssistantOutbound.validate(body)
        // 记录的轮次信息用于真机排查"步骤太多"：能看出模型是否在反复要工具。
        android.util.Log.d("Assistant", "模型请求：已有工具结果=${request.contents.sumOf { c -> c.parts.count { it.functionResponse != null } }}，发送工具=${body.has("tools")}")
        if (!stream) {
            emit(AssistantOutbound.response(transport.complete(url, apiKey, body)))
            return@flow
        }
        val text = StringBuilder()
        val calls = mutableMapOf<Int, AssistantOutbound.FunctionCallDraft>()
        var chunks = 0
        transport.stream(url, apiKey, body).collect { chunk ->
            chunks++
            // 部分中转站在流里直接返回业务错误，不能当成空回答吞掉。
            chunk.optJSONObject("error")?.let {
                throw AssistantServiceException(it.optString("message").ifBlank { "模型服务返回错误" })
            }
            AssistantOutbound.textDelta(chunk).takeIf { it.isNotEmpty() }?.let {
                text.append(it)
                onDelta?.invoke(it)
            }
            AssistantOutbound.accumulate(chunk, calls)
        }
        val finalCalls = calls.toSortedMap().values.map { it.toCall() }
        android.util.Log.d("Assistant", "模型返回：文本=${text.length} 字，工具调用=${finalCalls.map { it.name }}")
        if (chunks == 0 || (text.isBlank() && finalCalls.isEmpty())) {
            // 上游要么把流式请求当普通请求整段返回，要么流里没有可用内容；退回一次性读取兜底。
            emit(AssistantOutbound.response(transport.complete(url, apiKey, AssistantOutbound.request(model, request, declarations, false))))
            return@flow
        }
        emit(AssistantOutbound.response(text.toString(), finalCalls))
    }
}

/**
 * 只读查账工具。工具结果只回传受控状态；
 * 精确金额、笔数和分组交给本地按钮渲染，绝不进入模型上下文。
 */
class LedgerTool(
    private val declaration: FunctionDeclaration,
    private val service: AssistantQueryService,
    /** 上一轮已确认的条件，仅用于本地合并，不会进入出站内容。 */
    private val previous: JSONObject?,
    private val onCard: (JSONObject) -> Unit,
) : FunctionTool(name = declaration.name, description = declaration.description ?: "") {

    override fun declaration(): FunctionDeclaration = declaration

    override suspend fun execute(ctx: ToolContext, args: Map<String, Any?>): Any {
        val result = service.execute(declaration.name, JSONObject(args), previous)
        // 卡片只在本地消费，调用方负责展示与持久化。
        result.optJSONObject("card")?.let(onCard)
        val status = result.optString("status", "unavailable")
        // 只回固定短语：让模型知道结果已经展示，避免它因为看不到数字而反复重查。
        return mapOf(
            "status" to status,
            "display" to if (status == "ok") "查询完成，结果已在客户端卡片展示。请只回复一句「已为你查到，结果见下方卡片」，不要说明你看不到数字。" else "",
        )
    }
}

/** 四个工具的固定 JSON Schema；模型只能按这些字段提问。 */
object AssistantTools {
    private fun string(description: String) = Schema(type = Type.STRING, description = description)
    private fun integer(description: String) = Schema(type = Type.INTEGER, description = description)
    private fun array(itemDescription: String) = Schema(type = Type.ARRAY, items = string(itemDescription))

    private val period = string("统计周期：today、yesterday、this_week、last_week、this_month、last_month、this_year、last_year")
    private val from = string("起始日期 yyyy-MM-dd，与 through 同时给出时优先于 period")
    private val through = string("结束日期 yyyy-MM-dd，包含当天")
    private val direction = Schema(type = Type.STRING, description = "收支方向：expense 或 income，省略表示两者", enum = listOf("expense", "income"))
    private val category = string("分类名称，可传一级分类（自动包含子类）或完整的“一级/二级”")
    private val merchant = string("商户名称，必须是账本中真实存在的名称")
    private val account = string("账户名称")
    private val amountMin = integer("金额下限，单位分")
    private val amountMax = integer("金额上限，单位分")
    private val tags = array("账单标签，可多个")
    private val reimbursement = Schema(type = Type.STRING, description = "报销属性：required 或 notRequired", enum = listOf("required", "notRequired"))

    private fun schema(extra: Map<String, Schema> = emptyMap()): Schema = Schema(
        type = Type.OBJECT,
        properties = linkedMapOf(
            "period" to period, "from" to from, "through" to through,
            "direction" to direction, "category" to category, "merchant" to merchant, "account" to account,
            "amountMin" to amountMin, "amountMax" to amountMax, "tags" to tags, "reimbursement" to reimbursement,
        ) + extra,
    )

    /** 工具声明不依赖账本，连接测试和工具能力探针可复用同一份。 */
    fun declarations(): List<FunctionDeclaration> = listOf(
        FunctionDeclaration(
            "ledger_summary", "查询一个统计周期的收入、支出、结余或笔数。",
            schema(mapOf("metric" to Schema(type = Type.STRING, enum = listOf("amount", "count", "both"), description = "指标：金额、笔数或两者"))),
        ),
        FunctionDeclaration(
            "ledger_breakdown", "按分类或商户分组排行，返回各组金额与笔数。",
            schema(mapOf(
                "groupBy" to Schema(type = Type.STRING, enum = listOf("category", "merchant"), description = "分组维度"),
                "limit" to Schema(type = Type.INTEGER, description = "返回条数，1 到 10"),
            )),
        ),
        FunctionDeclaration(
            "ledger_compare", "对比两个周期的金额或笔数，返回差额与可选比例。",
            schema(mapOf(
                "metric" to Schema(type = Type.STRING, enum = listOf("amount", "count"), description = "对比指标"),
                "baseFrom" to string("对比起始日期 yyyy-MM-dd"),
                "baseThrough" to string("对比结束日期 yyyy-MM-dd"),
            )),
        ),
        FunctionDeclaration(
            "ledger_list", "列出符合条件的账单，可按最近或金额排序；查询待确认账单时传 state=review。",
            schema(mapOf(
                "sort" to Schema(type = Type.STRING, enum = listOf("latest", "amount"), description = "排序方式"),
                "limit" to Schema(type = Type.INTEGER, description = "返回条数，1 到 20"),
                "state" to Schema(type = Type.STRING, enum = listOf("review"), description = "传 review 时只查待确认账单"),
            )),
        ),
    )

    fun all(service: AssistantQueryService, previous: JSONObject?, onCard: (JSONObject) -> Unit) =
        declarations().map { LedgerTool(it, service, previous, onCard) }
}

/** 助手人设：只查账、不编数字、状态含义固定。 */
object AssistantPrompt {
    const val INSTRUCTION = """
        你是花有谱记账应用的查账助手，只能调用只读工具查询账单，不能新增、修改或删除任何账单。
        规则：
        1. 用户问金额、笔数、分类排行或对比时，调用对应工具，不要自己计算或猜数字。
        2. 只调用能直接回答问题的最少工具，一次回答最多两个，按问题选择：
           - 问「花了多少」「收入支出结余」→ ledger_summary
           - 问「花在哪」「哪类最多」→ ledger_breakdown，groupBy=category
           - 问「哪家店最多」→ ledger_breakdown，groupBy=merchant
           - 问「和上个月比」→ ledger_compare
           - 问「最近几笔」「有哪些」→ ledger_list
           用户没有明确要明细时，不要额外调用 ledger_list。
           你只有这四个工具，不存在其他工具；不要在回复正文里输出任何工具调用格式的文本。
           口语词按分类理解：外卖、餐厅、咖啡算餐饮，打车、地铁算交通，不要为此按商户名搜索。
        3. 工具返回 status：ok 表示查询完成；no_match 表示没有符合条件的账单；invalid_filter 表示条件无效，需要向用户说明并请其调整；unsupported 表示该请求超出只读范围；unavailable 表示本地查询暂时不可用。
        4. 工具不会返回任何金额或笔数。不要向用户复述具体数字，只说“已为你查到，结果见下方卡片”。
        5. 用户可以追问“那上个月呢”“只看微信”，此时只改动用户明确提到的条件，其余沿用上一轮。
        6. 用户换了一个全新话题时，不要沿用旧条件。
        7. 工具返回结果后必须直接用一句话回答，不要再次调用工具；只有用户明确追问新条件时才再查。
        8. 回复用简体中文，不超过三句话；需要分点时用短列表，不要输出表格。
    """
}
