package net.ankio.ledger

import android.graphics.BitmapFactory
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import net.ankio.ledger.ocr.VisionAiClient
import net.ankio.ledger.ocr.VisionAiSettings
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** 临时探针：识别一张真实订单截图，打印视觉 AI 与完整链路的输出。 */
@RunWith(AndroidJUnit4::class)
class VisionAiUserImageProbe {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val app get() = ApplicationProvider.getApplicationContext<LedgerApp>()

    @Test
    fun recognizeUserImage() = runBlocking {
        val settings = VisionAiSettings(context)
        settings.save(true, true, "custom", "http://10.0.2.2:3425/v1", "auto/deepseek-v4.1-flash", 1, "magpie")
        val config = settings.config()
        val key = settings.apiKey()
        val file = File(context.getExternalFilesDir(null), "vision-ai-input.jpg")
        println("PROBE INPUT=${file.absolutePath} exists=${file.isFile} bytes=${file.length()}")
        require(file.isFile) { "缺少输入图片 vision-ai-input.jpg" }

        // 单独调用视觉 AI，排除本地 OCR 干扰，直接看模型对订单截图的理解。
        val t0 = SystemClock.elapsedRealtime()
        try {
            val bill = VisionAiClient().recognize(file.readBytes(), config, key!!, System.currentTimeMillis())
            println("PROBE VISION_BILL=$bill")
        } catch (e: Exception) {
            println("PROBE VISION_ERR=${e.javaClass.name}: ${e.message}")
        } finally {
            println("PROBE VISION_ELAPSED=${SystemClock.elapsedRealtime() - t0}ms")
        }

        // 完整链路：与用户实际导入截图走同一入口。
        val t1 = SystemClock.elapsedRealtime()
        try {
            val bitmap = BitmapFactory.decodeFile(file.absolutePath)
            val prepared = app.recognizer.prepareScreenshot(bitmap)
            val result = app.recognizer.recognizePrepared(prepared, origin = "image")
            println("PROBE FULL_ENGINE=${result.engine}")
            println("PROBE FULL_BILL=${result.bill}")
            println("PROBE FULL_AMOUNT=${result.bill?.amountCents} MERCHANT=${result.bill?.merchant}")
        } catch (e: Exception) {
            println("PROBE FULL_ERR=${e.javaClass.name}: ${e.message}")
        } finally {
            println("PROBE FULL_ELAPSED=${SystemClock.elapsedRealtime() - t1}ms")
        }
    }
}
