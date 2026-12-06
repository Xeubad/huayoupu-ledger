package net.ankio.ledger

import android.graphics.BitmapFactory
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import net.ankio.ledger.core.Direction
import net.ankio.ledger.data.CategoryResolver
import net.ankio.ledger.data.MerchantNames
import net.ankio.ledger.data.MerchantProfile
import net.ankio.ledger.data.MerchantProfiles
import net.ankio.ledger.ocr.VisionAiSettings
import net.ankio.ledger.ui.MainActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** 商户知识库端到端：离线命中、页面展示、删除后失效。 */
@RunWith(AndroidJUnit4::class)
class MerchantKnowledgeE2ETest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val app get() = ApplicationProvider.getApplicationContext<LedgerApp>()
    private val merchant = "合成咖啡店"
    private val key by lazy { requireNotNull(MerchantNames.key(merchant)) }
    private val imageFile by lazy { File(context.getExternalFilesDir(null), "vision-ai-input.jpg") }

    @Before
    fun seedProfile() {
        // 关闭云端，验证只靠本地档案也能命中。
        VisionAiSettings(context).save(false, false, "custom", "", "", 0, null)
        MerchantProfiles.upsert(
            app.store.writableDatabase,
            MerchantProfile(key, Direction.EXPENSE, merchant, "餐饮/咖啡"),
        )
    }

    @After
    fun cleanup() {
        MerchantProfiles.delete(app.store.writableDatabase, key, Direction.EXPENSE)
    }

    private suspend fun recognize(): net.ankio.ledger.ocr.RecognitionResult {
        require(imageFile.isFile) { "缺少测试图片 vision-ai-input.jpg" }
        val bitmap = BitmapFactory.decodeFile(imageFile.absolutePath)
        return app.recognizer.recognizePrepared(app.recognizer.prepareScreenshot(bitmap), origin = "image")
    }

    @Test
    fun memoryDrivesCategoryWithoutCloud() = runBlocking {
        val result = recognize()
        assertEquals("餐饮/咖啡", result.bill?.category)
        assertEquals(CategoryResolver.MEMORY, result.categorySource)
        assertEquals(12850L, result.bill?.amountCents)
    }

    @Test
    fun profileVisibleInPageAndDeleteDisablesMemory() = runBlocking {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val web = WebUiProbe(scenario)
            web.ready()
            web.run("go('merchant-profiles')")
            web.await("document.querySelector('#merchant-profiles').classList.contains('mobile-active')")
            web.await("document.getElementById('merchant-profiles-list').textContent.includes('$merchant')")
            web.run("document.querySelector('[data-profile-key=\"$key\"]').click()")
            web.await("!document.getElementById('merchant-profiles-list').textContent.includes('$merchant')")
        }
        // 删除档案后再识别，不再命中记忆。
        val result = recognize()
        assertNotEquals(CategoryResolver.MEMORY, result.categorySource)
        assertTrue(result.bill?.category != "餐饮/咖啡")
    }
}
