package net.ankio.ledger

import android.content.pm.PackageManager
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.ankio.ledger.ui.MainActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BundledRecognitionUiTest {
    private val app get()=ApplicationProvider.getApplicationContext<LedgerApp>()
    @Test fun everyPermissionStageOmitsModelConfigurationAndEngineLabels() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val web=WebUiProbe(scenario);web.ready()
            listOf("accessibility","restricted","background","review","done").forEach { stage ->
                web.run("window.LedgerSetup.render({kind:'shake',stage:'$stage',target:'摇一摇识别',next:'battery',focusStep:'battery',rows:['battery','autostart','task_lock'].map(key=>({key,done:false,skipped:false})),message:'',enableAfter:true,permitted:true})")
                web.await("document.querySelector('#detailDialog').open && !/(OCR|模型|API Key|远端|云端)/i.test(document.querySelector('#detailContent').textContent)")
                assertEquals("2",web.value("document.querySelectorAll('.flow-progress>span').length"))
            }
            web.run("window.LedgerSetup.close(false)")
        }
    }
    @Test fun settingsAndHelpKeepRecognitionOfflineAndUpdatesLimitedToFork() {
        val permissions = app.packageManager.getPackageInfo(app.packageName,PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty()
        // 视觉 AI 是用户主动开启的可选联网功能，INTERNET 权限不再随更新仓库绑定；
        // 本地识别仍离线运行，WebView 继续禁止网络加载（见下方断言）。
        assertEquals(BuildConfig.ONLINE_UPDATE, "android.permission.REQUEST_INSTALL_PACKAGES" in permissions)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val web=WebUiProbe(scenario);web.ready();web.run("go('settings')")
            web.await("!document.querySelector('#model-info') && !!document.querySelector('#backup') && !!document.querySelector('.privacy-banner')")
            web.await("!/(OCR|识别模型|API Key|远端|云端)/i.test(document.querySelector('#settings').textContent)")
            web.run("document.querySelector('#settings-help').click()")
            web.await("document.querySelector('#sheet-content').textContent.includes('截图不上传') && !/(OCR|识别模型|API Key|远端|云端)/i.test(document.querySelector('#sheet-content').textContent)")
            web.run("closeSheet(false)")
            scenario.onActivity { activity ->
                assertFalse(net.ankio.ledger.ui.LedgerWebBridge::class.java.methods.any { it.name.startsWith("configureModel") })
                activity.privacy()
                val page=activity.window.decorView.findViewWithTag<View>("privacy-page")!!
                val text=texts(page)
                assertTrue(text.contains("截图不上传"))
                assertFalse(Regex("OCR|API Key|远端|云端",RegexOption.IGNORE_CASE).containsMatchIn(text))
                activity.modelPage!!.dismiss(false)
                activity.showAbout()
                val aboutPage=activity.window.decorView.findViewWithTag<View>("about-page")!!
                // 发行说明也可能提到「版本与更新」，这里检查实际的操作按钮。
                val updateButton=findUpdateButton(aboutPage)
                assertEquals(activity.forkUpdateOnline(), updateButton != null)
                updateButton?.let { assertTrue(it.isEnabled && it.isClickable && it.hasOnClickListeners()) }
                if (!BuildConfig.ONLINE_UPDATE) assertFalse(activity.forkUpdateOnline())
                assertTrue(activity.webView.settings.blockNetworkLoads)
                // 关于页会展示当前版本更新日志，「云端备份」是用户可见功能，不再视为泄露。
                assertFalse(Regex("OCR|API Key|远端",RegexOption.IGNORE_CASE).containsMatchIn(texts(aboutPage)))
                activity.modelPage!!.dismiss(false)
            }
        }
    }
    private fun findUpdateButton(view: View): Button? {
        if (view is Button && view.text.toString() == "版本与更新") return view
        return (view as? ViewGroup)?.let { group ->
            (0 until group.childCount).firstNotNullOfOrNull { findUpdateButton(group.getChildAt(it)) }
        }
    }

    private fun texts(view:View):String=(if(view is TextView)view.text.toString() else "")+
        if(view is ViewGroup)(0 until view.childCount).joinToString(" ") { texts(view.getChildAt(it)) } else ""
}
