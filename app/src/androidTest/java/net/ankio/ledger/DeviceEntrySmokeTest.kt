package net.ankio.ledger

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.webkit.JavascriptInterface
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.ankio.ledger.capture.ChannelSettings
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.PaymentApps
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.core.Source
import net.ankio.ledger.ui.MainActivity
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(AndroidJUnit4::class)
class DeviceEntrySmokeTest {
    private lateinit var app: LedgerApp

    @Before
    fun requireDeviceQa() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        requireDeviceQaTarget(target)
        app = target.applicationContext as LedgerApp
        // MainActivity 恢复时会尝试重启已开启的采集渠道。
        check(!app.channels.captureEnabled()) { "仅允许在采集关闭的 deviceqa 中启动" }
    }

    @Test
    fun amountFirstQuickChildPreservesFieldsAndReopensInDetails() {
        val token = UUID.randomUUID().toString()
        val note = "合成账单-$token"
        val name = "合成${token.take(8)}"
        val path = "餐饮/$name"
        val original = "[data-category='餐饮/奶茶咖啡']"
        val selected = "[data-category='$path'][aria-pressed=true]"
        fun matchingBills() = app.store.all().filter { it.note == note && it.capture.source == Source.MANUAL }
        fun matchingCategory() = app.store.customCategories().singleOrNull {
            it.direction == Direction.EXPENSE && it.parent == "餐饮" && it.name == name
        }
        check(matchingCategory() == null && matchingBills().isEmpty())
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.ready()
                web.click("#ledger [aria-label='添加记账']")
                web.assertManualControls(keyboardVisible = false, canSave = false)
                web.click("#manual-amount")
                web.assertManualControls(keyboardVisible = true, canSave = false)
                for (key in "23.5") web.click("#manual .entry-keyboard [aria-label='$key']")
                web.assertManualControls(keyboardVisible = true, canSave = true)
                assertEquals("true", web.value("LedgerUI.back()"))
                web.assertManualControls(keyboardVisible = false, canSave = true)
                assertEquals("23.5", web.read("#manual-amount", "value"))
                web.fill("#manual-note", note)
                val account = web.read("#manual-account")
                val date = web.read(".manual-date", "querySelector('#manual-date-label').innerText")
                val time = web.read(".manual-date", "querySelector('#manual-time').value")
                assertTrue(account.isNotBlank() && date.isNotBlank() && time.isNotBlank())

                web.click("#category-grid [data-category-parent='餐饮']")
                web.visible("#category-grid [data-category-parent='餐饮'][aria-expanded=true]")
                web.click("#category-grid $original")
                web.assertManualControls(keyboardVisible = true, canSave = true)
                web.visible("#category-grid $original[aria-pressed=true]")
                web.click("#manual [data-category-create=child]")
                assertEquals("餐饮", web.read("#new-category-parent", "value"))
                web.fill("#new-category-name", name)
                web.click("#save-category")
                web.await("!document.querySelector('#sheet').open")
                web.visible("#category-grid $selected")
                web.visible("#manual-type [data-type=expense][aria-pressed=true]")
                assertEquals("23.5", web.read("#manual-amount", "value"))
                assertEquals(note, web.read("#manual-note", "value"))
                assertEquals(account, web.read("#manual-account"))
                assertEquals(date, web.read(".manual-date", "querySelector('#manual-date-label').innerText"))
                assertEquals(time, web.read(".manual-date", "querySelector('#manual-time').value"))
                assertTrue(matchingCategory() != null && matchingBills().isEmpty())

                web.assertManualControls(keyboardVisible = false, canSave = true)
                web.click("#manual-form .manual-actions .entry-save")
                web.await("document.querySelector('#manual-panel').hidden")
                val record = matchingBills().single()
                assertEquals(RecordState.POSTED, record.state)
                assertEquals(Direction.EXPENSE, record.bill.direction)
                assertEquals(2350L, record.bill.amountCents)
                assertEquals(path, record.bill.category)
                web.click("#entries [data-record='${record.id}']")
                assertEquals("23.5", web.read(".record-amount-value", "querySelector('.record-value').innerText"))
                assertEquals(note, web.read("#note", "value"))
                assertEquals(time.replace('T', ' ').replace('-', '/'), web.read("#time-label"))
                assertEquals(path, web.read("#category", "querySelector('.record-select-value').innerText"))
                web.click("#category")
                web.visible("#record-category-grid [data-category-parent='餐饮'][aria-expanded=true]")
                web.visible("#record-category-grid $selected")
                web.click("#record-category-grid $original")
                web.await("!document.querySelector('#sheet').open")
                assertEquals("餐饮/奶茶咖啡", web.read("#category", "querySelector('.record-select-value').innerText"))
                assertEquals(path, app.store.get(record.id)?.bill?.category)
            }
        } finally {
            // 仅回收本次合成账单及其专用子分类，账单先冲回账户变动。
            matchingBills().forEach { app.store.delete(it.id) }
            matchingCategory()?.let { app.store.deleteCategory(it) }
            app.changed()
        }
    }

    @Test
    fun normalShakeSwitchPausesOnlyShakeAndKeepsPaymentEnabled() {
        val prefs = app.getSharedPreferences("device_entry_smoke_channels", Context.MODE_PRIVATE)
        val isolated = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
        }
        check(prefs.edit().clear().commit())
        try {
            val settings = ChannelSettings(isolated)
            settings.set(ChannelSettings.Channel.OCR, true)
            settings.enablePaymentApplication(PaymentApps.WECHAT)
            val generation = settings.automaticGeneration(PaymentApps.WECHAT)
            val bridge = ShakeBridge(settings)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.ready()
                // app.js 在加载时缓存桥引用，必须等新文档确认假桥后才能操作开关。
                scenario.onActivity { activity ->
                    activity.webView.removeJavascriptInterface("LedgerNative")
                    activity.webView.addJavascriptInterface(bridge, "LedgerNative")
                    activity.webView.reload()
                }
                web.await("typeof window.LedgerNative?.smokeMarker === 'function' && window.LedgerNative.smokeMarker()")
                web.ready()
                web.click("#ledger [aria-label='我的']")
                val payment = "#settings [data-payment-app='${PaymentApps.WECHAT}'][aria-checked=true]"
                val shake = "#settings [data-channel=ocr][role=switch]"
                web.visible(payment)
                web.act("$shake[aria-checked=true]", "if (!window.LedgerNative.smokeMarker()) return false; el.click()")
                web.visible("$shake[aria-checked=false]:not([aria-busy])")
                web.visible(payment)
                assertEquals(listOf("ocr:false"), bridge.calls.toList())
                assertFalse(settings.enabled(ChannelSettings.Channel.OCR))
                assertTrue(settings.automaticEnabled() && settings.autoAllowed(PaymentApps.WECHAT))
                assertEquals(generation, settings.automaticGeneration(PaymentApps.WECHAT))
                assertFalse(app.channels.captureEnabled())
            }
        } finally {
            check(prefs.edit().clear().commit())
        }
    }

    class ShakeBridge(private val settings: ChannelSettings) {
        val calls = CopyOnWriteArrayList<String>()

        @JavascriptInterface fun smokeMarker() = true
        @JavascriptInterface fun snapshot() = settingsSnapshot()

        @JavascriptInterface
        fun settingsSnapshot() = """
            {"ok":true,"records":[],"channels":{"ocr":{
              "enabled":${settings.enabled(ChannelSettings.Channel.OCR)},"permitted":true}},
             "automatic":{"enabled":${settings.automaticEnabled()},"applications":[{
              "packageName":"${PaymentApps.WECHAT}","label":"微信","installed":true,
              "selected":${settings.autoAllowed(PaymentApps.WECHAT)}}]},
             "automationRunning":true,"captureHealth":{"ready":true}}
        """.trimIndent()

        @JavascriptInterface
        fun setChannel(key: String, enabled: Boolean) {
            calls.add("$key:$enabled")
            if (key == "ocr") settings.set(ChannelSettings.Channel.OCR, enabled)
        }

        @JavascriptInterface
        fun revokeChannel(key: String) {
            calls.add("revoke:$key")
        }

        @JavascriptInterface
        fun setPaymentApplication(packageName: String, enabled: Boolean) {
            calls.add("payment:$packageName:$enabled")
        }
    }

    private fun WebUiProbe.visible(selector: String) {
        val element = "document.querySelector(${JSONObject.quote(selector)})"
        await("$element && !document.querySelector('.fluid-active,.fluid-pending')")
        run("$element.scrollIntoView({block:'nearest',inline:'nearest',behavior:'instant'})")
        await("""(() => {
            const el = $element;
            if (!el || el.disabled || el.closest('[inert]')) return false;
            const box = el.getBoundingClientRect();
            const hit = document.elementFromPoint(box.left + box.width / 2, box.top + box.height / 2);
            return box.width > 0 && box.height > 0 && el.contains(hit) &&
                getComputedStyle(el).visibility === 'visible' && Number(getComputedStyle(el).opacity) > 0;
        })()""".trimIndent())
    }

    private fun WebUiProbe.read(selector: String, property: String = "innerText"): String {
        visible(selector)
        return text("document.querySelector(${JSONObject.quote(selector)}).$property.trim()")
    }

    private fun WebUiProbe.act(selector: String, action: String) {
        visible(selector)
        assertEquals("true", value("(() => { const el = document.querySelector(${JSONObject.quote(selector)}); $action; return true })()"))
    }

    private fun WebUiProbe.click(selector: String) = act(selector, "el.click()")

    private fun WebUiProbe.fill(selector: String, input: String) = act(
        selector,
        "el.value = ${JSONObject.quote(input)}; el.dispatchEvent(new Event('input', {bubbles:true}))"
    )
}
