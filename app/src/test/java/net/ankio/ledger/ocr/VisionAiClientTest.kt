package net.ankio.ledger.ocr

import kotlinx.coroutines.runBlocking
import net.ankio.ledger.core.Direction
import net.ankio.ledger.data.MerchantNames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** 视觉 AI 的解析与重试；传输层用假实现，不访问网络。 */
class VisionAiClientTest {
    private val receivedAt = 1_800_000_000_000L

    @Test fun emptyOrPlaceholderMerchantPreservesAmountAndDirection() = runBlocking {
        for (raw in listOf("null", "\"\"", "\"支付宝扣款\"", "\"支付宝支出\"", "\"付款成功\"",
            "\"收款方：支付宝扣款\"", "\"转账给：支付宝扣款\"", "\"收款方账号：abc***\"")) {
            val content = """{"is_bill":true,"amount":"10.00","direction":"expense","merchant":$raw}"""
            val bill = client { openAi(content) }.recognize(byteArrayOf(1), VisionAiConfig(model = "test"), "key", receivedAt)!!
            assertEquals("", bill.merchant)
            assertEquals(1000L, bill.amountCents)
            assertEquals(Direction.EXPENSE, bill.direction)
        }
    }

    @Test fun paymentDetailsCannotBecomeModelMerchants() = runBlocking {
        for (detail in listOf("付款方式：余额", "收款方：支付方式:银行卡", "扣款")) {
            val content = """{"is_bill":true,"amount":"10.00","direction":"expense","merchant":"$detail"}"""
            val bill = client { openAi(content) }.recognize(byteArrayOf(1), VisionAiConfig(model = "test"), "key", receivedAt)!!
            assertEquals(detail, "", bill.merchant)
            assertEquals(1000L, bill.amountCents)
            assertEquals(Direction.EXPENSE, bill.direction)
        }
    }

    @Test fun paymentDetailsCannotBecomeProfileKeys() {
        for (detail in listOf("付款方式：余额", "收款方：支付方式:银行卡", "扣款")) {
            assertNull(detail, MerchantNames.key(detail))
        }
        assertNotNull(MerchantNames.key("合成余额书店"))
    }

    @Test fun labeledMerchantKeepsTheRealStoreName() = runBlocking {
        val content = """{"is_bill":true,"amount":"10.00","direction":"expense","merchant":"收款方：合成支付宝扣款 A店"}"""
        val bill = client { openAi(content) }.recognize(byteArrayOf(1), VisionAiConfig(model = "test"), "key", receivedAt)!!
        assertEquals("合成支付宝扣款 A店", bill.merchant)
    }

    private fun openAi(content: String) =
        """{"choices":[{"message":{"role":"assistant","content":${org.json.JSONObject.quote(content)}}}]}"""

    private fun client(response: () -> String) = VisionAiClient(VisionAiTransport { _, _, _ -> response() })

    @Test
    fun `parses structured bill from markdown fenced content`() = runBlocking {
        val content = """
            ```json
            {"is_bill":true,"amount":"12.34","direction":"expense","merchant":"星巴克","occurred_at":"2026-12-03 14:30:00","transaction_id":"2026120312345678","refund":null,"confidence":0.98}
            ```
        """.trimIndent()
        val bill = client { openAi(content) }.recognize(byteArrayOf(1), VisionAiConfig(model = "test"), "key", receivedAt)
        assertNotNull(bill)
        assertEquals(1234L, bill!!.amountCents)
        assertEquals(Direction.EXPENSE, bill.direction)
        assertEquals("星巴克", bill.merchant)
        assertEquals("2026120312345678", bill.transactionId)
        assertNull(bill.refund)
        assertEquals("", bill.reason)
    }

    @Test
    fun `fills date from status bar time using received day`() = runBlocking {
        // 用本地时区的固定晚上时间，避免 CI 的 UTC 时区把 13:25 判成未来而退到前一天。
        val zone = ZoneId.systemDefault()
        val receivedAt = LocalDate.of(2027, 1, 15).atTime(20, 0).atZone(zone).toInstant().toEpochMilli()
        val bill = client { openAi("""{"is_bill":true,"amount":"16.58","direction":"expense","merchant":"店","occurred_at":"13:25"}""") }
            .recognize(byteArrayOf(1), VisionAiConfig(model = "test"), "key", receivedAt)
        assertNotNull(bill)
        // 状态栏只给时分，解析时用识别当天的日期补全。
        val expected = LocalDate.ofInstant(Instant.ofEpochMilli(receivedAt), zone)
            .atTime(13, 25).atZone(zone).toInstant().toEpochMilli()
        assertEquals(expected, bill!!.occurredAt)
        assertFalse(bill.reason.contains("时间不明确"))
    }

    @Test
    fun `parses category suggestion for the resolver`() = runBlocking {
        val bill = client { openAi("""{"is_bill":true,"amount":"16.58","direction":"expense","merchant":"朴大叔拌饭","category":"餐饮/日常用餐","occurred_at":"2026-12-03 13:25:00"}""") }
            .recognize(byteArrayOf(1), VisionAiConfig(model = "test"), "key", receivedAt, listOf("餐饮", "餐饮/日常用餐"))
        assertEquals("餐饮/日常用餐", bill!!.category)
    }

