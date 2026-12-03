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
            // 先截设置页入口，确认状态文字与箭头对齐。
            web.run("go('settings')")
            web.await("document.querySelector('#settings').classList.contains('mobile-active')")
            web.await("visionAi && visionAi.enabled===true")
            // 发版约束：设置页文本不应出现已迁走的识别配置字段。
            org.junit.Assert.assertEquals("true", web.value(
                "!/(OCR|识别模型|API Key|远端|云端)/i.test(document.querySelector('#settings').textContent)"
            ))
            web.run("document.querySelector('#settings').scrollTop=1e5")
            // 等首轮状态恢复结束后再确认页面，避免恢复逻辑把页面切回首页。
            web.await("visionAi && visionAi.enabled===true")
            SystemClock.sleep(800)
            // 留出窗口给主机端 adb exec-out 截图；测试内 screencap 在部分设备上会先于写入完成返回。
            SystemClock.sleep(10_000)
            web.run("go('settings')")
            SystemClock.sleep(600)
            instrumentation.uiAutomation.executeShellCommand(
                "screencap -p /sdcard/Download/vision-ai-entry.png"
            ).close()
            // AI 视觉识别已拆为独立页面，直接进入该页面截图。
            println("GO=" + web.text("(()=>{try{go('vision-ai');return 'ok:'+page}catch(e){return 'ERR:'+e.message}})()"))
            web.await("document.querySelector('#vision-ai').classList.contains('mobile-active')", 10_000)
            SystemClock.sleep(800)
            // 同样留出窗口，确保页面渲染完成后再截。
            SystemClock.sleep(15_000)
            // 用 shell 权限直接截图到公共目录，避免测试结束卸载 APK 后取不到。
            instrumentation.uiAutomation.executeShellCommand(
                "screencap -p /sdcard/Download/vision-ai-settings.png"
            ).close()
            SystemClock.sleep(500)
            println("SHOT=/sdcard/Download/vision-ai-settings.png")
        }
    }
}
