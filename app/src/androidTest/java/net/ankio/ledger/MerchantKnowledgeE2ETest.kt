package net.ankio.ledger

import android.graphics.BitmapFactory
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import net.ankio.ledger.core.*
import net.ankio.ledger.data.ChoiceIntent
import net.ankio.ledger.data.ChoiceOrigin
import net.ankio.ledger.data.IngestResult
import net.ankio.ledger.data.Key
import net.ankio.ledger.data.LedgerStore
import net.ankio.ledger.data.LedgerRecord
import net.ankio.ledger.data.WriteKind
import org.json.JSONObject
import java.util.UUID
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
        app.store.writableDatabase.delete("merchant_choice", "[key]=? AND direction=?", arrayOf(key, "EXPENSE"))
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
            web.run("go('settings');document.getElementById('merchant-profiles-entry').click()")
            val row = "document.querySelector('.merchant-profile[data-profile-key=\"$key\"]')"
            web.await("$row?.textContent.includes('$merchant')")
            web.run("$row.querySelector('[data-action=FORGET]').click()")
            web.run("$row.querySelector('.merchant-detail button:last-child').click()")
            web.await("$row?.textContent.includes('已忘记')")
        }
        // 删除档案后再识别，不再命中记忆。
        val result = recognize()
        assertNotEquals(CategoryResolver.MEMORY, result.categorySource)
        assertTrue(result.bill?.category != "餐饮/咖啡")
    }

    @Test
    fun forgetSurvivesRebuild() {
        val dbName = "synthetic-${UUID.randomUUID()}.db"
        val expense = Direction.EXPENSE
        val bill = ParsedBill(1200L, expense, merchant, "餐饮", 1783000000000L, null, true, "")
        val row = LedgerRecord(capture = Capture(Source.OCR, "image", "合成", bill.occurredAt),
            bill = bill, state = RecordState.POSTED)
        val store = LedgerStore(context, dbName)
        fun action(type: String) = store.knowledge.action(JSONObject().put("action", type).put("key", key)
            .put("path", "交通").put("direction", expense.name).put("opId", UUID.randomUUID().toString())
            .put("confirmed", true).put("expectedRev", store.knowledge.snapshot().first)).getJSONObject("data")
        val local = store.saveEdited(row)
        store.saveEdited(local.copy(note = "合成备注"))
        fun imported() = row.copy(uid = UUID.randomUUID().toString(), bill = bill.copy(category = "购物"))
        store.merge(listOf(imported()))
        for (kind in listOf(WriteKind.CSV, WriteKind.ZIP)) {
            store.mergeRestored(listOf(imported()), emptyList(), emptyList(), emptyList(), kind)
        }
        assertEquals(mapOf("餐饮" to 1), store.categoryHistory(merchant, expense))
        store.rebuildMerchantProfiles()
        val records = action("RECORDS").getJSONArray("records")
        assertEquals(listOf("ZIP", "CSV", "MERGE", "LOCAL"), (0 until records.length()).map {
            assertEquals("OCR", records.getJSONObject(it).getString("originalSource"))
            records.getJSONObject(it).getString("writeKind")
        })
        assertEquals("交通", action("SET").getString("path"))
        val old = requireNotNull(store.merchantProfile(key, expense))
        MerchantProfiles.upsert(store.writableDatabase, old.copy(direction = Direction.INCOME, category = "其他收益"))
        action("FORGET")
        store.close()
        assertEquals(0, store.mergeMerchantProfiles(listOf(old)))
        assertEquals(0, store.rebuildMerchantProfiles())
        assertTrue(store.categoryHistory(merchant, expense).isEmpty())
        assertEquals(null, store.merchantProfile(key, expense))
        assertEquals("其他收益", store.merchantCategory(key, Direction.INCOME))
        assertEquals("餐饮", store.get(local.id)?.bill?.category)
        assertEquals("合成备注", store.get(local.id)?.note)
        assertEquals(4, action("RECORDS").getJSONArray("records").length())
        assertEquals("USER", action("SET").getString("source"))
        action("AUTO")
        assertEquals(null, store.merchantPreference(key, expense))
        assertTrue(store.categoryHistory(merchant, expense).isEmpty())
        store.close()
    }

    @Test
    fun confirmedAliasRespectsDirectionAndForget() {
        val store = LedgerStore(context, "synthetic-${UUID.randomUUID()}.db")
        val side = Direction.EXPENSE
        val branchName = "合成咖啡店东店"
        val branch = requireNotNull(MerchantNames.key(branchName))
        MerchantProfiles.upsert(store.writableDatabase, MerchantProfile(key, side, merchant, "餐饮"))
        MerchantProfiles.upsert(store.writableDatabase, MerchantProfile(branch, side, branchName, "购物"))
        fun request(action: String, target: String = branch, brand: String = key) = JSONObject()
            .put("action", action).put("key", target).put("brandKey", brand).put("confirmed", true)
            .put("path", if (target == key) "餐饮" else "交通").put("direction", side.name)
            .put("opId", UUID.randomUUID().toString()).put("expectedRev", store.knowledge.snapshot().first)
        fun perform(input: JSONObject) = store.knowledge.action(input).getJSONObject("data")
        fun rejected(input: JSONObject) = assertTrue(runCatching { perform(input) }.exceptionOrNull() is IllegalArgumentException)
        val stale = request("LINK")
        perform(request("SET", key))
        rejected(stale)
        rejected(request("LINK").put("confirmed", false))
        assertEquals(null, store.resolveAlias(branch, side))
        val link = request("LINK")
        assertEquals("BRAND", perform(link).getString("source"))
        val seq = store.resolveAlias(branch, side)?.confirmedSeq
        assertTrue(requireNotNull(seq) > 0)
        assertEquals("餐饮", perform(link).getString("path"))
        assertEquals(seq, store.resolveAlias(branch, side)?.confirmedSeq)
        assertEquals(null, store.resolveAlias(branch, Direction.INCOME))
        assertEquals("交通", perform(request("SET")).getString("path"))
        rejected(request("LINK", key, branch))
        assertEquals("餐饮", perform(request("AUTO")).getString("path"))
        assertEquals("", perform(request("FORGET")).getString("path"))
        assertEquals(null, store.resolveAlias(branch, side))
        rejected(request("AUTO"))
        rejected(request("UNLINK").put("confirmed", false))
        val unlinked = perform(request("UNLINK"))
        assertEquals("", unlinked.getString("brandKey"))
        assertEquals(branch, unlinked.getString("key"))
        assertEquals("餐饮", store.merchantPreference(key, side)?.path)
        store.close()
    }

    private fun LedgerStore.manage(action: String, target: String = key, brand: String = ""): JSONObject =
        knowledge.action(JSONObject().put("action", action).put("key", target).put("brandKey", brand)
            .put("confirmed", true).put("path", "餐饮").put("direction", Direction.EXPENSE.name)
            .put("opId", UUID.randomUUID().toString()).put("expectedRev", knowledge.snapshot().first))
            .getJSONObject("data")

    @Test
    fun autoPreservesProfileMetadataAndReleasesCategory() {
        val store = LedgerStore(context, "synthetic-${UUID.randomUUID()}.db")
        val side = Direction.EXPENSE
        MerchantProfiles.upsert(store.writableDatabase, MerchantProfile(key, side, merchant, "购物", listOf("合成"), "备注"))
        store.manage("SET")
        assertEquals("", store.manage("AUTO").getString("path"))
        val profile = store.merchantProfile(key, side)
        assertEquals(listOf("合成"), profile?.tags)
        assertEquals("备注", profile?.note)
        assertEquals(null, store.merchantPreference(key, side))
        assertEquals(null, store.merchantCategory(key, side))
        assertTrue(store.recentProfiles(side, trustedOnly = true).isEmpty())
        assertTrue(MerchantProfiles.learn(store.writableDatabase, merchant, side, "交通"))
        assertEquals("交通", store.merchantCategory(key, side))
        assertEquals("备注", store.merchantProfile(key, side)?.note)
        store.close()
    }

    private fun LedgerStore.recognizeExpense(name: String, review: Boolean, amount: Long = 1200L): LedgerRecord {
        val bill = ParsedBill(amount, Direction.EXPENSE, name, "购物", 1783000000000L, null, true, "")
        val capture = Capture(Source.OCR, "shake", "合成付款$amount", bill.occurredAt)
        return (ingest(capture, bill, requireReview = review) as IngestResult.Saved).record
    }

    @Test
    fun reviewRequiresExplicitChoiceForHistoryAndRebuild() {
        val store = LedgerStore(context, "synthetic-${UUID.randomUUID()}.db")
        val side = Direction.EXPENSE
        val draft = store.recognizeExpense(merchant, review = true)
        assertEquals(RecordState.REVIEW, draft.state)
        val posted = store.saveEdited(draft)
        assertEquals(RecordState.POSTED, posted.state)
        store.saveEdited(posted.copy(note = "只改备注"))
        assertEquals(emptyMap<String, Int>(), store.categoryHistory(merchant, side))
        assertEquals(0, store.rebuildMerchantProfiles())
        assertEquals(null, store.merchantProfile(key, side))
        val confirmed = store.recognizeExpense(merchant, review = true, amount = 2800L)
        store.saveEdited(confirmed, intent = ChoiceIntent(UUID.randomUUID().toString(), confirmed.uid,
            confirmed.revision, Key(side, "购物"), ChoiceOrigin.REVIEW, true))
        assertEquals(mapOf("购物" to 1), store.categoryHistory(merchant, side))
        assertEquals("购物", store.merchantPreference(key, side)?.path)
        store.close()
    }

    @Test
    fun legacyProfilesRecoverOnlyTrustedNamesOrAllowKeyOnlyForget() {
        val store = LedgerStore(context, "synthetic-${UUID.randomUUID()}.db")
        val db = store.writableDatabase
        val side = Direction.EXPENSE
        val orphan = requireNotNull(MerchantNames.key("合成无名商店"))
        val bill = store.recognizeExpense(merchant, review = true)
        val invalid = store.recognizeExpense("支付宝扣款", review = true, amount = 3500L)
        db.execSQL("UPDATE record_origin SET merchantKey=?, writeKind='LEGACY', eligible=0 WHERE recordUid=?",
            arrayOf(orphan, invalid.uid))
        db.execSQL("UPDATE record_origin SET writeKind='LEGACY', eligible=0 WHERE recordUid=?", arrayOf(bill.uid))
        db.execSQL("CREATE TABLE merchant_categories(merchant_key TEXT,direction TEXT,category TEXT,source TEXT,updated_at INTEGER)")
        for (oldKey in listOf(key, orphan)) {
            db.execSQL("INSERT INTO merchant_categories VALUES(?, 'EXPENSE', '餐饮', 'user', 1)", arrayOf(oldKey))
        }
        db.execSQL("INSERT INTO merchant_categories VALUES(?, 'INCOME', '其他收益', 'user', 1)", arrayOf(key))
        MerchantProfiles.migrateFromCategories(db)
        val rows = store.knowledge.snapshot().second
        assertEquals(3, rows.length())
        assertEquals(merchant, store.merchantProfile(key, side)?.merchantName)
        assertEquals("餐饮", store.merchantCategory(key, side))
        assertEquals("", store.merchantProfile(key, Direction.INCOME)?.merchantName)
        val missing = (0 until rows.length()).map { rows.getJSONObject(it) }.single { it.getString("key") == orphan }
        assertTrue(missing.getBoolean("keyOnly"))
        assertEquals("", missing.getString("name"))
        assertTrue(runCatching { store.manage("SET", orphan) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals("FORGET", store.manage("FORGET", orphan).getString("mode"))
        assertEquals(null, store.merchantCategory(orphan, side))
        assertEquals(2, store.knowledge.snapshot().second.length())
        assertEquals("餐饮", store.manage("SET").getString("path"))
        store.close()
    }

    @Test
    fun brandPostingDoesNotTrainBranchAfterUnlink() {
        val store = LedgerStore(context, "synthetic-${UUID.randomUUID()}.db")
        val side = Direction.EXPENSE
        val branchName = "合成咖啡店东店"
        val branch = requireNotNull(MerchantNames.key(branchName))
        MerchantProfiles.upsert(store.writableDatabase, MerchantProfile(key, side, merchant, "餐饮"))
        MerchantProfiles.upsert(store.writableDatabase, MerchantProfile(branch, side, branchName, "购物",
            source = MerchantProfiles.SOURCE_AUTO))
        store.manage("SET")
        assertEquals("餐饮", store.manage("LINK", branch, key).getString("path"))
        val posted = store.recognizeExpense(branchName, review = false)
        assertEquals(RecordState.POSTED, posted.state)
        assertEquals("餐饮", posted.bill.category)
        assertEquals("购物", store.manage("UNLINK", branch, key).getString("path"))
        // 识别时已命中品牌，落账前门店解绑。旧结果不能反向训练门店。
        val pending = ParsedBill(2300L, side, branchName, "餐饮", 1783000600000L, null, true, "",
            categorySource = CategoryChoiceSource.BRAND)
        val capture = Capture(Source.OCR, "shake", "合成付款2300", pending.occurredAt)
        val delayed = (store.ingest(capture, pending, requireReview = false) as IngestResult.Saved).record
        assertEquals(RecordState.POSTED, delayed.state)
        assertEquals("餐饮", delayed.bill.category)
        assertEquals(emptyMap<String, Int>(), store.categoryHistory(branchName, side))
        assertEquals(0, store.rebuildMerchantProfiles())
        assertEquals("购物", store.merchantCategory(branch, side))
        assertEquals("餐饮", store.get(posted.id)?.bill?.category)
        store.close()
    }
}