    @Test
    fun `blank category becomes null`() = runBlocking {
        val bill = client { openAi("""{"is_bill":true,"amount":"1","direction":"expense","merchant":"店","category":"","occurred_at":"2026-12-03 13:25:00"}""") }
            .recognize(byteArrayOf(1), VisionAiConfig(model = "test"), "key", receivedAt)
        assertNull(bill!!.category)
    }

    @Test
    fun `prompt lists allowed categories`() = runBlocking {
        var body = ""
        val client = VisionAiClient(VisionAiTransport { _, _, value -> body = value; openAi("""{"is_bill":false}""") })
        client.recognize(byteArrayOf(1), VisionAiConfig(model = "test"), "key", receivedAt, listOf("餐饮", "交通"))
        // 分类列表必须原样进入提示词，模型才能只从账本已有的值里选。
        assertTrue(body.contains("餐饮、交通"))
    }

    @Test
    fun `prompt includes merchant profiles`() = runBlocking {
        var body = ""
        val client = VisionAiClient(VisionAiTransport { _, _, value -> body = value; openAi("""{"is_bill":false}""") })
        client.recognize(
            byteArrayOf(1), VisionAiConfig(model = "test"), "key", receivedAt,
            listOf("餐饮"), listOf(CategoryHint("合成咖啡店", "餐饮/咖啡")),
        )
        // 档案只注入商户名和分类，供模型参考。
        assertTrue(body.contains("合成咖啡店 → 餐饮/咖啡"))
    }

    @Test
    fun `returns null when model says not a bill`() = runBlocking {
        val bill = client { openAi("""{"is_bill":false}""") }
            .recognize(byteArrayOf(1), VisionAiConfig(model = "test"), "key", receivedAt)
        assertNull(bill)
    }

    @Test
    fun `drops malformed transaction id but keeps amount`() = runBlocking {
        val bill = client { openAi("""{"is_bill":true,"amount":"9.90","direction":"expense","merchant":"店","occurred_at":"2026-12-03 14:30:00","transaction_id":"abc"}""") }
            .recognize(byteArrayOf(1), VisionAiConfig(model = "test"), "key", receivedAt)
        assertNotNull(bill)
        assertEquals(990L, bill!!.amountCents)
        assertNull(bill.transactionId)
    }

    @Test
    fun `keeps reason when fields are missing`() = runBlocking {
        val bill = client { openAi("""{"is_bill":true,"amount":"","direction":"","merchant":"","occurred_at":""}""") }
            .recognize(byteArrayOf(1), VisionAiConfig(model = "test"), "key", receivedAt)
        assertNotNull(bill)
        assertNull(bill!!.amountCents)
        assertNull(bill.direction)
        assert(bill.reason.contains("金额不明确"))
    }

    @Test
    fun `retries configured number of times before failing`() = runBlocking {
        var calls = 0
        val failing = VisionAiClient(VisionAiTransport { _, _, _ ->
            calls++
            throw java.io.IOException("boom")
        })
        runCatching { failing.recognize(byteArrayOf(1), VisionAiConfig(model = "test", retries = 2), "key", receivedAt) }
        assertEquals(3, calls)
    }

    @Test fun revokedAfterFailureStopsRetry() = runBlocking {
        var calls = 0
        val client = VisionAiClient(VisionAiTransport { _, _, _ ->
            calls++
            throw java.io.IOException("synthetic")
        })
        runCatching { client.recognize(byteArrayOf(1), VisionAiConfig(model = "test", retries = 2),
            "synthetic", receivedAt, stillAllowed = { calls == 0 }) }
        assertEquals(1, calls)
    }

    @Test
    fun `retry stops at first success`() = runBlocking {
        var calls = 0
        val client = VisionAiClient(VisionAiTransport { _, _, _ ->
            calls++
            if (calls == 1) throw java.io.IOException("transient")
            openAi("""{"is_bill":true,"amount":"1.00","direction":"expense","merchant":"店","occurred_at":"2026-12-03 14:30:00"}""")
        })
        val bill = client.recognize(byteArrayOf(1), VisionAiConfig(model = "test", retries = 2), "key", receivedAt)
        assertNotNull(bill)
        assertEquals(2, calls)
    }

    @Test
    fun `fetchModels parses deduplicates and sorts OpenAI model list`() = runBlocking {
        var requestedUrl = ""
        val transport = object : VisionAiTransport {
            override suspend fun post(url: String, apiKey: String, body: String): String = ""
            override suspend fun get(url: String, apiKey: String): String {
                requestedUrl = url
                return """{"object":"list","data":[{"id":"gpt-4o"},{"id":"deepseek-chat"},{"id":"gpt-4o"},{"id":"  "}]}"""
            }
        }
        val models = VisionAiClient(transport).fetchModels("https://api.example.com/v1/", "key")
        assertEquals("https://api.example.com/v1/models", requestedUrl)
        assertEquals(listOf("deepseek-chat", "gpt-4o"), models)
    }
}
