package net.ankio.ledger.assistant

import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.coroutineContext

/**
 * 出站序列化的唯一入口。普通请求从 ADK 的 [LlmRequest] 按白名单字段重新构造，
 * 不直接序列化框架对象，避免把本地卡片、候选或数据库记录带出去。
 */
object AssistantOutbound {
    private val MESSAGE_KEYS = setOf("role", "content", "tool_calls", "tool_call_id")

    /** 一次解读只发送预览中的问句与可比区间，不接入会话回放或工具。 */
    fun analysisBody(model: String, input: JSONObject): JSONObject {
        require(input.opt("consent") == true)
        val metric = input.getString("metric")
        require(metric in setOf("income", "expense", "balance"))
        val summary = JSONObject().put("metric", metric)
        for (key in listOf("current", "previous")) {
            val slice = input.getJSONObject(key)
            val period = dates(slice, "from", "through")
            require(period.getValue("from") <= period.getValue("through"))
            val values = numbers(slice, "amountCents", "count")
            require(values.size == 2 && values.values.all { it is Int || it is Long })
            require(values.getValue("count").toLong() >= 0)
            summary.put(key, JSONObject(period + values))
        }
        val instructions = """仅返回一个 JSON 对象。原样填写本期和上期金额（整数分）currentCents、previousCents，
            |笔数 currentCount、previousCount。changePercent 为 (本期金额-上期金额)/上期金额×100，
            |保留正负号，四舍五入为整数；上期金额非正或指标为 balance 时填 null。
            |根据金额与频次变化选择复核重点 focus，只填 category（分类）或 merchant（商户）。""".trimMargin()
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", instructions))
            .put(JSONObject().put("role", "user").put("content", "请解读本期与上期的变化，建议优先复核什么？\n$summary"))
        return JSONObject().put("model", model).put("messages", messages).put("temperature", 0)
            .put("stream", false).also(::validate)
    }

    private val toolStatuses = setOf("ok", "no_match", "needs_clarification", "invalid_filter", "unsupported", "unavailable")

    fun request(
        model: String,
        request: LlmRequest,
        declarations: List<com.google.adk.kt.types.FunctionDeclaration>,
        stream: Boolean = false,
    ): JSONObject {
        val body = JSONObject().put("model", model).put("temperature", 0)
        val messages = JSONArray()
        // ADK 把人设放在 config.systemInstruction，不在 contents 里；漏掉它会丢掉全部规则，
        // 模型就会反复要工具、臆造工具名。这里必须先补一条 system 消息。
        request.config.systemInstruction?.let { instruction ->
            val text = instruction.parts.mapNotNull { it.text?.takeIf(String::isNotBlank) }.joinToString("\n")
            if (text.isNotBlank()) messages.put(JSONObject().put("role", "system").put("content", text))
        }
        for (content in request.contents) {
            // 并行工具调用会被 ADK 合并进同一条消息；必须逐个回成 tool 消息，
            // 否则有一个 tool_call 没有对应结果，真实模型会认为没查到而反复重试。
            val results = content.parts.mapNotNull { it.functionResponse }
            if (results.isEmpty()) messages.put(message(content)) else results.forEach { messages.put(toolMessage(it)) }
        }
        body.put("messages", messages)
        val tools = JSONArray()
        for (declaration in declarations) {
            tools.put(JSONObject().put("type", "function").put("function", function(declaration)))
        }
        if (tools.length() > 0) body.put("tools", tools)
        body.put("stream", stream)
        return body
    }

    private fun message(content: Content): JSONObject {
        val role = when (content.role) {
            "model" -> "assistant"
            "function", "tool" -> "tool"
            else -> "user"
        }
        val texts = content.parts.mapNotNull { it.text?.takeIf(String::isNotBlank) }
        val calls = content.parts.mapNotNull { it.functionCall }
        return when {
            calls.isNotEmpty() -> JSONObject()
                .put("role", "assistant")
                .put("content", texts.joinToString("\n"))
                .put("tool_calls", JSONArray().apply {
                    for (call in calls) put(JSONObject()
                        .put("id", call.id ?: call.name)
                        .put("type", "function")
                        .put("function", JSONObject().put("name", call.name).put("arguments", JSONObject(call.args).toString())))
                })
            else -> JSONObject().put("role", role).put("content", texts.joinToString("\n"))
        }
    }

