package net.ankio.ledger.ocr

import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.Money
import org.json.JSONArray
import org.json.JSONObject

/** 一句话快记解析结果：优先调用统一的「我的 → AI」模型，未配置或网络异常时自动回退本地正则解析。 */
data class QuickEntryDraft(
    val amountCents: Long?,
    val direction: Direction,
    val merchant: String,
    val category: String,
    val accountName: String,
    val note: String,
    val requiresReimbursement: Boolean,
    val source: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("amountCents", amountCents ?: JSONObject.NULL)
        .put("direction", direction.name)
        .put("merchant", merchant)
        .put("category", category)
        .put("accountName", accountName)
        .put("note", note)
        .put("requiresReimbursement", requiresReimbursement)
        .put("source", source)
}

class QuickAiParser(
    private val transport: VisionAiTransport = HttpVisionAiTransport(timeoutMs = 20_000),
    private val onUsage: ((model: String, usage: AiTokenSample) -> Unit)? = null,
) {
    suspend fun parse(
        sentence: String,
        config: VisionAiConfig,
        apiKey: String?,
        expenseCategories: List<String>,
        incomeCategories: List<String>,
        accountNames: List<String>,
    ): QuickEntryDraft {
        val text = sentence.trim()
        require(text.isNotEmpty() && text.length <= 300) { "请输入一句话记账内容" }
        if (config.enabled && config.consent && config.baseUrl.isNotBlank() && config.model.isNotBlank() && !apiKey.isNullOrBlank()) {
            val aiResult = runCatching {
                parseWithAi(text, config, apiKey, expenseCategories, incomeCategories, accountNames)
            }.getOrNull()
            if (aiResult != null && (aiResult.amountCents != null || aiResult.merchant.isNotBlank())) {
                return aiResult
            }
        }
        return parseLocally(text, expenseCategories, incomeCategories, accountNames)
    }

    private suspend fun parseWithAi(
        sentence: String,
        config: VisionAiConfig,
        apiKey: String,
        expenseCategories: List<String>,
        incomeCategories: List<String>,
        accountNames: List<String>,
    ): QuickEntryDraft {
        val prompt = buildString {
            appendLine("你是拾账的一句话记账解析器。把用户的一句中文记账描述解析为严格 JSON，不要输出任何额外文字或 Markdown。")
            appendLine("""格式：{"amount":"数字最多两位小数或空","direction":"expense|income","merchant":"商户或标题","category":"从可选分类中原样选择","account":"从可选账户中原样选择或空","note":"补充备注","reimbursement":false}""")
            if (expenseCategories.isNotEmpty()) appendLine("可选支出分类：${expenseCategories.take(40).joinToString("、")}")
            if (incomeCategories.isNotEmpty()) appendLine("可选收入分类：${incomeCategories.take(20).joinToString("、")}")
            if (accountNames.isNotEmpty()) appendLine("可选账户：${accountNames.take(20).joinToString("、")}")
            appendLine("用户输入：$sentence")
        }
        val body = JSONObject()
            .put("model", config.model)
            .put("temperature", 0)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
            .toString()
        val raw = transport.post(config.baseUrl.trimEnd('/') + "/chat/completions", apiKey, body)
        val rawJson = runCatching { JSONObject(raw) }.getOrNull()
        val content = rawJson?.optJSONArray("choices")?.optJSONObject(0)
            ?.optJSONObject("message")?.optString("content").orEmpty()
        onUsage?.let { cb ->
            extractAiTokenUsage(rawJson, prompt.length, content.length)?.let { cb(config.model, it) }
        }
        val parsed = extractJsonObject(content.ifBlank { raw }) ?: throw IllegalArgumentException("模型未返回 JSON")
        val direction = if (parsed.optString("direction").equals("income", ignoreCase = true)) Direction.INCOME else Direction.EXPENSE
        val amountText = parsed.opt("amount")?.toString()?.trim().orEmpty()
        val amountCents = amountText.takeIf { it.isNotEmpty() && it != "null" }?.let(Money::parseCents)?.takeIf { it > 0 }
        val allowedCategories = if (direction == Direction.INCOME) incomeCategories else expenseCategories
        val rawCat = parsed.optString("category").trim()
        val category = allowedCategories.firstOrNull { it == rawCat }
            ?: allowedCategories.firstOrNull { rawCat.isNotEmpty() && it.contains(rawCat) }
            ?: fallbackCategory(sentence, direction, allowedCategories)
        val rawAccount = parsed.optString("account").trim()
        val account = accountNames.firstOrNull { it == rawAccount }
            ?: accountNames.firstOrNull { rawAccount.isNotEmpty() && (it.contains(rawAccount) || rawAccount.contains(it)) }
            ?: ""
        val merchant = parsed.optString("merchant").trim().take(60)
        val note = parsed.optString("note").trim().take(120).ifBlank { sentence.take(120) }
        val reimbursement = parsed.optBoolean("reimbursement", sentence.contains("报销"))
        return QuickEntryDraft(amountCents, direction, merchant, category, account, note, reimbursement, "ai")
    }

    /** 离线或未配置 AI 时的本地快速解析，保证任何情况下都能一键填单。 */
    fun parseLocally(
        sentence: String,
        expenseCategories: List<String> = emptyList(),
        incomeCategories: List<String> = emptyList(),
        accountNames: List<String> = emptyList(),
    ): QuickEntryDraft {
        val text = sentence.trim()
        val isIncome = INCOME_WORDS.any(text::contains)
        val direction = if (isIncome) Direction.INCOME else Direction.EXPENSE
        val amountMatch = AMOUNT_REGEX.find(text)
        val amountCents = amountMatch?.groupValues?.get(1)?.let(Money::parseCents)?.takeIf { it > 0 }
        val reimbursement = text.contains("报销")
        val allowedCategories = if (isIncome) incomeCategories else expenseCategories
        val category = fallbackCategory(text, direction, allowedCategories)
        val account = accountNames.firstOrNull { name -> name.isNotBlank() && text.contains(name, ignoreCase = true) } ?: ""
        val cleanedMerchant = text
            .replace(AMOUNT_REGEX, " ")
            .replace(Regex("花了|消费|支付|付款|收到|入账|收入|需要报销|需报销|报销|块钱|块|元|¥|￥"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(40)
        return QuickEntryDraft(
            amountCents = amountCents,
            direction = direction,
            merchant = cleanedMerchant,
            category = category,
            accountName = account,
            note = text.take(120),
            requiresReimbursement = reimbursement,
            source = "local",
        )
    }

    private fun fallbackCategory(text: String, direction: Direction, allowed: List<String>): String {
        val direct = allowed.firstOrNull { cat ->
            val leaf = cat.substringAfterLast('/')
            leaf.isNotBlank() && text.contains(leaf)
        }
        if (direct != null) return direct
        val mapping = if (direction == Direction.INCOME) INCOME_CATEGORY_HINTS else EXPENSE_CATEGORY_HINTS
        for ((keywords, target) in mapping) {
            if (keywords.any(text::contains)) {
                allowed.firstOrNull { it == target || it.startsWith("$target/") }?.let { return it }
                return target
            }
        }
        return allowed.firstOrNull() ?: if (direction == Direction.INCOME) "其他收益" else "餐饮"
    }

    private fun extractJsonObject(text: String): JSONObject? {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { JSONObject(text.substring(start, end + 1)) }.getOrNull()
    }

    private companion object {
        val AMOUNT_REGEX = Regex("(?:¥|￥)?\\s*([0-9]+(?:\\.[0-9]{1,2})?)\\s*(?:元|块钱|块)?")
        val INCOME_WORDS = listOf("工资", "发薪", "奖金", "报销到账", "收到", "入账", "收款", "退款到账", "兼职", "分红", "利息")
        val EXPENSE_CATEGORY_HINTS = listOf(
            listOf("饭", "餐", "外卖", "美团", "饿了么", "咖啡", "奶茶", "瑞幸", "星巴克", "麦当劳", "肯德基", "火锅", "烧烤", "水果", "零食") to "餐饮",
            listOf("打车", "滴滴", "地铁", "公交", "高铁", "火车", "机票", "加油", "停车", "高速", "出行", "单车") to "交通",
            listOf("淘宝", "京东", "拼多多", "超市", "买衣服", "鞋", "数码", "购物", "盒马", "山姆") to "购物",
            listOf("房租", "水费", "电费", "燃气", "物业", "宽带", "话费") to "住房",
            listOf("电影", "游戏", "会员", "KTV", "旅游", "演出", "娱乐") to "娱乐",
            listOf("医院", "药", "体检", "挂号", "医疗") to "医疗",
        )
        val INCOME_CATEGORY_HINTS = listOf(
            listOf("工资", "发薪", "薪资") to "工资",
            listOf("奖金", "年终") to "奖金",
            listOf("利息", "理财", "分红", "基金", "股票") to "理财",
        )
    }
}
