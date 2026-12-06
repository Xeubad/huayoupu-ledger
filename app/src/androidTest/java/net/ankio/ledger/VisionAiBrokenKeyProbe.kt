package net.ankio.ledger

import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.ankio.ledger.ocr.VisionAiSettings
import net.ankio.ledger.ui.MainActivity
import org.junit.Test
import org.junit.runner.RunWith

/** 临时截图探针：模拟更新/重装后 KeyStore 失效，确认设置页给出重填提示。 */
@RunWith(AndroidJUnit4::class)
class VisionAiBrokenKeyProbe {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun captureBrokenKeySettings() {
        VisionAiSettings(context).save(
            true, true, "custom", "http://10.0.2.2:3425/v1", "auto/deepseek-v4.1-flash", 1, "magpie"
        )
        // 密文还在但解不开，正是用户更新后「配置看起来还在、AI 却不生效」的状态。
        context.getSharedPreferences("vision_ai", android.content.Context.MODE_PRIVATE).edit()
            .putString("apiKeyCipher", android.util.Base64.encodeToString(ByteArray(32) { 7 }, android.util.Base64.NO_WRAP))
            .commit()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val web = WebUiProbe(scenario)
            web.ready()
            web.run("go('vision-ai')")
            web.await("document.querySelector('#vision-ai').classList.contains('mobile-active')")
            web.await("visionAi && visionAi.keyBroken===true")
            // 断言而不是只打印：页面必须明确指出需要重填 Key。
            org.junit.Assert.assertEquals(
                "\"Key 已失效，请重新填写\"",
                web.value("document.querySelector('#vision-ai-api-key').placeholder"),
            )
            org.junit.Assert.assertEquals(
                "\"保存的 Key 已无法读取，请重新填写并保存\"",
                web.value("document.querySelector('#vision-ai-note').textContent"),
            )
            // 等启动时的分类升级 toast 消失，避免遮住 Key 输入框。
            SystemClock.sleep(4_000)
            instrumentation.uiAutomation.executeShellCommand(
                "screencap -p /sdcard/Download/vision-ai-broken-key.png"
            ).close()
            // 说明文字在页面底部，滚动后再截一张。
            web.run("document.querySelector('#vision-ai').scrollTop=1e5")
            SystemClock.sleep(600)
            instrumentation.uiAutomation.executeShellCommand(
                "screencap -p /sdcard/Download/vision-ai-broken-key-note.png"
            ).close()
            SystemClock.sleep(500)
            println("SHOT=/sdcard/Download/vision-ai-broken-key.png")
        }
        // 探针改过密文，清掉避免影响同机后续用例。
        VisionAiSettings(context).clearApiKey()
    }
}
