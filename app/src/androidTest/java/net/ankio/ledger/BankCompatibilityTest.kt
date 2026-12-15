package net.ankio.ledger

import android.app.UiAutomation
import android.provider.Settings
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.ankio.ledger.capture.ChannelSettings
import net.ankio.ledger.capture.CaptureRuntime
import net.ankio.ledger.capture.ScreenCaptureService
import net.ankio.ledger.core.PaymentApps
import net.ankio.ledger.core.Source
import net.ankio.ledger.ui.LedgerWebBridge
import net.ankio.ledger.ui.MainActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BankCompatibilityTest {
    @Test fun compatibilityActionRevokesTheActualScreenshotServiceAndKeepsRetiredChannelsDisabled() {
        val app=ApplicationProvider.getApplicationContext<LedgerApp>()
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val automation=instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val resolver=app.contentResolver
        val previousServices=Settings.Secure.getString(resolver,"enabled_accessibility_services")
        val previousEnabled=Settings.Secure.getInt(resolver,"accessibility_enabled",0)
        val switches=ChannelSettings.Channel.entries.associateWith(app.channels::enabled)
        val automatic = app.channels.automaticEnabled()
        val wechatSelected = PaymentApps.WECHAT in app.channels.selectedAutoPackages()
        automation.adoptShellPermissionIdentity("android.permission.WRITE_SECURE_SETTINGS")
        fun waitFor(check:()->Boolean) {
            val deadline=SystemClock.elapsedRealtime()+8000
            while(!check() && SystemClock.elapsedRealtime()<deadline)SystemClock.sleep(50)
            assertTrue(check())
        }
        fun find(node:AccessibilityNodeInfo?,text:String):AccessibilityNodeInfo? {
            node?:return null
            if(node.text?.toString()==text)return node
            for(i in 0 until node.childCount)find(node.getChild(i),text)?.let { return it }
            return null
        }
        fun click(text: String) {
            waitFor { find(automation.rootInActiveWindow, text) != null }
            assertTrue(find(automation.rootInActiveWindow, text)!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
        fun cancelRevocation() {
            waitFor { find(automation.rootInActiveWindow, "关闭并撤销授权") != null }
            click("取消")
            waitFor { find(automation.rootInActiveWindow, "关闭并撤销授权") == null }
            assertTrue(app.channels.permitted(ChannelSettings.Channel.OCR))
            assertTrue(app.channels.autoAllowed(PaymentApps.WECHAT))
            assertFalse(app.channels.enabled(ChannelSettings.Channel.OCR))
        }
        try {
            val component=net.ankio.ledger.capture.captureServiceComponent(app).flattenToString()
            Settings.Secure.putString(resolver,"enabled_accessibility_services",listOfNotNull(previousServices?.takeIf(String::isNotBlank),component).joinToString(":"))
            Settings.Secure.putInt(resolver,"accessibility_enabled",1)
            waitFor { ScreenCaptureService.current!=null && app.channels.permitted(ChannelSettings.Channel.OCR) }
            for(channel in listOf(ChannelSettings.Channel.OCR,ChannelSettings.Channel.SMS,ChannelSettings.Channel.NOTIFICATION))app.channels.set(channel,true)
            app.channels.setAutoPackage(PaymentApps.WECHAT, true)
            app.channels.setAutomaticEnabled(true)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web=WebUiProbe(scenario);web.ready();web.run("go('settings')")
                web.await("document.querySelector('.privacy-banner')")
                waitFor { CaptureRuntime.running && app.channels.enabled(ChannelSettings.Channel.OCR) }
                scenario.onActivity { activity ->
                    val shake = app.tasks.create(Source.OCR, "shake:${PaymentApps.WECHAT}")
                    val payment = app.tasks.create(Source.OCR, "payment_auto:${PaymentApps.WECHAT}")
                    try {
                        // 在主线程刷新运行态、恢复队列前检查本次开关的同步影响。
                        assertTrue(app.tasks.update(shake, "QUEUED", "测试"))
                        assertTrue(app.tasks.update(payment, "QUEUED", "测试"))
                        val generation = app.channels.automaticGeneration(PaymentApps.WECHAT)
                        LedgerWebBridge(activity).setChannel("ocr", false)
                        assertFalse(app.channels.enabled(ChannelSettings.Channel.OCR))
                        assertTrue(app.channels.autoAllowed(PaymentApps.WECHAT))
                        assertEquals(generation, app.channels.automaticGeneration(PaymentApps.WECHAT))
                        assertEquals("CANCELLED", app.tasks.status(shake))
                        assertEquals("QUEUED", app.tasks.status(payment))
                    } finally {
                        app.tasks.delete(shake)
                        app.tasks.delete(payment)
                    }
                }
                waitFor { CaptureRuntime.running && !app.shakeRuntime.snapshot().getBoolean("sensorRegistered") }
                assertTrue(app.channels.permitted(ChannelSettings.Channel.OCR))
                web.run("revokeChannel('ocr')")
                cancelRevocation()
                scenario.onActivity { it.showShakeStatus() }
                click("关闭并撤销识别授权")
                cancelRevocation()
                scenario.onActivity { LedgerWebBridge(it).setAutomaticEnabled(false) }
                click("暂停自动识别")
                waitFor { !app.channels.captureEnabled() && !CaptureRuntime.running }
                assertTrue(app.channels.permitted(ChannelSettings.Channel.OCR))
                assertNotNull(ScreenCaptureService.current)
                app.channels.set(ChannelSettings.Channel.OCR, true)
                CaptureRuntime.refreshHealth()
                waitFor { CaptureRuntime.running }
                scenario.onActivity { LedgerWebBridge(it).setChannel("ocr", false) }
                waitFor { !app.channels.captureEnabled() && !CaptureRuntime.running }
                assertTrue(app.channels.permitted(ChannelSettings.Channel.OCR))
                assertNotNull(ScreenCaptureService.current)
                app.channels.set(ChannelSettings.Channel.OCR, true)
                app.channels.setAutomaticEnabled(true)
                CaptureRuntime.refreshHealth()
                waitFor { CaptureRuntime.running }
                web.run("privacy()")
                click("管理截图授权")
                waitFor { find(automation.rootInActiveWindow, "关闭并撤销授权") != null }
                assertTrue(app.channels.permitted(ChannelSettings.Channel.OCR))
                assertTrue(app.channels.enabled(ChannelSettings.Channel.OCR))
                assertTrue(app.channels.automaticEnabled())
                click("关闭并撤销授权")
                waitFor { !app.channels.permitted(ChannelSettings.Channel.OCR) && ScreenCaptureService.current==null }
                assertFalse(app.channels.enabled(ChannelSettings.Channel.OCR))
                assertFalse(app.channels.automaticEnabled())
                assertFalse(app.channels.enabled(ChannelSettings.Channel.SMS));assertFalse(app.channels.enabled(ChannelSettings.Channel.NOTIFICATION))
                web.run("refresh()")
                web.await("!channels.ocr.enabled && !channels.ocr.permitted && !automatic.enabled")
            }
        } finally {
            Settings.Secure.putString(resolver,"enabled_accessibility_services",previousServices)
            Settings.Secure.putInt(resolver,"accessibility_enabled",previousEnabled)
            automation.dropShellPermissionIdentity()
            app.channels.setAutoPackage(PaymentApps.WECHAT, wechatSelected)
            app.channels.setAutomaticEnabled(automatic)
            switches.forEach { (channel,value)->app.channels.set(channel,value) };app.changed()
        }
    }
}
