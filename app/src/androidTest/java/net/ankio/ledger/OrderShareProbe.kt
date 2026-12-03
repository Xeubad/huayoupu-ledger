package net.ankio.ledger

import android.graphics.BitmapFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import net.ankio.ledger.core.Direction
import net.ankio.ledger.ocr.VisionAiClient
import net.ankio.ledger.ocr.VisionAiSettings
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * 复现分享外卖订单页识别：先看模型原样输出，再走完整分享链路。
 * 需先把截图推到 files/share-input.jpg。
 */
@RunWith(AndroidJUnit4::class)
class OrderShareProbe {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val app get() = ApplicationProvider.getApplicationContext<LedgerApp>()

    @Test
    fun run() = runBlocking {
        val dir = context.getExternalFilesDir(null)!!
        val out = StringBuilder()
        fun log(line: String) { out.appendLine(line) }
        val settings = VisionAiSettings(context)
        // 回归测试可能把开关关掉，这里显式配置本机代理再复现。
        settings.save(true, true, "custom", "http://10.0.2.2:3425/v1", "auto/deepseek-v4.1-flash", 1, "magpie")
        val key = settings.apiKey()
        log("CONFIG enabled=${settings.config().enabled} consent=${settings.config().consent} " +
            "baseUrl=${settings.config().baseUrl} model=${settings.config().model} key=${key != null} " +
            "vision=${settings.visionCapabilityEnabled()}")
        val file = File(dir, "share-input.jpg")
        require(file.isFile) { "缺少 share-input.jpg" }
        val raw = file.readBytes()
        try {
            val bill = VisionAiClient().recognize(
                raw, settings.config(), key!!, System.currentTimeMillis(),
                app.store.categoryNames(Direction.EXPENSE) + app.store.categoryNames(Direction.INCOME),
            )
            log("RAW=$bill")
        } catch (error: Exception) {
            log("RAW_ERR=${error.javaClass.name}: ${error.message}")
        }
        val prepared = app.recognizer.prepareScreenshot(BitmapFactory.decodeFile(file.absolutePath))
        for (origin in listOf("share", "image")) {
            try {
                val result = app.recognizer.recognizePrepared(prepared, origin = origin)
                log("$origin engine=${result.engine} skip=${result.skipReason} source=${result.categorySource}")
                log("$origin bill=${result.bill}")
                log("$origin icon=${result.iconDetails}")
            } catch (error: Exception) {
                log("$origin ERR=${error.javaClass.name}: ${error.message}")
            }
        }
        File(dir, "probe-output.txt").writeText(out.toString())
    }
}
