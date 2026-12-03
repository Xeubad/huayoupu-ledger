package net.ankio.ledger

import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.ankio.ledger.core.Direction
import net.ankio.ledger.data.MerchantProfile
import net.ankio.ledger.data.MerchantProfiles
import net.ankio.ledger.ui.MainActivity
import org.junit.Test
import org.junit.runner.RunWith

/** 临时截图探针：预置两条档案并停在知识库页面，供主机截屏。 */
@RunWith(AndroidJUnit4::class)
class MerchantProfilesShotProbe {
    private val app get() = ApplicationProvider.getApplicationContext<LedgerApp>()

    @Test
    fun capture() {
        val keys = listOf("shot-profile-1", "shot-profile-2")
        MerchantProfiles.upsert(app.store.writableDatabase,
            MerchantProfile(keys[0], Direction.EXPENSE, "合成咖啡店", "餐饮/咖啡"))
        MerchantProfiles.upsert(app.store.writableDatabase,
            MerchantProfile(keys[1], Direction.EXPENSE, "朴大叔拌饭", "餐饮/日常用餐"))
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.ready()
                web.run("go('merchant-profiles')")
                web.await("document.querySelector('#merchant-profiles').classList.contains('mobile-active')")
                // 留出窗口给主机端 adb exec-out 截图。
                SystemClock.sleep(12_000)
            }
        } finally {
            keys.forEach { MerchantProfiles.delete(app.store.writableDatabase, it, Direction.EXPENSE) }
        }
    }
}
