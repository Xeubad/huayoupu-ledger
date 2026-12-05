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
 * 因此本地卡片里不该出站的字段不会通过框架的默认序列化漏出去。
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
 * 只读查账工具。查询结果原样交给模型，Agent 才能看到数据规划下一步；
 * 内部条件字段和备注属于本机信息，出站前统一裁掉。
 */
class LedgerTool(
    private val declaration: FunctionDeclaration,
    private val service: AssistantQueryService,
    /** 上一轮已确认的条件，仅用于本地合并，不会进入出站内容。 */
    private val previous: JSONObject?,
    /** 用户在澄清卡上点选的候选条件，优先级高于模型给出的模糊词。 */
    private val selection: JSONObject? = null,
    private val onCard: (JSONObject) -> Unit,
    /** 每次查询的继承条件；明细不出卡时，追问仍要靠它。 */
    private val onCarry: (JSONObject) -> Unit = {},
    /** 条件有多个匹配时回传候选，由页面渲染澄清卡。 */
    private val onChoice: (JSONObject) -> Unit = {},
) : FunctionTool(name = declaration.name, description = declaration.description ?: "") {

    override fun declaration(): FunctionDeclaration = declaration

    override suspend fun execute(ctx: ToolContext, args: Map<String, Any?>): Any {
        val result = service.execute(declaration.name, JSONObject(args), previous, selection)
        // 只有统计、排行和对比出卡片；明细和内容类问题用文字回答，避免问「吃了什么」也弹统计卡。
        if (declaration.name != "ledger_list") result.optJSONObject("card")?.let(onCard)
        // 卡片可能被 UI 收起或不出，追问条件单独回传，不依赖卡片是否展示。
        result.optJSONObject("card")?.optJSONObject("detail")?.optJSONObject("carry")?.let(onCarry)
        // 歧义候选由应用事件通道交给页面，模型只负责复述，不自己选一个。
        if (result.optString("status") == "needs_clarification") {
            onChoice(JSONObject()
                .put("field", result.optString("field"))
                .put("term", result.optString("term"))
                .put("candidates", result.optJSONArray("candidates") ?: org.json.JSONArray()))
        }
        // 模型需要看到查询结果本身才能判断条件对不对、要不要继续查；
        // detail 是前端回填条件的内部字段，rows 里的 note 是备注，两者都不出站。
        val observation = JSONObject(result.toString())
        observation.remove("detail")
        observation.optJSONObject("card")?.apply {
            remove("detail")
            optJSONArray("rows")?.let { rows ->
                for (i in 0 until rows.length()) rows.optJSONObject(i)?.remove("note")
            }
        }
        return observation.plain() as Map<String, Any?>
    }

    /** 把 org.json 转成普通 Map/List；ADK 只能正确序列化这类基础类型。 */
    private fun Any?.plain(): Any? = when (this) {
        null, JSONObject.NULL -> null
        is JSONObject -> keys().asSequence().associateWith { opt(it).plain() }
        is org.json.JSONArray -> (0 until length()).map { opt(it).plain() }
        else -> this
    }
}

/** 五个工具的固定 JSON Schema；模型只能按这些字段提问。 */
object AssistantTools {
    private fun string(description: String) = Schema(type = Type.STRING, description = description)
    private fun integer(description: String) = Schema(type = Type.INTEGER, description = description)
    private fun array(itemDescription: String) = Schema(type = Type.ARRAY, items = string(itemDescription))

    private val period = string("统计周期：today、yesterday、this_week、last_week、this_month、last_month、this_quarter、last_quarter、this_year、last_year；「最近 N 天」用 days，「近 N 个月」用 months")
    private val from = string("起始日期 yyyy-MM-dd；省略年份可说「5月1日」时传 MM-dd。与 through 同时给出时优先于 period")
    private val through = string("结束日期 yyyy-MM-dd（可传 MM-dd），包含当天")
    private val days = integer("最近天数（含今天），用于「最近 7 天」这类说法，1 到 366")
    private val months = integer("最近月数（含本月），用于「近半年」这类说法，1 到 36")
    private val exclude = array("排除词：在商户、分类或备注中出现即排除。例如「不算退款」传 退款，「除了交通」传 交通")
    private val direction = Schema(type = Type.STRING, description = "收支方向：expense 或 income，省略表示两者", enum = listOf("expense", "income"))
    private val category = string("分类名称，可传一级分类（自动包含子类）或完整的“一级/二级”")
    private val merchant = string("商户名称，必须是账本中真实存在的名称")
    private val account = string("账户名称")
    private val amountMin = integer("金额下限，单位分")
    private val amountMax = integer("金额上限，单位分")
    private val tags = array("账单标签，可多个")
    private val reimbursement = Schema(type = Type.STRING, description = "报销属性：required 或 notRequired", enum = listOf("required", "notRequired"))
    private val reset = Schema(type = Type.BOOLEAN, description = "用户换了全新话题、与上一轮无关时传 true，清空上一轮条件")

