package net.ankio.ledger.ocr

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.ParsedBill
import net.ankio.ledger.core.PaymentApps
import net.ankio.ledger.core.isTrustedMerchant
import net.ankio.ledger.data.CategoryResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/** 设置加密、入口判定与回退路径；不访问真实网络。 */
class VisionAiRecognitionTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val settings get() = VisionAiSettings(context)

    @Test fun mergeUsesTrustedNamesIndependentlyOfAmountAgreement() = runBlocking {
        settings.save(true, true, "custom", "https://example.invalid/v1", "model", 0, "key")
        val queried = mutableListOf<String>()
        val memory = CategoryMemory { name, direction ->
            queried += name
            val category = when (name) {
                "合成早餐铺" -> "餐饮"
                "合成支付宝便利店" -> "购物"
                else -> null
            }
            CategoryMemory.builtIn.suggest(name, direction).copy(memory = category, categories = listOf("餐饮", "购物", "其他支出"))
        }
        suspend fun merged(
            local: String, model: String, amount: String = "10.00", origin: String = "image",
        ): ParsedBill {
            val localBill = ParsedBill(1000L, Direction.EXPENSE, local, "其他", 1_800_000_000_000L, null, true, "")
            val backend = RecognitionBackend { _, _, _, _, _, _ -> RecognitionResult("合成", localBill, engine = "local") }
            val content = """{"is_bill":true,"amount":"$amount","direction":"expense","merchant":"$model"}"""
            val vision = VisionAiClient(VisionAiTransport { _, _, _ ->
                """{"choices":[{"message":{"content":${org.json.JSONObject.quote(content)}}}]}"""
            })
            val result = OcrClient(context, backend, vision, settings, memory)
                .recognizePrepared(byteArrayOf(1), origin = origin)
            assertEquals("vision_ai", result.engine)
            return result.bill!!
        }
        for (placeholder in listOf("", "支付宝扣款", "支付宝支出", "付款成功", "收款方：支付宝扣款", "扣款", "付款方式：余额")) {
            assertEquals("合成早餐铺", merged("合成早餐铺", placeholder).merchant)
            assertEquals("合成早餐铺", merged(placeholder, "合成早餐铺").merchant)
            val unknown = merged(placeholder, "支付宝扣款", origin = "shake:${PaymentApps.ALIPAY}")
            assertEquals("支付宝支出", unknown.merchant)
            assertFalse(unknown.merchantTrusted)
            assertTrue(unknown.reliable)
        }
        assertFalse(merged("合成早餐铺", "支付宝扣款", "11.00").reliable)
        assertEquals("未填写商户", merged("", "", origin = "image").merchant)
        assertTrue("合成早餐铺" in queried)
        assertTrue(queried.all { it.isEmpty() || isTrustedMerchant(it) })
        queried.clear()
        val conflict = merged("合成早餐铺", "合成支付宝便利店", origin = "image")
        assertEquals("合成支付宝便利店", conflict.merchant)
        assertEquals("购物", conflict.category)
        assertEquals(listOf(conflict.merchant), queried.filter { it.isNotEmpty() })
        assertEquals("餐饮", merged("合成早餐铺", "收款方：支付宝扣款").category)
        assertEquals("餐饮", merged("合成早餐铺", "付款方式：余额").category)
    }

    @Before
    fun reset() {
        settings.save(false, false, "custom", "", "", 1, null)
        settings.clearApiKey()
        settings.setVisionCapabilityEnabled(true)
    }

    @Test
    fun settingsRoundTripKeepsKeyEncrypted() {
        settings.save(true, true, "custom", "https://example.invalid/v1", "model", 2, "secret-key")
        val config = settings.config()
        assertTrue(config.enabled)
        assertTrue(config.consent)
        assertEquals("https://example.invalid/v1", config.baseUrl)
        assertEquals("model", config.model)
        assertEquals(2, config.retries)
        assertTrue(config.hasApiKey)
        assertEquals("secret-key", settings.apiKey())
        // 明文 Key 不能出现在偏好文件里。
        val raw = context.getSharedPreferences("vision_ai", android.content.Context.MODE_PRIVATE)
            .getString("apiKeyCipher", null)
        assertTrue(raw != null && !raw.contains("secret-key"))
    }

    @Test
    fun undecryptableCipherIsReportedForRewrite() {
        settings.save(true, true, "custom", "https://example.invalid/v1", "model", 0, "secret-key")
        // 模拟升级/重装或系统清理 KeyStore 后：密文还在，但已经解不开。
        // 这一步不能静默当作「已配置」，否则界面显示已保存而 AI 实际不生效。
        context.getSharedPreferences("vision_ai", android.content.Context.MODE_PRIVATE).edit()
            .putString("apiKeyCipher", android.util.Base64.encodeToString(ByteArray(32) { 7 }, android.util.Base64.NO_WRAP))
            .commit()
        assertTrue(settings.config().hasApiKey)
        assertTrue(settings.apiKeyBroken())
        assertNull(settings.apiKey())
        assertFalse(settings.allows("share"))
    }

    @Test
    fun automaticCaptureNeverUsesCloud() {
        settings.save(true, true, "custom", "https://example.invalid/v1", "model", 0, "key")
        assertTrue(settings.allows("share"))
        assertTrue(settings.allows("image"))
        assertTrue(settings.allows("shake:com.tencent.mm"))
        assertFalse(settings.allows("payment_auto:com.tencent.mm"))
    }

    @Test
    fun capabilitySwitchGatesCloudWithoutTouchingMasterSwitch() {
        settings.save(true, true, "custom", "https://example.invalid/v1", "model", 0, "key")
        assertTrue(settings.allows("share"))
        // 总开关不变，仅能力关闭时云端识别必须停下。
        settings.setVisionCapabilityEnabled(false)
        assertTrue(settings.config().enabled)
        assertFalse(settings.allows("share"))
        settings.setVisionCapabilityEnabled(true)
        assertTrue(settings.allows("share"))
    }

    @Test
    fun manualSharePrefersVisionOverLocalSkip() = runBlocking {
        settings.save(true, true, "custom", "https://example.invalid/v1", "model", 0, "key")
        // 本地把订单页判成非账单，手动分享仍应先问模型。
        val backend = RecognitionBackend { _, _, _, _, _, _ ->
            RecognitionResult("页面文字", null, engine = "local", skipReason = "不是支付页面")
        }
        val vision = VisionAiClient(VisionAiTransport { _, _, _ ->
            """{"choices":[{"message":{"content":"{\"is_bill\":true,\"amount\":\"16.58\",\"direction\":\"expense\",\"merchant\":\"朴大叔拌饭\",\"occurred_at\":\"13:25\"}"}}]}"""
        })
        val result = OcrClient(context, backend, vision, settings)
            .recognizePrepared(byteArrayOf(1, 2, 3), origin = "share")
        assertEquals("vision_ai", result.engine)
        assertEquals(1658L, result.bill?.amountCents)
        assertNull(result.skipReason)
    }

    @Test
    fun automaticMissStaysLocalAndManualShakeCanUseVision() = runBlocking {
        settings.save(true, true, "custom", "https://example.invalid/v1", "model", 0, "key")
        var calls = 0
        val localBill = ParsedBill(1234L, Direction.EXPENSE, "本地商户", "其他", 1_800_000_000_000L, null, true, "")
        val backend = RecognitionBackend { _, _, _, _, _, _ -> RecognitionResult("本地原文", localBill, engine = "local") }
        val vision = VisionAiClient(VisionAiTransport { _, _, _ ->
            calls++
            """{"choices":[{"message":{"content":"{\"is_bill\":true,\"amount\":\"12.34\",\"direction\":\"expense\",\"merchant\":\"本地商户\",\"category\":\"餐饮\",\"occurred_at\":\"2026-12-03 13:25:00\"}"}}]}"""
        })
        val client = OcrClient(context, backend, vision, settings)
        val local = client.recognizePrepared(byteArrayOf(1, 2, 3), origin = "payment_auto:com.tencent.mm")
        assertEquals(0, calls)
        assertEquals("local", local.engine)
        assertTrue(local.categorySource != CategoryResolver.AI)
        val result = client.recognizePrepared(byteArrayOf(1, 2, 3), origin = "shake:com.tencent.mm")
        assertEquals(1, calls)
        assertEquals("vision_ai", result.engine)
        assertEquals("餐饮", result.bill?.category)
        assertEquals(CategoryResolver.AI, result.categorySource)
    }

    @Test
    fun automaticAndAuthorizedShakeSkipVisionWhenMemoryHits() = runBlocking {
        settings.save(true, true, "custom", "https://example.invalid/v1", "model", 0, "key")
        var calls = 0
        val localBill = ParsedBill(1234L, Direction.EXPENSE, "本地商户", "其他", 1_800_000_000_000L, null, true, "")
        val backend = RecognitionBackend { _, _, _, _, _, _ -> RecognitionResult("本地原文", localBill, engine = "local") }
        val vision = VisionAiClient(VisionAiTransport { _, _, _ -> calls++; """{"choices":[]}""" })
        val memory = CategoryMemory { _, _ ->
            CategoryMemory.Suggestion("餐饮", emptyMap(), listOf("餐饮", "其他支出"),
                profiles = listOf(CategoryHint("合成提示档案", "餐饮")))
        }
        val client = OcrClient(context, backend, vision, settings, memory)
        for (origin in listOf("payment_auto:com.tencent.mm", "shake:${PaymentApps.ALIPAY}")) {
            val result = client.recognizePrepared(byteArrayOf(1, 2, 3), origin = origin)
            assertEquals(0, calls)
            assertEquals("local", result.engine)
            assertEquals("餐饮", result.bill?.category)
            assertEquals(CategoryResolver.MEMORY, result.categorySource)
        }
    }

    @Test
    fun transportFailureFallsBackToLocalBill() = runBlocking {
        settings.save(true, true, "custom", "https://example.invalid/v1", "model", 0, "key")
        val localBill = ParsedBill(1234L, Direction.EXPENSE, "本地商户", "其他", 1_800_000_000_000L, null, true, "")
        val backend = RecognitionBackend { _, _, _, _, _, _ ->
            RecognitionResult("本地原文", localBill, engine = "local")
        }
        val failing = VisionAiClient(VisionAiTransport { _, _, _ -> throw IOException("down") })
        val result = OcrClient(context, backend, failing, settings).recognizePrepared(byteArrayOf(1, 2, 3), origin = "share")
        assertEquals("vision_ai_fallback", result.engine)
        assertEquals(1234L, result.bill?.amountCents)
        assertEquals("本地商户", result.bill?.merchant)
    }

    @Test
    fun nonBillResponseFallsBackWithoutOverwritingLocal() = runBlocking {
        settings.save(true, true, "custom", "https://example.invalid/v1", "model", 0, "key")
        val backend = RecognitionBackend { _, _, _, _, _, _ -> RecognitionResult("本地原文", null, engine = "local") }
        val notBill = VisionAiClient(VisionAiTransport { _, _, _ -> """{"choices":[{"message":{"content":"{\"is_bill\":false}"}}]}""" })
        val result = OcrClient(context, backend, notBill, settings).recognizePrepared(byteArrayOf(1, 2, 3), origin = "image")
        assertEquals("vision_ai_fallback", result.engine)
    }
}
