package net.ankio.ledger

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.ankio.ledger.capture.ImageImportState
import net.ankio.ledger.ui.MainActivity
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/** 临时截图探针：合成一张支付成功截图，走视觉 AI 识别并截取结果详情。 */
@RunWith(AndroidJUnit4::class)
class VisionAiResultShotProbe {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val app get() = ApplicationProvider.getApplicationContext<LedgerApp>()

    @Test
    fun captureRecognitionResult() {
        val file = File(context.filesDir, "payment.jpg")
        if (!file.isFile) drawSyntheticPayment(file)

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val web = WebUiProbe(scenario)
            web.ready()
            app.importer.start(Uri.fromFile(file), requireReview = true)

            val deadline = SystemClock.uptimeMillis() + 90_000
            while (SystemClock.uptimeMillis() < deadline && app.importer.state.value !is ImageImportState.Finished) {
                SystemClock.sleep(500)
            }
            // 详情页由 openRecord 打开，给 WebView 留出渲染时间。
            SystemClock.sleep(2_500)

            val instrumentation = InstrumentationRegistry.getInstrumentation()
            // 用 shell 权限直接截图到公共目录，避免测试结束卸载 APK 后取不到。
            instrumentation.uiAutomation.executeShellCommand(
                "screencap -p /sdcard/Download/vision-ai-result.png"
            ).close()
            SystemClock.sleep(500)
            println("RESULT_SHOT=/sdcard/Download/vision-ai-result.png")
        }
    }

    /** 画一张微信支付成功页样式的合成图，避免依赖任何真实账单。 */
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
        text("支付方式  零钱", 200f, 1400f, 48f)
        FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it) }
    }
}