    /** 每个工具调用单独回一条 tool 消息；出站前重建载荷，不直接序列化 ADK 的响应。 */
    private fun toolMessage(result: com.google.adk.kt.types.FunctionResponse): JSONObject {
        val card = (result.response["summary"] as? Map<*, *>)?.let { JSONObject(it) }
        val payload = toolPayload(
            result.name, result.response["status"] as? String, card,
        )
        return JSONObject().put("role", "tool").put("tool_call_id", result.id ?: result.name)
            .put("content", JSONObject(payload).toString())
    }

    /** 仅允许各工具对应的统计字段。分组按原顺序匿名发送，名称及筛选条件留在手机。 */
    internal fun toolPayload(tool: String, status: String?, card: JSONObject?): Map<String, Any> {
        val safeStatus = status?.takeIf { it in toolStatuses } ?: "unavailable"
        val payload = mutableMapOf<String, Any>("status" to safeStatus)
        // 本地错误可能包含澄清时选中的商户、账户或继承的条件。
        when (safeStatus) {
            "invalid_filter" -> payload["message"] = "查询条件无效，请检查条件或改用用户原话中的关键词"
            "no_match" -> payload["message"] = "没有符合条件的账单"
            "unavailable" -> payload["message"] = "本地查询暂不可用"
        }
        if (safeStatus != "ok" || card == null) return payload
        val kind = card.opt("kind") as? String ?: return payload
        val expected = when (tool) {
            "ledger_summary" -> setOf("summary")
            "ledger_breakdown" -> setOf("breakdown")
            "ledger_compare" -> setOf("compare", "report")
            "ledger_trend" -> setOf("trend")
            else -> return payload
        }
        if (kind !in expected) return payload
        val summary = buildMap<String, Any> {
            put("kind", kind)
            putAll(dates(card, "from", "through"))
            putEnum(card, "direction", "INCOME", "EXPENSE")
            when (kind) {
                "summary" -> {
                    putEnum(card, "metric", "amount", "count", "both")
                    card.optJSONObject("totals")?.let {
                        put("totals", numbers(it, "income", "expense", "balance", "incomeCount", "expenseCount"))
                    }
                }
                "breakdown" -> {
                    putEnum(card, "groupBy", "merchant", "category")
                    put("rows", items(card, "rows", 10) { numbers(it, "amount", "count") })
                }
                "compare", "report" -> {
                    putAll(numbers(card, "current", "base", "delta", "ratio"))
                    putEnum(card, "trend", "higher", "lower", "flat")
                    if (kind == "compare") {
                        putEnum(card, "metric", "amount", "count")
                        putAll(dates(card, "baseFrom", "baseThrough"))
                    } else {
                        putAll(numbers(card, "count", "previousDelta"))
                        put("basePeriods", items(card, "basePeriods", 3) { dates(it, "from", "through") })
                        put("rows", items(card, "rows", 3) { numbers(it, "amount", "count", "delta") })
                    }
                }
                "trend" -> {
                    putEnum(card, "groupBy", "week", "month")
                    put("series", items(card, "series", 200) {
                        dates(it, "from", "through") + numbers(it, "income", "expense", "incomeCount", "expenseCount")
                    })
                }
            }
        }
        payload["summary"] = summary
        return payload
    }

    private fun MutableMap<String, Any>.putEnum(source: JSONObject, key: String, vararg allowed: String) {
        val value = source.opt(key)
        if (value is String && value in allowed) put(key, value)
    }

    private fun numbers(source: JSONObject, vararg keys: String): Map<String, Number> = buildMap {
        for (key in keys) {
            when (val value = source.opt(key)) {
                is Int, is Long -> put(key, value as Number)
                is Double -> if (value.isFinite()) put(key, value)
            }
        }
    }

    private fun dates(source: JSONObject, vararg keys: String): Map<String, String> = buildMap {
        for (key in keys) {
            val value = source.opt(key) as? String ?: continue
            if (value.length == 10 && runCatching { java.time.LocalDate.parse(value) }.isSuccess) put(key, value)
        }
    }

    private fun items(source: JSONObject, key: String, limit: Int, project: (JSONObject) -> Map<String, Any>): List<Map<String, Any>> {
        val rows = source.optJSONArray(key) ?: return emptyList()
        return (0 until minOf(rows.length(), limit)).mapNotNull { index ->
            rows.optJSONObject(index)?.let(project)?.takeIf { it.isNotEmpty() }
        }
    }

