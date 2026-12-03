package net.ankio.ledger

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.ankio.ledger.ocr.VisionAiSettings
import net.ankio.ledger.ui.MainActivity
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/** 临时截图探针：写入 Magpie 配置并截取设置页。 */
@RunWith(AndroidJUnit4::class)
class VisionAiShotProbe {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun captureSettingsPage() {
        VisionAiSettings(context).save(
            true, true, "custom", "http://10.0.2.2:3425/v1", "auto/deepseek-v4.1-flash", 1, "magpie"
        )
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val web = WebUiProbe(scenario)
            web.ready()
            // 打印 go 的真实结果，定位为什么页面没切过去。
            println("GO=" + web.text("(()=>{try{go('settings');return 'ok:'+page}catch(e){return 'ERR:'+e.message}})()"))
            web.await("document.querySelector('#settings').classList.contains('mobile-active')", 10_000)
            web.await("visionAi && visionAi.enabled===true")
            web.run("document.querySelector('.vision-ai-settings').scrollIntoView({block:'center'})")
            SystemClock.sleep(800)
            // 用 shell 权限直接截图到公共目录，避免测试结束卸载 APK 后取不到。
            instrumentation.uiAutomation.executeShellCommand(
                "screencap -p /sdcard/Download/vision-ai-settings.png"
            ).close()
            SystemClock.sleep(500)
            println("SHOT=/sdcard/Download/vision-ai-settings.png")
        }
    }
}
