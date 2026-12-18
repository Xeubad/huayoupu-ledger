package net.ankio.ledger.ocr

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.LocalOcrBillParser
import net.ankio.ledger.core.Money
import net.ankio.ledger.core.RefundInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64

/** 视觉 AI 的结构化结果。字段缺失由 [VisionAiClient.parse] 写入 reason，调用方据此决定能否入账。 */
data class VisionBill(
    val amountCents: Long?,
    val direction: Direction?,
    val merchant: String,
    /** 模型建议的分类，调用方仍需按本地目录校验；不确定时为 null。 */
    val category: String?,
    val occurredAt: Long?,
    val transactionId: String?,
    val refund: RefundInfo?,
    val reason: String,
    val rawResponse: String,
)

/** 传输层单独抽出，单元测试可注入假响应，不需要真实网络。 */
fun interface VisionAiTransport {
    suspend fun post(url: String, apiKey: String, body: String): String
    suspend fun get(url: String, apiKey: String): String =
        throw UnsupportedOperationException("当前传输层不支持 GET 请求")
}

/**
 * OpenAI 兼容的多模态识别。提示词要求模型只返回一个 JSON 对象；
 * 解析做容错（Markdown 代码块、前后说明），但字段本身仍走严格校验。
 */
class VisionAiClient(
    private val transport: VisionAiTransport = HttpVisionAiTransport(),
    private val onUsage: ((model: String, usage: AiTokenSample) -> Unit)? = null,
) {
    /** 返回 null 表示模型明确判定不是账单；网络或格式错误抛异常，由调用方回退本地识别。 */
    suspend fun recognize(
        image: ByteArray,
        config: VisionAiConfig,
        apiKey: String,
        receivedAt: Long,
        categories: List<String> = emptyList(),
        profiles: List<CategoryHint> = emptyList(),
        stillAllowed: () -> Boolean = { true },
    ): VisionBill? {
        val body = requestBody(config.model, image, categories, profiles)
        var attempt = 0
        var lastError: Exception? = null
        while (attempt <= config.retries) {
            if (!stillAllowed()) return null
            try {
                val response = transport.post(endpoint(config.baseUrl), apiKey, body)
                if (!stillAllowed()) return null
                recordUsage(config.model, response, prompt(categories, profiles).length, imageCount = 1)
                return parse(response, receivedAt)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                lastError = error
                attempt++
            }
        }
        throw lastError ?: IllegalStateException("视觉 AI 请求失败")
    }

    /** 设置页的连通性检查：只发一条最小文本消息，不上传截图。 */
    suspend fun test(config: VisionAiConfig, apiKey: String) {
        val body = JSONObject().put("model", config.model)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "ping")))
            .toString()
        val response = transport.post(endpoint(config.baseUrl), apiKey, body)
        recordUsage(config.model, response, fallbackPromptChars = 4, imageCount = 0)
    }

    /** 拉取 OpenAI 兼容服务商的模型列表（GET /models），去重并按名称排序。 */
    suspend fun fetchModels(baseUrl: String, apiKey: String): List<String> {
        val raw = transport.get(baseUrl.trimEnd('/') + "/models", apiKey)
        return parseModelIds(raw)
    }

    internal fun parseModelIds(raw: String): List<String> {
        val trimmed = raw.trim()
        val array = when {
            trimmed.startsWith("[") -> JSONArray(trimmed)
            else -> {
                val obj = JSONObject(trimmed)
                obj.optJSONArray("data") ?: obj.optJSONArray("models") ?: JSONArray()
            }
        }
        val ids = linkedSetOf<String>()
        for (i in 0 until array.length()) {
            val item = array.opt(i)
            val id = when (item) {
                is JSONObject -> item.optString("id").ifBlank { item.optString("name") }
                is String -> item
                else -> ""
            }.trim()
            if (id.isNotEmpty()) ids += id
        }
        return ids.sorted()
    }

    private fun recordUsage(model: String, rawResponse: String, fallbackPromptChars: Int, imageCount: Int) {
        val callback = onUsage ?: return
        val json = runCatching { JSONObject(rawResponse) }.getOrNull()
        val contentLen = json?.optJSONArray("choices")?.optJSONObject(0)
            ?.optJSONObject("message")?.optString("content")?.length ?: rawResponse.length
        extractAiTokenUsage(json, fallbackPromptChars, contentLen, imageCount)?.let { callback(model, it) }
    }

    private fun endpoint(baseUrl: String) = baseUrl.trimEnd('/') + "/chat/completions"

    private fun requestBody(
        model: String,
        image: ByteArray,
        categories: List<String>,
        profiles: List<CategoryHint>,
    ): String {
        val data = Base64.getEncoder().encodeToString(image)
        return JSONObject()
            .put("model", model)
            // 账单字段需要可复现，避免温度带来的随机金额。
            .put("temperature", 0)
            .put("messages", JSONArray().put(JSONObject()
                .put("role", "user")
                .put("content", JSONArray()
                    .put(JSONObject().put("type", "text").put("text", prompt(categories, profiles)))
                    .put(JSONObject().put("type", "image_url")
                        .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$data"))))))
            .toString()
    }

    /** 分类列表和商户档案由账本下发，模型只能原样选择分类，避免编造不存在的值。 */
    private fun prompt(categories: List<String>, profiles: List<CategoryHint>): String {
        val categoryBlock = if (categories.isEmpty()) "" else
            "\n可选分类（只能原样选择其中一个；都不合适就填空字符串）：\n" + categories.joinToString("、")
        // 只给商户名和分类，备注等私密内容不进入提示词。
        val profileBlock = if (profiles.isEmpty()) "" else
            "\n已知商户档案（仅供参考，分类优先沿用）：\n" +
                profiles.joinToString("\n") { "- ${it.merchant} → ${it.category}" }
        return PROMPT + categoryBlock + profileBlock
    }

    private fun parse(response: String, receivedAt: Long): VisionBill? {
        // OpenAI 兼容响应把模型输出放在 choices[0].message.content；少数实现直接返回 JSON。
        val content = runCatching {
            JSONObject(response).optJSONArray("choices")?.optJSONObject(0)
                ?.optJSONObject("message")?.optString("content")
        }.getOrNull()
        val json = extractJson(content ?: response) ?: throw IllegalArgumentException("模型未返回 JSON")
        if (!json.optBoolean("is_bill", true)) return null
        val amountText = json.opt("amount")?.toString()?.trim()
        val amount = amountText?.takeIf { it.isNotEmpty() && it != "null" }?.let(Money::parseCents)
        val direction = when (json.optString("direction").trim().lowercase()) {
            "income" -> Direction.INCOME
            "expense" -> Direction.EXPENSE
            else -> null
        }
        val merchant = (json.opt("merchant") as? String)?.let(LocalOcrBillParser::cleanMerchantName).orEmpty()
        val category = json.optString("category").trim().takeIf { it.isNotEmpty() && it != "null" }
        val occurredAt = parseTime(json.optString("occurred_at"), receivedAt)
        val transactionId = json.optString("transaction_id").trim()
            .takeIf { TRANSACTION_ID.matches(it) && it.any { c -> c != '0' } }
        val refund = json.optJSONObject("refund")?.let { value ->
            val original = value.opt("original_amount")?.toString()?.let(Money::parseCents)
            val refunded = value.opt("refunded_amount")?.toString()?.let(Money::parseCents)
            if (original != null && refunded != null && original > 0 && refunded in 0..original) {
                RefundInfo(
                    provider = value.optString("provider").ifBlank { "unknown" },
                    originalAmountCents = original,
                    refundedCents = refunded,
                    refundId = value.optString("refund_id").trim().takeIf { it.isNotEmpty() },
                )
            } else null
        }
        val reasons = buildList {
            if (amount == null || amount <= 0) add("金额不明确")
            if (direction == null) add("收支方向不明确")
            if (merchant.isBlank()) add("商户不明确")
            if (occurredAt == null) add("时间不明确")
        }
        return VisionBill(amount, direction, merchant, category, occurredAt, transactionId, refund, reasons.joinToString("；"), response)
    }

    /** 从模型输出中提取第一个完整 JSON 对象；容忍 Markdown 代码块和前后说明。 */
    private fun extractJson(response: String): JSONObject? {
        val start = response.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (index in start until response.length) {
            val char = response[index]
            if (inString) {
                when {
                    escaped -> escaped = false
                    char == '\\' -> escaped = true
                    char == '"' -> inString = false
                }
            } else when (char) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return runCatching { JSONObject(response.substring(start, index + 1)) }.getOrNull()
                }
            }
        }
        return null
    }

    private fun parseTime(value: String, receivedAt: Long): Long? {
        val text = value.trim()
        if (text.isEmpty() || text == "null") return null
        for (pattern in TIME_PATTERNS) {
            runCatching {
                LocalDateTime.parse(text, DateTimeFormatter.ofPattern(pattern))
                    .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            }.getOrNull()?.takeIf { it in MIN_TIME..(receivedAt + FUTURE_TOLERANCE) }?.let { return it }
        }
        // 截图没有明确日期时，模型只回状态栏的时分；用识别当天补全，跨午夜导入则归到前一天。
        for (pattern in TIME_ONLY_PATTERNS) {
            runCatching {
                val time = LocalTime.parse(text, DateTimeFormatter.ofPattern(pattern))
                // 用 LocalDateTime 取当天日期，避免 LocalDate#ofInstant 需要 API 34。
                var at = LocalDateTime.ofInstant(Instant.ofEpochMilli(receivedAt), ZoneId.systemDefault())
                    .with(time).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                // 例如 23:58 的截图在次日 00:05 导入，补全到今天会晚于识别时刻，应落在昨天。
                if (at > receivedAt + CLOCK_SKEW) at -= 86_400_000L
                at
            }.getOrNull()?.takeIf { it in MIN_TIME..(receivedAt + FUTURE_TOLERANCE) }?.let { return it }
        }
        return null
    }

    private companion object {
        const val MIN_TIME = 946_656_000_000L
        // 支付截图的时间通常早于识别时刻；留 24 小时余量，避免设备时钟偏差误判为无效时间。
        const val FUTURE_TOLERANCE = 24 * 60 * 60_000L
        // 状态栏时分补全日期后，若比识别时刻晚一小时以上，按前一天处理。
        const val CLOCK_SKEW = 60 * 60_000L
        val TRANSACTION_ID = Regex("[A-Za-z0-9_-]{8,64}")
        val TIME_ONLY_PATTERNS = listOf("HH:mm:ss", "HH:mm")
        val TIME_PATTERNS = listOf(
            "yyyy-MM-dd HH:mm:ss",
            "yyyy-MM-dd'T'HH:mm:ss",
            "yyyy-MM-dd HH:mm",
            "yyyy-MM-dd",
        )
        // 通用账单识别：不绑定具体应用；状态栏时间作为兜底，避免页面只显示时分时丢失交易时间。
        val PROMPT = """
            你是通用账单识别器。截图可能来自支付、外卖、网购、出行、银行或任何其他应用。
            看这张截图，只输出一个 JSON 对象，不要输出任何解释或 Markdown。
            {
              "is_bill": true 表示这是已经实际支付、可以记账的消费或转账记录，false 表示不是,
              "amount": "实付金额，只填数字和最多两位小数，不带货币符号",
              "direction": "expense" 或 "income",
              "merchant": "商户或收款方名称，没有则空字符串",
              "category": "从可选分类列表中选一个最接近的，原样返回；不确定则空字符串",
              "occurred_at": "交易时间，优先页面上的下单、支付或完成时间，格式 yyyy-MM-dd HH:mm:ss；页面没有明确时间时，取屏幕顶部状态栏显示的时间，只填 HH:mm 或 HH:mm:ss，不要猜日期；都没有则空字符串",
              "transaction_id": "订单号或交易号，没有则空字符串",
              "refund": null 或 {"provider":"wechat|alipay|unknown","original_amount":"原付金额","refunded_amount":"已退金额","refund_id":"退款单号或空字符串"},
              "confidence": 0 到 1 的小数
            }
            规则：
            1. 只取实际支付的金额；优惠、原价、红包、余额不是实付金额。外卖、网购、打车等订单取「实付」或「合计」的最终支付额。
            2. 页面同时出现多个真实金额且无法确定实付时，amount 填空字符串。
            3. 密码页、验证页、订单关闭、退款处理中、待收款等不是可记账的成功记录，is_bill 填 false。
            4. 不要猜测看不清的文字；不确定的字段填空字符串。
            5. 状态栏时间只在页面没有更明确的交易时间时使用，并且只填时分，不要根据截图内容推断日期。
        """.trimIndent()
    }
}

/** 零依赖实现：支持 JSON POST 与 GET，超时覆盖连接与读取。 */
class HttpVisionAiTransport(private val timeoutMs: Int = 30_000) : VisionAiTransport {
    override suspend fun post(url: String, apiKey: String, body: String): String = request("POST", url, apiKey, body)

    override suspend fun get(url: String, apiKey: String): String = request("GET", url, apiKey, null)

    private suspend fun request(method: String, url: String, apiKey: String, body: String?): String = withContext(Dispatchers.IO) {
        val parsed = URL(url)
        require(parsed.protocol == "http" || parsed.protocol == "https") { "仅支持 HTTP 或 HTTPS 地址" }
        val connection = (parsed.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("Authorization", "Bearer $apiKey")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        try {
            if (body != null) connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.use(BufferedReader::readText).orEmpty()
            if (code !in 200..299) throw java.io.IOException("HTTP $code")
            text
        } finally {
            connection.disconnect()
        }
    }
}