    fun function(declaration: com.google.adk.kt.types.FunctionDeclaration): JSONObject =
        JSONObject()
            .put("name", declaration.name)
            .put("description", declaration.description ?: "")
            .put("parameters", schema(declaration.parameters))

    fun schema(schema: Schema?): JSONObject {
        val out = JSONObject()
        if (schema == null) return out.put("type", "object").put("properties", JSONObject())
        out.put("type", schema.type?.name?.lowercase() ?: "object")
        schema.description?.let { out.put("description", it) }
        schema.properties?.takeIf { it.isNotEmpty() }?.let { properties ->
            out.put("properties", JSONObject().apply {
                properties.forEach { (key, value) -> put(key, schema(value)) }
            })
        }
        schema.items?.let { out.put("items", schema(it)) }
        schema.required?.takeIf { it.isNotEmpty() }?.let { out.put("required", JSONArray(it)) }
        schema.enum?.takeIf { it.isNotEmpty() }?.let { out.put("enum", JSONArray(it)) }
        return out
    }

    /** 校验出站 body：只允许白名单键，字符串不得为空对象占位符。 */
    fun validate(body: JSONObject) {
        require(body.keys().asSequence().all { it in setOf("model", "messages", "tools", "temperature", "stream") }) {
            "出站请求包含未允许的字段"
        }
        val messages = body.getJSONArray("messages")
        for (i in 0 until messages.length()) {
            val message = messages.getJSONObject(i)
            require(message.keys().asSequence().all { it in MESSAGE_KEYS }) { "出站消息包含未允许的字段" }
            require(!message.has("name")) { "出站消息不得携带名称" }
        }
    }

    /** 把 OpenAI 兼容响应转成 ADK 的 LlmResponse；工具调用与文本都走 Part。 */
    fun response(raw: JSONObject): LlmResponse {
        raw.optJSONObject("error")?.let { error ->
            return LlmResponse.builder().errorMessage(error.optString("message", "模型服务返回错误")).build()
        }
        val message = raw.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
        val parts = mutableListOf<Part>()
        // OpenAI 兼容响应在没有文本时把 content 设为 null，不能当成字符串 "null" 发回去。
        message?.opt("content")?.takeIf { it != JSONObject.NULL }?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() && it != "null" }?.let { parts += Part(text = it) }
        message?.optJSONArray("tool_calls")?.let { calls ->
            for (i in 0 until calls.length()) {
                val call = calls.optJSONObject(i) ?: continue
                val fn = call.optJSONObject("function") ?: continue
                val args = runCatching { JSONObject(fn.optString("arguments", "{}")) }.getOrDefault(JSONObject())
                parts += Part(functionCall = FunctionCall(
                    name = fn.optString("name"),
                    args = args.keys().asSequence().associateWith { args.get(it) },
                    id = call.optString("id").takeIf { it.isNotBlank() },
                ))
            }
        }
        return LlmResponse.builder().content(Content(role = "model", parts = parts)).build()
    }

    /** 流式分片里的文本增量；首片常带 content:null，不能当成字符串 "null" 显示。 */
    fun textDelta(chunk: JSONObject): String =
        chunk.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")
            ?.opt("content")?.takeIf { it != JSONObject.NULL }?.toString().orEmpty()

    /** 工具调用在流式响应里被拆成多片，只能按 index 累加后再拼回完整调用。 */
    fun accumulate(chunk: JSONObject, calls: MutableMap<Int, FunctionCallDraft>): Boolean {
        val deltas = chunk.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")
            ?.optJSONArray("tool_calls") ?: return false
        for (i in 0 until deltas.length()) {
            val delta = deltas.optJSONObject(i) ?: continue
            val draft = calls.getOrPut(delta.optInt("index", i)) { FunctionCallDraft() }
            delta.optString("id").takeIf { it.isNotBlank() }?.let { draft.id = it }
            val fn = delta.optJSONObject("function")
            fn?.optString("name")?.takeIf { it.isNotBlank() }?.let { draft.name = it }
            fn?.optString("arguments")?.takeIf { it.isNotEmpty() }?.let { fragment ->
                // 少数中转站按累计方式回传参数（每片都是完整 JSON），直接追加会拼出无效参数。
                if (fragment.startsWith("{") && runCatching { JSONObject(draft.arguments.toString()) }.isSuccess) {
                    draft.arguments.setLength(0)
                }
                draft.arguments.append(fragment)
            }
        }
        return true
    }

    class FunctionCallDraft {
        var id: String? = null
        var name: String = ""
        val arguments = StringBuilder()

        fun toCall(): FunctionCall {
            val args = runCatching { JSONObject(arguments.toString()) }.getOrDefault(JSONObject())
            return FunctionCall(name = name, args = args.keys().asSequence().associateWith { args.get(it) }, id = id)
        }
    }

    /** 流式结束后把累计文本和工具调用拼成一次完整响应，ADK 只看到普通的一次模型返回。 */
    fun response(text: String, calls: List<FunctionCall>): LlmResponse {
        val parts = mutableListOf<Part>()
        text.trim().takeIf { it.isNotEmpty() }?.let { parts += Part(text = it) }
        calls.forEach { parts += Part(functionCall = it) }
        return LlmResponse.builder().content(Content(role = "model", parts = parts)).build()
    }
}