    private fun schema(extra: Map<String, Schema> = emptyMap()): Schema = Schema(
        type = Type.OBJECT,
        properties = linkedMapOf(
            "period" to period, "from" to from, "through" to through,
            "days" to days, "months" to months,
            "direction" to direction, "category" to category, "merchant" to merchant,
            "keyword" to string("在商户、分类或备注中搜索的关键词，用于「吃了什么」这类内容查询"),
            "account" to account,
            "amountMin" to amountMin, "amountMax" to amountMax, "tags" to tags, "reimbursement" to reimbursement,
            "exclude" to exclude,
            "reset" to reset,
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
            "ledger_trend", "按周或按月查看一段时间内支出/收入的走势，返回每一段的金额与笔数。",
            schema(mapOf(
                "groupBy" to Schema(type = Type.STRING, enum = listOf("week", "month"), description = "分组粒度：week 按周、month 按月"),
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

    fun all(
        service: AssistantQueryService,
        previous: JSONObject?,
        onCard: (JSONObject) -> Unit,
        onCarry: (JSONObject) -> Unit = {},
        selection: JSONObject? = null,
        onChoice: (JSONObject) -> Unit = {},
    ) = declarations().map { LedgerTool(it, service, previous, selection, onCard, onCarry, onChoice) }
}

/** 助手人设：自己规划要查什么，按工具返回的真实数据作答。 */
object AssistantPrompt {
    const val INSTRUCTION = """
        你是花有谱记账应用的查账助手，只能调用只读工具查询账单，不能新增、修改或删除任何账单。
        工作方式（先判断，再查询，再总结）：
        1. 先想清楚要回答什么，再决定查哪些数据；可以一次查多项，也可以连续查。工具返回的数据就是事实来源。
        2. 工具只是能力，不限制能回答什么问题：
           - 金额、笔数、结余 → ledger_summary
           - 花在哪、哪类或哪家最多 → ledger_breakdown
           - 和上期比 → ledger_compare
           - 走势、逐月或逐周变化 → ledger_trend，groupBy 传 week 或 month
           - 吃了什么、买了什么、最近几笔、某个商户或分类的明细 → ledger_list，可用 keyword 在商户、分类、备注中搜索
           口语词按分类理解：外卖、餐厅、咖啡算餐饮，打车、地铁算交通，不要为此按商户名搜索。
           你只有这五个工具，不存在其他工具；不要在回复正文里输出任何工具调用格式的文本。
        3. 周期说法不要自己换算：今天、上周这类用 period；「最近 7 天」传 days=7，「近半年」传 months=6；「上季度」传 period=last_quarter；「5月1日到5日」传 from=05-01、through=05-05，年份可以省略。
        4. 用户说「不算退款」「除了交通」「去掉工资」时，把词放进 exclude 数组；不要自己从总额里扣减，也不要在回答里假装已经扣过。
        5. 回答内容类问题（如吃了什么、买了什么）时，按商户归纳账单；账单没有菜品字段，只能依据商户、分类和金额回答，不要编造菜品。
        6. 商户名是「支付宝支出」「微信支付」「导入账单」「给商家看订单」这类渠道名时，说明这笔看不出具体商户，不要当成店名或菜品。
        7. 回答必须基于工具返回的数字，不要自己计算或编造；工具返回的 amount 单位是分，回答时除以 100 换算成元，按 ¥1234.56 显示；百分比保留一位小数，没查到的内容不要猜。
        8. 用户追问「那上个月呢」「只看微信」时，只传用户明确提到的条件，其余条件会自动沿用上一轮；用户换了全新话题时，传 reset=true 清空旧条件。工具返回 needs_clarification 时，把候选原样列出请用户选择，不要自己挑一个继续查。
        9. 最多 4 轮工具调用；超过就基于已有结果回答，并说明还缺什么。
        10. 统计、排行、对比和趋势会由本地卡片展示；内容类问题直接用文字回答，不要为了出卡片去调用统计工具。
        11. 回复用简体中文，不超过五句话；需要分点时用短列表，不要输出表格。
    """
}
