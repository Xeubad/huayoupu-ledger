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
) : Model {
    override val name: String get() = model

    override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> = flow {
        val body = AssistantOutbound.request(model, request, declarations)
        AssistantOutbound.validate(body)
        val url = baseUrl.trimEnd('/') + "/chat/completions"
        emit(AssistantOutbound.response(transport.complete(url, apiKey, body)))
    }
}

/**
 * 只读查账工具。工具结果只回传受控状态；
 * 精确金额、笔数和分组交给本地按钮渲染，绝不进入模型上下文。
 */
class LedgerTool(
    private val toolName: String,
    private val toolDescription: String,
    private val parameters: Schema,
    private val service: AssistantQueryService,
    private val onCard: (JSONObject) -> Unit,
) : FunctionTool(name = toolName, description = toolDescription) {

    override fun declaration(): FunctionDeclaration =
        FunctionDeclaration(name = toolName, description = toolDescription, parameters = parameters)

    override suspend fun execute(ctx: ToolContext, args: Map<String, Any?>): Any {
        val result = service.execute(toolName, JSONObject(args))
        // 卡片只在本地消费，调用方负责展示与持久化。
        result.optJSONObject("card")?.let(onCard)
        return mapOf("status" to result.optString("status", "unavailable"))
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

    private fun schema(required: List<String> = emptyList(), extra: Map<String, Schema> = emptyMap()): Schema = Schema(
        type = Type.OBJECT,
        properties = linkedMapOf(
            "period" to period, "from" to from, "through" to through,
            "direction" to direction, "category" to category, "merchant" to merchant, "account" to account,
            "amountMin" to amountMin, "amountMax" to amountMax, "tags" to tags, "reimbursement" to reimbursement,
        ) + extra,
        required = required,
    )

    fun summary(service: AssistantQueryService, onCard: (JSONObject) -> Unit) = LedgerTool(
        "ledger_summary", "查询一个统计周期的收入、支出、结余或笔数。",
        schema(extra = mapOf("metric" to Schema(type = Type.STRING, enum = listOf("amount", "count", "both"), description = "指标：金额、笔数或两者"))),
        service, onCard,
    )

    fun breakdown(service: AssistantQueryService, onCard: (JSONObject) -> Unit) = LedgerTool(
        "ledger_breakdown", "按分类或商户分组排行，返回各组金额与笔数。",
        schema(extra = mapOf(
            "groupBy" to Schema(type = Type.STRING, enum = listOf("category", "merchant"), description = "分组维度"),
            "limit" to Schema(type = Type.INTEGER, description = "返回条数，1 到 10"),
        )),
        service, onCard,
    )

    fun compare(service: AssistantQueryService, onCard: (JSONObject) -> Unit) = LedgerTool(
        "ledger_compare", "对比两个周期的金额或笔数，返回差额与可选比例。",
        schema(extra = mapOf(
            "metric" to Schema(type = Type.STRING, enum = listOf("amount", "count"), description = "对比指标"),
            "baseFrom" to string("对比起始日期 yyyy-MM-dd"),
            "baseThrough" to string("对比结束日期 yyyy-MM-dd"),
        )),
        service, onCard,
    )

    fun list(service: AssistantQueryService, onCard: (JSONObject) -> Unit) = LedgerTool(
        "ledger_list", "列出符合条件的账单，可按最近或金额排序；查询待确认账单时传 state=review。",
        schema(extra = mapOf(
            "sort" to Schema(type = Type.STRING, enum = listOf("latest", "amount"), description = "排序方式"),
            "limit" to Schema(type = Type.INTEGER, description = "返回条数，1 到 20"),
            "state" to Schema(type = Type.STRING, enum = listOf("review"), description = "传 review 时只查待确认账单"),
        )),
        service, onCard,
    )

    fun all(service: AssistantQueryService, onCard: (JSONObject) -> Unit) =
        listOf(summary(service, onCard), breakdown(service, onCard), compare(service, onCard), list(service, onCard))
}

/** 助手人设：只查账、不编数字、状态含义固定。 */
object AssistantPrompt {
    const val INSTRUCTION = """
        你是花有谱记账应用的查账助手，只能调用只读工具查询账单，不能新增、修改或删除任何账单。
        规则：
        1. 用户问金额、笔数、分类排行或对比时，调用对应工具，不要自己计算或猜数字。
        2. 工具返回 status：ok 表示查询完成；no_match 表示没有符合条件的账单；invalid_filter 表示条件无效，需要向用户说明并请其调整；unsupported 表示该请求超出只读范围；unavailable 表示本地查询暂时不可用。
        3. 工具不会返回任何金额或笔数。不要向用户复述具体数字，只说“已为你查到，结果见下方卡片”。
        4. 用户可以追问“那上个月呢”“只看微信”，此时只改动用户明确提到的条件，其余沿用上一轮。
        5. 用户换了一个全新话题时，不要沿用旧条件。
        6. 回复用简体中文，不超过三句话。
    """
}
