package net.ankio.ledger

import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.ankio.ledger.ocr.VisionAiConfig
import net.ankio.ledger.ocr.VisionAiSettings
import net.ankio.ledger.ui.MainActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** 设置页的 AI 视觉识别表单：同意校验、字段渲染和保存回读。 */
@RunWith(AndroidJUnit4::class)
class VisionAiSettingsUiTest {
    private val app get() = ApplicationProvider.getApplicationContext<LedgerApp>()
    private var original: VisionAiConfig? = null

    @Before
    fun rememberAndReset() {
        val settings = VisionAiSettings(app)
        original = settings.config()
        settings.save(false, false, "custom", "", "", 1, null)
        settings.clearApiKey()
        // 能力开关默认开启，测试之间互不影响。
        settings.setVisionCapabilityEnabled(true)
    }

    @After
    fun restore() {
        val config = original ?: return
        val settings = VisionAiSettings(app)
        settings.save(config.enabled, config.consent, config.provider, config.baseUrl, config.model, config.retries, null)
        settings.clearApiKey()
        settings.setVisionCapabilityEnabled(true)
        app.changed()
    }

    @Test
    fun formValidatesConsentAndPersistsConfiguration() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val web = WebUiProbe(scenario)
            web.ready()
            // AI 视觉识别已拆为独立页面，直接进入该页面操作表单。
            web.run("go('vision-ai')")
            web.await("document.querySelector('#vision-ai').classList.contains('mobile-active')")

            // 区块和字段齐全，服务商预设已下发。
            assertEquals("true", web.value(
                "!!document.querySelector('.vision-ai-settings') && " +
                    "!!document.getElementById('vision-ai-toggle') && " +
                    "!!document.getElementById('vision-ai-provider') && " +
                    "!!document.getElementById('vision-ai-base-url') && " +
                    "!!document.getElementById('vision-ai-model') && " +
                    "!!document.getElementById('vision-ai-api-key') && " +
                    "!!document.getElementById('vision-ai-consent') && " +
                    "!!document.getElementById('vision-ai-retries') && " +
                    "!!document.getElementById('vision-ai-capability')"
            ))
            assertEquals("true", web.value("document.getElementById('vision-ai-provider').options.length >= 7"))
            // 能力开关独立于总开关，旧数据默认开启。
            assertEquals("true", web.text("document.getElementById('vision-ai-capability').getAttribute('aria-checked')"))

            // 未勾选同意时开关保持关闭。
            web.run("document.getElementById('vision-ai-toggle').click()")
            assertEquals("false", web.text("document.getElementById('vision-ai-toggle').getAttribute('aria-checked')"))

            // 勾选同意、填写并保存。
            web.run(
                "document.getElementById('vision-ai-consent').checked=true;" +
                    "document.getElementById('vision-ai-toggle').click();" +
                    "document.getElementById('vision-ai-provider').value='custom';" +
                    "document.getElementById('vision-ai-base-url').value='https://example.invalid/v1';" +
                    "document.getElementById('vision-ai-model').value='test-model';" +
                    "document.getElementById('vision-ai-api-key').value='ui-test-key';" +
                    "document.getElementById('vision-ai-retries').value='2';" +
                    "document.getElementById('vision-ai-save').click()"
            )
            web.await("visionAi && visionAi.enabled===true && visionAi.model==='test-model' && visionAi.hasApiKey===true")

            val settings = VisionAiSettings(app)
            val config = settings.config()
            assertTrue(config.enabled)
            assertTrue(config.consent)
            assertEquals("https://example.invalid/v1", config.baseUrl)
            assertEquals("test-model", config.model)
            assertEquals(2, config.retries)
            assertEquals("ui-test-key", settings.apiKey())
            // 保存后 Key 输入框清空，占位符提示已保存。
            assertEquals("", web.text("document.getElementById('vision-ai-api-key').value"))
            assertTrue(web.text("document.getElementById('vision-ai-api-key').placeholder").contains("已保存"))
        }
    }

    @Test
    fun entryOpensDedicatedPageAndBackReturnsToSettings() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val web = WebUiProbe(scenario)
            web.ready()
            web.run("go('settings')")
            web.await("document.querySelector('#settings').classList.contains('mobile-active')")

            // 设置页只保留入口，点击后进入独立页面，返回键回到设置页。
            assertEquals("true", web.value("!!document.getElementById('vision-ai-entry')"))
            web.run("document.getElementById('vision-ai-entry').click()")
            web.await("document.querySelector('#vision-ai').classList.contains('mobile-active')")
            web.run("document.getElementById('vision-ai-back').click()")
            web.await("document.querySelector('#settings').classList.contains('mobile-active')")
        }
    }

    @Test
    fun capabilitySwitchPersistsIndependentlyOfMasterSwitch() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val web = WebUiProbe(scenario)
            web.ready()
            web.run("go('vision-ai')")
            web.await("document.querySelector('#vision-ai').classList.contains('mobile-active')")

            // 只关能力、不动总开关，保存后仅视觉识别被禁用。
            web.run("document.getElementById('vision-ai-capability').click()")
            assertEquals("false", web.text("document.getElementById('vision-ai-capability').getAttribute('aria-checked')"))
            web.run(
                "document.getElementById('vision-ai-base-url').value='https://example.invalid/v1';" +
                    "document.getElementById('vision-ai-model').value='test-model';" +
                    "document.getElementById('vision-ai-api-key').value='ui-test-key';" +
                    "document.getElementById('vision-ai-save').click()"
            )
            web.await("visionAi && visionAi.visionEnabled===false")
            val settings = VisionAiSettings(app)
            assertFalse(settings.visionCapabilityEnabled())
            assertFalse(settings.allows("share"))
        }
    }

    @Test
    fun enablingWithoutConsentIsRejectedBeforeSave() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val web = WebUiProbe(scenario)
            web.ready()
            // AI 视觉识别已拆为独立页面，直接进入该页面操作表单。
            web.run("go('vision-ai')")
            web.await("document.querySelector('#vision-ai').classList.contains('mobile-active')")

            // 即使先填完字段，没有同意也不能开启。
            web.run(
                "document.getElementById('vision-ai-base-url').value='https://example.invalid/v1';" +
                    "document.getElementById('vision-ai-model').value='test-model';" +
                    "document.getElementById('vision-ai-api-key').value='ui-test-key';" +
                    "document.getElementById('vision-ai-toggle').click()"
            )
            assertEquals("false", web.text("document.getElementById('vision-ai-toggle').getAttribute('aria-checked')"))
            assertFalse(VisionAiSettings(app).config().enabled)
        }
    }
}
