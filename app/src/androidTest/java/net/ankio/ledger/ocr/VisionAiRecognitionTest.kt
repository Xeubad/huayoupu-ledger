package net.ankio.ledger.ocr

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.ParsedBill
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
    fun automaticPathNeverCallsVision() = runBlocking {
        settings.save(true, true, "custom", "https://example.invalid/v1", "model", 0, "key")
        var calls = 0
        val localBill = ParsedBill(1234L, Direction.EXPENSE, "本地商户", "其他", 1_800_000_000_000L, null, true, "")
        val backend = RecognitionBackend { _, _, _, _, _, _ -> RecognitionResult("本地原文", localBill, engine = "local") }
        val vision = VisionAiClient(VisionAiTransport { _, _, _ ->
            calls++
            """{"choices":[]}"""
        })
        val result = OcrClient(context, backend, vision, settings)
            .recognizePrepared(byteArrayOf(1, 2, 3), origin = "payment_auto:com.tencent.mm")
        assertEquals(0, calls)
        assertEquals("local", result.engine)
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
