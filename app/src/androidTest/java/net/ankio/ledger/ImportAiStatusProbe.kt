package net.ankio.ledger

import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.ankio.ledger.ocr.VisionAiSettings
import net.ankio.ledger.ui.MainActivity
import org.junit.Test
import org.junit.runner.RunWith

/** 临时截图探针：停在「AI 识别中」的导入页，供主机截屏核对状态文案。 */
@RunWith(AndroidJUnit4::class)
class ImportAiStatusProbe {
    private val app get() = androidx.test.core.app.ApplicationProvider.getApplicationContext<LedgerApp>()

    @Test
    fun capture() {
        VisionAiSettings(app).save(true, true, "custom", "http://10.0.2.2:3425/v1", "auto/deepseek-v4.1-flash", 1, "magpie")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val web = WebUiProbe(scenario)
            web.ready()
            web.run("window.LedgerUI.event('importStatus',{working:true,ai:true,taskId:0})")
            web.await("document.querySelector('.scanning').textContent.includes('AI 识别中')")
            Thread.sleep(10_000)
        }
    }
}
