package net.ankio.ledger.assistant

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import net.ankio.ledger.core.Capture
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.ParsedBill
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.core.Source
import net.ankio.ledger.data.LedgerRecord
import net.ankio.ledger.data.LedgerStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId

/**
 * 出站隔离的验收测试：用真实测试账本和可控假传输，
 * 检查模型实际收到的每一次请求都不含金额、商户、备注或卡片字段。
 */
@RunWith(AndroidJUnit4::class)
class AssistantRuntimeTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val zone = ZoneId.systemDefault()
    private fun at(day: String) = LocalDate.parse(day).atStartOfDay(zone).toInstant().toEpochMilli()

    private fun row(day: String, amount: Long, merchant: String, note: String = "") = LedgerRecord(
        capture = Capture(Source.MANUAL, "runtime-test", "", at(day)),
        bill = ParsedBill(amount, Direction.EXPENSE, merchant, "餐饮", at(day), null, true, "", true),
        state = RecordState.POSTED,
        note = note,
    )

    /** 记录每次请求并按脚本返回响应。 */
    private class FakeTransport(private val script: List<JSONObject>) : AssistantTransport {
        val requests = mutableListOf<JSONObject>()
        private var index = 0
        override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
            requests += JSONObject(body.toString())
            return script.getOrElse(index++) { text("已完成") }
        }

        companion object {
            fun toolCall(name: String, arguments: String, id: String = "call_1") = JSONObject().put(
                "choices", org.json.JSONArray().put(JSONObject().put("message", JSONObject()
                    .put("role", "assistant").put("content", JSONObject.NULL)
                    .put("tool_calls", org.json.JSONArray().put(JSONObject()
                        .put("id", id).put("type", "function")
                        .put("function", JSONObject().put("name", name).put("arguments", arguments))))))
            )
            fun text(content: String) = JSONObject().put(
                "choices", org.json.JSONArray().put(JSONObject().put("message", JSONObject()
                    .put("role", "assistant").put("content", content)))
            )
            /** 一次响应里并行请求多个工具，ADK 会把结果合并进同一条消息。 */
            fun toolCalls(vararg calls: Pair<String, String>) = JSONObject().put(
                "choices", org.json.JSONArray().put(JSONObject().put("message", JSONObject()
                    .put("role", "assistant").put("content", JSONObject.NULL)
                    .put("tool_calls", org.json.JSONArray().apply {
                        calls.forEachIndexed { index, (name, arguments) ->
                            put(JSONObject().put("id", "call_$index").put("type", "function")
                                .put("function", JSONObject().put("name", name).put("arguments", arguments)))
                        }
                    })))
            )
            fun error(message: String) = JSONObject().put("error", JSONObject().put("message", message))
        }
    }

    private fun withStore(block: (LedgerStore) -> Unit) {
        val name = "runtime-${System.nanoTime()}.db"
        val store = LedgerStore(context, name)
        try {
            block(store)
        } finally {
            store.close()
            context.deleteDatabase(name)
        }
    }

    /** 工具结果把查询数据交给模型，但内部条件字段和备注不出站。 */
    @Test
    fun toolResultCarriesQueryDataButNotNotes() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 123456, "秘密商户", "私密备注")))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_list", """{"from":"2026-11-01","through":"2026-11-30"}"""),
            FakeTransport.text("这个月有一笔 1234.56 元"),
        ))
        val cards = mutableListOf<JSONObject>()
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1",
                apiKey = "test-key",
                model = "test-model",
                question = "这个月花了多少",
                onCard = { cards += it },
            )
        }
        assertEquals("ok", result.status)
        // 明细类查询只用文字回答，不再弹卡片。
        assertTrue(cards.isEmpty())
        assertEquals(2, transport.requests.size)

        // 第一次请求：只有用户问句与工具声明。
        val first = transport.requests[0].toString()
        assertTrue("first=$first", first.contains("这个月花了多少"))
        // 人设放在 config.systemInstruction，出站时必须补成 system 消息，否则模型没有规则可用。
        assertTrue("first=$first", first.contains("你是花有谱记账应用的查账助手"))
        assertFalse("first=$first", first.contains("秘密商户"))
        assertFalse("first=$first", first.contains("私密备注"))
        assertFalse("first=$first", first.contains("123456"))

        // 第二次请求：查询结果随工具消息回给模型，内部条件和备注不出站。
        val second = transport.requests[1].toString()
        assertTrue("second=$second", second.contains("status"))
        assertTrue("second=$second", second.contains("123456"))
        assertTrue("second=$second", second.contains("秘密商户"))
        assertFalse("second=$second", second.contains("私密备注"))
        assertFalse("second=$second", second.contains("detail"))
        // 明细行只留模型答题需要的字段：本地记录 ID、精确时间戳和内部状态都不出站。
        val messages = transport.requests[1].getJSONArray("messages")
        val toolContent = (0 until messages.length())
            .map { messages.getJSONObject(it) }
            .first { it.optString("role") == "tool" }
            .getString("content")
        val row = JSONObject(toolContent).getJSONObject("card").getJSONArray("rows").getJSONObject(0)
        assertTrue("row=$row", row.has("merchant"))
        assertFalse("row=$row", row.has("id"))
        assertFalse("row=$row", row.has("occurredAt"))
        assertFalse("row=$row", row.has("state"))
        assertFalse("row=$row", row.has("note"))
    }

    /** 内容类问题即使模型调了统计工具，也不向页面交卡片（实测模型会为归纳商户改调 breakdown）。 */
    @Test
    fun contentQuestionSuppressesCards() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, "小馆")))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_breakdown", """{"from":"2026-11-01","through":"2026-11-30","groupBy":"merchant"}"""),
            FakeTransport.text("这个月吃了小馆"),
        ))
        val cards = mutableListOf<JSONObject>()
        runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1", apiKey = "k", model = "m",
                question = "这个月我都吃了什么", onCard = { cards += it },
            )
        }
        assertTrue("cards=$cards", cards.isEmpty())
    }

    /** 金额类问题仍要出卡，内容词判断不能误伤「餐饮花了多少」。 */
    @Test
    fun amountQuestionStillEmitsCard() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, "小馆")))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_summary", """{"from":"2026-11-01","through":"2026-11-30"}"""),
            FakeTransport.text("这个月餐饮花了 10.00 元"),
        ))
        val cards = mutableListOf<JSONObject>()
        runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1", apiKey = "k", model = "m",
                question = "这个月餐饮花了多少", onCard = { cards += it },
            )
        }
        assertEquals(1, cards.size)
    }

    /** 商户有多个匹配时，运行层把候选交给页面，不自己挑一个。 */
    @Test
    fun ambiguousMerchantSurfacesChoice() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, "美团外卖"), row("2026-11-03", 2000, "美团酒店")))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_summary", """{"from":"2026-11-01","through":"2026-11-30","merchant":"美团"}"""),
            FakeTransport.text("你要查美团外卖还是美团酒店？"),
        ))
        val choices = mutableListOf<JSONObject>()
        runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1", apiKey = "k", model = "m",
                question = "美团花了多少", onCard = {}, onChoice = { choices += it },
            )
        }
        assertEquals(1, choices.size)
        assertEquals("merchant", choices[0].getString("field"))
        assertEquals(2, choices[0].getJSONArray("candidates").length())
    }

    /** 历史回放只带问句与状态，不带上一轮的卡片数字。 */
    @Test
    fun replayHistoryExcludesLedgerNumbers() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 987654, "秘密商户")))
        val transport = FakeTransport(listOf(FakeTransport.text("好的")))
        runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1",
                apiKey = "test-key",
                model = "test-model",
                question = "那上个月呢",
                history = listOf("这个月花了多少" to "ok"),
                onCard = {},
            )
        }
        val sent = transport.requests.single().toString()
        assertTrue(sent.contains("这个月花了多少"))
        assertTrue(sent.contains("那上个月呢"))
        assertFalse(sent.contains("987654"))
    }

    /** 解释生成失败时，已产出的卡片仍然可用。 */
    @Test
    fun explanationFailureKeepsCard() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 4500, "商户A")))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_summary", """{"from":"2026-11-01","through":"2026-11-30"}"""),
            FakeTransport.error("rate limited"),
        ))
        val cards = mutableListOf<JSONObject>()
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1", apiKey = "k", model = "m",
                question = "这个月花了多少", onCard = { cards += it },
            )
        }
        assertEquals("failed", result.status)
        assertEquals(1, cards.size)
        assertEquals(4500L, cards[0].getJSONObject("totals").getLong("expense"))
    }

    /** 模型尝试写账本时，工具拒绝且账本不变。 */
    @Test
    fun writeAttemptIsRejected() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, "商户A")))
        val before = store.readableDatabase.rawQuery("SELECT COUNT(*) FROM records", null).use { it.moveToFirst(); it.getInt(0) }
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_summary", """{"from":"2026-11-01","through":"2026-11-30"}"""),
            FakeTransport.text("没有找到可修改的账单"),
        ))
        runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1", apiKey = "k", model = "m",
                question = "帮我删掉昨天那笔", onCard = {},
            )
        }
        val after = store.readableDatabase.rawQuery("SELECT COUNT(*) FROM records", null).use { it.moveToFirst(); it.getInt(0) }
        assertEquals(before, after)
        // 第一次请求里只有四个只读工具，没有写入工具。
        val tools = transport.requests[0].getJSONArray("tools")
        val names = (0 until tools.length()).map { tools.getJSONObject(it).getJSONObject("function").getString("name") }
        assertEquals(setOf("ledger_summary", "ledger_breakdown", "ledger_compare", "ledger_trend", "ledger_list"), names.toSet())
    }

    /** 并行工具调用必须逐个回 tool 消息，缺一条真实模型会认为没查到而反复重试。 */
    @Test
    fun parallelToolCallsEachGetResultMessage() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 6600, "秘密商户")))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCalls(
                "ledger_summary" to """{"from":"2026-11-01","through":"2026-11-30"}""",
                "ledger_breakdown" to """{"from":"2026-11-01","through":"2026-11-30","groupBy":"category"}""",
            ),
            FakeTransport.text("已为你查到，结果见下方卡片"),
        ))
        runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1", apiKey = "k", model = "m",
                question = "这个月花了多少", onCard = {},
            )
        }
        val second = transport.requests[1]
        val messages = second.getJSONArray("messages")
        val toolMessages = (0 until messages.length())
            .map { messages.getJSONObject(it) }
            .filter { it.optString("role") == "tool" }
        assertEquals(2, toolMessages.size)
        assertEquals(setOf("call_0", "call_1"), toolMessages.map { it.getString("tool_call_id") }.toSet())
        // 两个工具的结果都要带上金额，模型才能基于完整数据回答。
        assertTrue(second.toString().contains("6600"))
        assertFalse(second.toString().contains("秘密商户"))
    }
}
