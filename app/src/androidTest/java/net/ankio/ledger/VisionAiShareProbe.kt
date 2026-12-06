package net.ankio.ledger

import android.content.ContentValues
import android.provider.MediaStore
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.ankio.ledger.ocr.VisionAiSettings
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** 临时探针：走系统分享路径识别真实截图，确认视觉 AI 是否参与。 */
@RunWith(AndroidJUnit4::class)
class VisionAiShareProbe {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val app get() = ApplicationProvider.getApplicationContext<LedgerApp>()

    @Test
    fun sharePathUsesVisionAi() {
        VisionAiSettings(context).save(
            true, true, "custom", "http://10.0.2.2:3425/v1", "auto/deepseek-v4.1-flash", 1, "magpie"
        )
        val input = File(context.getExternalFilesDir(null), "vision-ai-input.jpg")
        require(input.isFile) { "缺少输入图片" }
        // 用 MediaStore 生成 content:// URI，模拟系统分享。
        val uri = app.contentResolver.insert(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "share-probe.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            },
        )!!
        app.contentResolver.openOutputStream(uri)!!.use { it.write(input.readBytes()) }

        val taskId = app.importer.start(uri, requireReview = true)
        println("PROBE TASK=$taskId")
        val deadline = SystemClock.uptimeMillis() + 90_000
        while (SystemClock.uptimeMillis() < deadline) {
            val status = taskId?.let { app.tasks.status(it) }
            if (status != null && status !in setOf("CAPTURING", "QUEUED", "RECOGNIZING")) break
            SystemClock.sleep(400)
        }
        SystemClock.sleep(500)
        val id = taskId
        println("PROBE STATUS=${id?.let { app.tasks.status(it) }}")
        println("PROBE MESSAGE=${id?.let { app.tasks.message(it) }}")
        println("PROBE DIAG=${id?.let { app.tasks.diagnosticExport().toString() }}")
    }
}