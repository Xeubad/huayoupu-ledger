package net.ankio.ledger

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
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
import java.io.FileOutputStream

/** 临时诊断：直接调用 VisionAiClient，定位 90 秒超时发生在哪一层。 */
@RunWith(AndroidJUnit4::class)
class VisionAiDiagnoseProbe {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val app get() = ApplicationProvider.getApplicationContext<LedgerApp>()

    @Test
    fun diagnose() = runBlocking {
        val settings = VisionAiSettings(context)
        settings.save(true, true, "custom", "http://10.0.2.2:3425/v1", "auto/deepseek-v4.1-flash", 1, "magpie")
        val config = settings.config()
        val key = settings.apiKey()
        println("CONFIG=$config")
        println("KEY=${key?.let { "len=${it.length}" }}")
        println("ALLOWS_IMAGE=${settings.allows("image")}")

        val file = File(context.filesDir, "payment.jpg")
        if (!file.isFile) drawSyntheticPayment(file)
        println("IMAGE=${file.length()} bytes")

        val client = VisionAiClient()
        val start = SystemClock.elapsedRealtime()
        try {
            val bill = client.recognize(file.readBytes(), config, key!!, System.currentTimeMillis())
            println("BILL=$bill")
        } catch (e: Exception) {
            println("ERR=${e.javaClass.name}: ${e.message}")
        } finally {
            println("VISION_ELAPSED=${SystemClock.elapsedRealtime() - start}ms")
        }

        // 完整链路：准备截图 → 本地 OCR + 视觉 AI，复现 ImageImporter 的路径。
        val fullStart = SystemClock.elapsedRealtime()
        try {
            val bitmap = android.graphics.BitmapFactory.decodeFile(file.absolutePath)
            println("DECODED=${bitmap.width}x${bitmap.height}")
            val prepared = app.recognizer.prepareScreenshot(bitmap)
            println("PREPARED=${prepared.size} bytes")
            val result = app.recognizer.recognizePrepared(prepared, origin = "image")
            println("FULL_ENGINE=${result.engine} AMOUNT=${result.bill?.amountCents} MERCHANT=${result.bill?.merchant}")
        } catch (e: Exception) {
            println("FULL_ERR=${e.javaClass.name}: ${e.message}")
        } finally {
            println("FULL_ELAPSED=${SystemClock.elapsedRealtime() - fullStart}ms")
        }
    }

    private fun drawSyntheticPayment(file: File) {
        val bitmap = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
        fun text(value: String, x: Float, y: Float, size: Float, bold: Boolean = false) {
            paint.textSize = size
            paint.isFakeBoldText = bold
            canvas.drawText(value, x, y, paint)
        }
        text("支付成功", 360f, 520f, 96f, true)
        text("¥128.50", 390f, 800f, 110f, true)
        text("合成咖啡店", 390f, 1000f, 60f)
        text("支付时间  2026-12-03 14:30:00", 200f, 1200f, 48f)
        text("交易单号  4200001234202612031234567890", 200f, 1300f, 48f)
        FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it) }
    }
}