/** 传输层可注入假实现，测试不需要真实网络。 */
interface AssistantTransport {
    suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject

    /** 流式分片。默认不支持，模型层会回落到 [complete]。 */
    fun stream(url: String, apiKey: String, body: JSONObject): Flow<JSONObject> = emptyFlow()
}

/** 零依赖 HTTP 实现；超时同时覆盖连接与读取，取消时中断协程。 */
class HttpAssistantTransport(private val timeoutMs: Int = 30_000) : AssistantTransport {
    // 阻塞读取期间不会经过协程挂起点。由独立 IO 协程在取消和正常收尾时关闭连接。
    private suspend fun <T> HttpURLConnection.connected(block: suspend () -> T): T = coroutineScope {
        val closer = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                disconnect()
            }
        }
        try {
            ensureActive()
            block()
        } finally {
            closer.cancel()
        }
    }

    override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val parsed = URL(url)
        require(parsed.protocol == "http" || parsed.protocol == "https") { "仅支持 HTTP 或 HTTPS 地址" }
        val connection = (parsed.openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            requestMethod = "POST"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Authorization", "Bearer $apiKey")
            // 部分中转/CDN 会强制压缩，未解压的响应无法解析，这里明确要求原样传输。
            setRequestProperty("Accept-Encoding", "identity")
        }
        connection.connected {
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            coroutineContext.ensureActive()
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.use(BufferedReader::readText).orEmpty()
            coroutineContext.ensureActive()
            if (code !in 200..299) throw AssistantHttpException(code, text.take(200))
            // 服务地址填错时常返回 HTML 错误页，这里给出可照做的提示而不是笼统的中断。
            runCatching { JSONObject(text) }.getOrElse { throw AssistantProtocolException("模型服务返回的不是有效数据") }
        }
    }

    /** 逐行解析 SSE（`data: {...}`）；服务不支持流式时返回空流，由模型层回落。 */
    override fun stream(url: String, apiKey: String, body: JSONObject): Flow<JSONObject> = flow {
        val parsed = URL(url)
        require(parsed.protocol == "http" || parsed.protocol == "https") { "仅支持 HTTP 或 HTTPS 地址" }
        val connection = (parsed.openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            requestMethod = "POST"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("Accept", "text/event-stream")
            setRequestProperty("Accept-Encoding", "identity")
        }
        connection.connected {
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code !in 200..299) {
                val text = connection.errorStream?.bufferedReader()?.use(BufferedReader::readText).orEmpty()
                throw AssistantHttpException(code, text.take(200))
            }
            connection.inputStream.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data == "[DONE]") break
                    if (data.isEmpty()) continue
                    // 心跳或非 JSON 的行直接跳过，避免一行坏数据中断整段回复。
                    runCatching { JSONObject(data) }.getOrNull()?.let { emit(it) }
                }
            }
        }
    }.flowOn(Dispatchers.IO)
}

/** 保留状态码，界面据此区分认证失败、限流和超时。 */
class AssistantHttpException(val code: Int, val body: String) : Exception("HTTP $code")

/** 服务在流里返回业务错误（如模型不可用），与 HTTP 状态码无关。 */
class AssistantServiceException(message: String) : Exception(message)

/** 返回内容不是可解析的 JSON，通常是服务地址填错或不是 OpenAI 兼容接口。 */
class AssistantProtocolException(message: String) : Exception(message)
