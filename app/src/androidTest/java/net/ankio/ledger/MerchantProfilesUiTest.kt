package net.ankio.ledger

import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.ankio.ledger.core.Direction
import net.ankio.ledger.data.MerchantProfile
import net.ankio.ledger.data.MerchantProfiles
import net.ankio.ledger.ui.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** 商户知识库页面：入口、列表渲染和删除。 */
@RunWith(AndroidJUnit4::class)
class MerchantProfilesUiTest {
    private val app get() = ApplicationProvider.getApplicationContext<LedgerApp>()

    @Test
    fun entryOpensKnowledgeBaseAndBackReturnsToSettings() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val web = WebUiProbe(scenario)
            web.ready()
            web.run("go('settings')")
            web.await("document.querySelector('#settings').classList.contains('mobile-active')")
            assertEquals("true", web.value("!!document.getElementById('merchant-profiles-entry')"))

            web.run("document.getElementById('merchant-profiles-entry').click()")
            web.await("document.querySelector('#merchant-profiles').classList.contains('mobile-active')")
            web.run("document.getElementById('merchant-profiles-back').click()")
            web.await("document.querySelector('#settings').classList.contains('mobile-active')")
        }
    }

    @Test
    fun listRendersAndDeletesProfile() {
        val key = "ui-test-profile-${System.nanoTime()}"
        MerchantProfiles.upsert(
            app.store.writableDatabase,
            MerchantProfile(key, Direction.EXPENSE, "UI 测试商户", "餐饮"),
        )
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.ready()
                web.run("go('merchant-profiles')")
                web.await("document.querySelector('#merchant-profiles').classList.contains('mobile-active')")
                web.await("document.getElementById('merchant-profiles-list').textContent.includes('UI 测试商户')")

                // 删除后列表立即移除，已有账单不受影响。
                web.run("document.querySelector('[data-profile-key=\"$key\"]').click()")
                web.await("!document.getElementById('merchant-profiles-list').textContent.includes('UI 测试商户')")
            }
        } finally {
            MerchantProfiles.delete(app.store.writableDatabase, key, Direction.EXPENSE)
        }
    }
}
