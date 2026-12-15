package net.ankio.ledger.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.ankio.ledger.core.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class MerchantEnrichmentTest {
    @Test fun channelPlaceholdersNeverLearnOrOverwriteHistoricalProfiles() {
        val direction = Direction.EXPENSE
        val real = (store.ingest(capture("合成餐馆"), bill("合成餐馆").copy(category = "餐饮")) as IngestResult.Saved).record
        store.rememberMerchant(real)
        val legacyKey = java.security.MessageDigest.getInstance("SHA-256").digest("支付宝扣款".toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val legacy = MerchantProfile(legacyKey, direction, "支付宝扣款", "购物", updatedAt = Long.MAX_VALUE)
        assertEquals(1, store.mergeMerchantProfiles(listOf(legacy)))
        val before = store.recentProfiles(direction)
        assertEquals(listOf(legacy, store.merchantProfile(MerchantNames.key("合成餐馆")!!, direction)), before)
        assertEquals("合成餐馆", store.recentProfiles(direction, 1, trustedOnly = true).single().merchantName)
        val history = store.all()
        for ((index, merchant) in listOf("支付宝扣款", "支付宝支出").withIndex()) {
            val time = at - (index + 1) * 86_400_000L
            val id = "2026110500000000000$index"
            val source = Capture(Source.OCR, PaymentApps.ALIPAY, "$merchant\n¥10.00\n付款成功\n交易单号：$id", time)
            val parsed = ParsedBill(1000L, direction, merchant, "餐饮", time, id, true, "", true)
            val saved = (store.ingest(source, parsed) as IngestResult.Saved).record
            assertEquals(RecordState.POSTED, saved.state)
            assertEquals("支付宝支出", saved.bill.merchant)
            assertFalse(MerchantProfiles.learn(store.writableDatabase, merchant, direction, "餐饮"))
            store.rememberMerchant(saved.copy(bill = parsed))
            val newCategory = store.categoryNames(direction).first { it != saved.bill.category }
            assertTrue(store.updateBillCategory(saved.id, saved.uid, newCategory))
            assertTrue(store.categoryHistory(merchant, direction).isEmpty())
        }
        assertEquals(0, store.rebuildMerchantProfiles())
        assertEquals(before, store.recentProfiles(direction))
        assertEquals(history, history.map { store.get(it.id) })
        assertEquals(history.size + 2, store.all().size)
    }

    @Test fun sameTransactionRepairsSocialOrNavigationCopyWithoutChangingMoneyOrUserEdits() {
        for(copy in listOf("附近门店>","等2000+人喜欢")) {
            val old=(store.ingest(capture(copy),bill(copy)) as IngestResult.Saved).record
            store.saveEdited(old.copy(note="保留备注",bill=old.bill.copy(category="用户分类")))
            store.ingest(capture("合成餐馆",1000),bill("合成餐馆"),merchantIcon=byteArrayOf(9))
            val corrected=store.get(old.id)!!
            assertEquals("合成餐馆",corrected.bill.merchant)
            assertEquals("保留备注",corrected.note);assertEquals("用户分类",corrected.bill.category)
            assertEquals(old.bill.amountCents,corrected.bill.amountCents);assertEquals(old.uid,corrected.uid)
            assertArrayEquals(byteArrayOf(9),store.merchantIcon(old.id))
            store.delete(old.id)
        }
    }

    @Test fun retainedScreenshotCanRepairInterfaceCopyButCannotReplaceUserAuthoredName() {
        val copy="等1万+人喜欢"
        val old=(store.ingest(capture(copy),bill(copy)) as IngestResult.Saved).record
        assertTrue(store.merchantLabelRepairCandidates().any { it.id==old.id })
        assertFalse(store.repairMerchantLabel(old.id,bill("合成餐馆").copy(amountCents=200),null))
        assertTrue(store.repairMerchantLabel(old.id,bill("合成餐馆"),byteArrayOf(9)))
        assertEquals("合成餐馆",store.get(old.id)!!.bill.merchant)
        store.saveEdited(store.get(old.id)!!.copy(bill=bill("我的门店")))
        assertFalse(store.repairMerchantLabel(old.id,bill("合成餐馆"),null))
    }
    private val context=ApplicationProvider.getApplicationContext<Context>()
    private val name="merchant-enrichment-${UUID.randomUUID()}.db"
    private val store=LedgerStore(context,name)
    private val at=System.currentTimeMillis()
    private fun capture(name:String,delta:Long=0)=Capture(Source.OCR,PaymentApps.WECHAT,
        "$name\n-100.60\n支付成功\n商品\n$name\n商户全称\n合成市${name}有限公司\n交易单号\n4200003144202610117903762623",at+delta)
    private fun bill(name:String)=ParsedBill(10060,Direction.EXPENSE,name,"其他",at,"4200003144202610117903762623",true,"",true)
    private val cafe = "合成回放餐馆"
    private val expense = Direction.EXPENSE
    private fun manual() = LedgerRecord(capture = Capture(Source.MANUAL, "manual", "", at),
        bill = bill(cafe).copy(amountCents = 1234, category = "餐饮", transactionId = null), state = RecordState.POSTED)
    private fun choice(row: LedgerRecord, path: String = "餐饮") = ChoiceIntent(UUID.randomUUID().toString(),
        row.uid.takeIf { row.id != 0L }, row.revision, Key(expense, path),
        if (row.id == 0L) ChoiceOrigin.MANUAL else ChoiceOrigin.RESULT, true)
    private fun count(table: String) = store.readableDatabase.rawQuery("SELECT COUNT(*) FROM $table", null).use {
        check(it.moveToFirst())
        it.getInt(0)
    }

    @Test fun sameChoiceLearnsOnce() {
        val row = store.saveEdited(manual())
        val intent = choice(row)
        val first = store.updateBillCategory(row.id, intent)
        assertFalse(first.changed)
        assertTrue(first.learned)
        assertEquals(first, store.updateBillCategory(row.id, intent))
        assertEquals(1, count("choice_receipt"))
        val fresh = store.get(row.id)!!
        assertTrue(store.updateBillCategory(row.id, choice(fresh)).seq > first.seq)
    }

    @Test fun noteOnlyAndDirectReview() {
        val review = (store.ingest(capture(cafe), bill(cafe), requireReview = true) as IngestResult.Saved).record
        assertEquals(RecordState.REVIEW, review.state)
        val row = store.saveEdited(review)
        store.saveEdited(row.copy(note = "仅备注"))
        assertEquals(0, count("choice_receipt"))
        assertEquals(0, count("merchant_choice"))
    }

    @Test fun directReviewUsesLatestChoiceForFinalMerchantWithoutLearning() {
        val review = (store.ingest(capture(cafe), bill(cafe).copy(category = "餐饮"),
            requireReview = true) as IngestResult.Saved).record
        assertEquals(RecordState.REVIEW, review.state)
        val finalMerchant = "合成待核末店"
        val seed = store.saveEdited(manual().copy(bill = manual().bill.copy(merchant = finalMerchant)))
        store.updateBillCategory(seed.id, choice(seed, "交通"))
        val saved = store.saveEdited(review.copy(bill = review.bill.copy(merchant = finalMerchant)))
        assertEquals(RecordState.POSTED, saved.state)
        assertEquals("交通", saved.bill.category)
        assertEquals(1, count("choice_receipt"))
        assertNull(store.merchantPreference(MerchantNames.key(finalMerchant)!!, Direction.INCOME))
    }

    @Test fun explicitReviewOverridesNewerPreference() {
        val review = (store.ingest(capture(cafe), bill(cafe).copy(category = "餐饮"),
            requireReview = true) as IngestResult.Saved).record
        val seed = store.saveEdited(manual())
        store.updateBillCategory(seed.id, choice(seed, "交通"))
        val confirmed = choice(review).copy(origin = ChoiceOrigin.REVIEW)
        assertEquals("餐饮", store.saveEdited(review, intent = confirmed).bill.category)
        assertEquals("餐饮", store.merchantPreference(MerchantNames.key(cafe)!!, expense)?.path)
        assertEquals(2, count("choice_receipt"))
    }

    @Test fun explicitMerchantMatchingCategorySurvivesSaveNoteAndRecategorization() {
        val name = "合成同名茶馆"
        assertTrue(store.addCategory(CustomCategory(name, expense)))
        val key = MerchantNames.key(name)!!
        val input = manual().copy(bill = manual().bill.copy(merchant = name, category = name))
        val id = store.saveEdited(input, intent = choice(input, name)).id
        val saved = store.get(id)!!
        assertEquals(name, saved.bill.merchant)
        assertEquals(name, store.merchantPreference(key, expense)?.path)
        assertEquals(mapOf(name to 1), store.categoryHistory(name, expense))

        store.saveEdited(saved.copy(note = "仅改备注"))
        val edited = store.get(id)!!
        assertEquals("仅改备注", edited.note)
        assertEquals(name, edited.bill.merchant)
        assertEquals(1, count("choice_receipt"))

        assertTrue(store.updateBillCategory(id, choice(edited, "交通")).learned)
        val changed = store.get(id)!!
        assertEquals(name, changed.bill.merchant)
        assertEquals("交通", changed.bill.category)
        assertEquals("交通", store.merchantPreference(key, expense)?.path)
        assertEquals(name, store.merchantProfile(key, expense)?.merchantName)
    }

    @Test fun manualTitleNeverBecomesMerchantEvidence() {
        val title = "合成手记分类"
        assertTrue(store.addCategory(CustomCategory(title, expense)))
        val input = manual().copy(bill = manual().bill.copy(merchant = "", category = title))
        val saved = store.saveEdited(input, intent = choice(input, title))
        assertEquals(title, saved.bill.category)
        assertEquals(1, count("choice_receipt WHERE learned=0"))
        assertEquals(0, count("merchant_choice"))
        // 模拟升级前以分类当商户的存量行。
        store.writableDatabase.execSQL("UPDATE records SET merchant=category, manual_merchant=NULL WHERE id=?", arrayOf(saved.id))
        assertTrue(store.categoryHistory(title, expense).isEmpty())
        store.rebuildMerchantProfiles()
        val legacy = store.saveEdited(store.get(saved.id)!!.copy(note = "保留旧商户"))
        assertEquals(title, legacy.bill.merchant)
        store.rememberMerchant(legacy)
        assertFalse(store.updateBillCategory(saved.id, choice(legacy, "交通")).learned)
        val changed = store.get(saved.id)!!
        assertEquals(title, changed.bill.merchant)
        store.rememberMerchant(changed)
        store.rebuildMerchantProfiles()
        assertTrue(store.categoryHistory(title, expense).isEmpty())
        assertNull(store.merchantProfile(MerchantNames.key(title)!!, expense))
        assertEquals(0, count("merchant_choice"))

        val real = "合成后填商户"
        assertTrue(store.addCategory(CustomCategory(real, expense)))
        val corrected = changed.copy(bill = changed.bill.copy(merchant = real, category = real))
        val intent = choice(changed, real).copy(origin = ChoiceOrigin.EDIT)
        val savedReal = store.saveEdited(corrected, intent = intent)
        assertEquals(real, savedReal.bill.merchant)
        assertEquals(real, store.merchantPreference(MerchantNames.key(real)!!, expense)?.path)
    }

    @Test fun archivedReviewRequiresReselectionButPostedNotesRemainEditable() {
        val posted = store.saveEdited(manual())
        val review = (store.ingest(capture(cafe), bill(cafe).copy(category = "餐饮"),
            requireReview = true) as IngestResult.Saved).record
        assertEquals(RecordState.REVIEW, review.state)
        assertEquals("餐饮", review.bill.category)
        store.setCategoryDisabled(expense, "餐饮", true)
        val failure = runCatching { store.saveEdited(review) }.exceptionOrNull()
        assertEquals("分类已变更，请重新选择", failure?.message)
        assertEquals(review, store.get(review.id))
        val edited = store.saveEdited(posted.copy(note = "仅备注"))
        assertEquals("餐饮", edited.bill.category)
        assertEquals("仅备注", edited.note)
        val fresh = store.get(review.id)!!
        val intent = choice(fresh, "交通").copy(origin = ChoiceOrigin.REVIEW)
        val saved = store.saveEdited(fresh.copy(bill = fresh.bill.copy(category = "交通")), intent = intent)
        assertEquals(RecordState.POSTED, saved.state)
        assertEquals("交通", store.merchantPreference(MerchantNames.key(cafe)!!, expense)?.path)
        assertEquals(1, count("choice_receipt"))
    }

    @Test fun lateRetry() {
        val row = store.saveEdited(manual())
        val old = choice(row)
        val first = store.updateBillCategory(row.id, old)
        val fresh = store.get(row.id)!!
        store.updateBillCategory(fresh.id, choice(fresh, "交通"))
        assertEquals(first, store.updateBillCategory(row.id, old))
        assertTrue(runCatching { store.updateBillCategory(row.id, choice(row)) }.isFailure)
        assertTrue(runCatching { store.updateBillCategory(row.id, old.copy(key = Key(expense, "交通"))) }.isFailure)
        assertEquals("交通", store.get(row.id)!!.bill.category)
        assertEquals("交通", store.merchantPreference(MerchantNames.key(cafe)!!, expense)?.path)
        assertEquals(2, count("choice_receipt"))
    }

    @Test fun rollbackBoth() {
        val account = store.saveAccount(LedgerAccount(name = "合成现金", amountCents = 10000))
        val intent = choice(manual())
        val db = store.writableDatabase
        db.execSQL("CREATE TEMP TRIGGER reject_choice BEFORE INSERT ON merchant_choice BEGIN SELECT RAISE(ABORT,'拒绝偏好'); END")
        fun post(request: ChoiceIntent) = store.saveEdited(manual(), account.uid, true, request)
        assertTrue(runCatching { post(intent) }.exceptionOrNull()?.message?.contains("拒绝偏好") == true)
        assertTrue(store.all().isEmpty())
        assertEquals(10000L, store.accounts().single().amountCents)
        for (table in listOf("choice_receipt", "merchant_choice", "save_receipt", "choice_generation")) assertEquals(0, count(table))
        db.execSQL("DROP TRIGGER reject_choice")
        val first = post(intent)
        assertEquals(first.id, post(intent).id)
        assertEquals(8766L, store.accounts().single().amountCents)
        assertNotEquals(first.id, post(choice(manual())).id)
        assertEquals(first.id, post(intent).id)
        assertEquals(7532L, store.accounts().single().amountCents)
        assertEquals(2, count("choice_receipt"))
    }

    @After fun close(){store.all().forEach { store.delete(it.id) };store.close();context.deleteDatabase(name)}

    @Test fun sameTransactionRepairsTruncatedRecognizedNameAndAddsMissingIconWithoutChangingEdits() {
        val old=(store.ingest(capture("合成商"),bill("合成商"),screenshot=byteArrayOf(1)) as IngestResult.Saved).record
        store.saveEdited(old.copy(note="用户备注",bill=old.bill.copy(category="日用购物")))
        val result=store.ingest(capture("合成商贸",1000),bill("合成商贸"),screenshot=byteArrayOf(2),merchantIcon=byteArrayOf(9)) as IngestResult.Saved
        assertEquals(old.id,result.record.id);assertEquals("合成商贸",result.record.bill.merchant)
        assertEquals("合成商贸",store.get(old.id)!!.bill.merchant)
        // 旧名“日用购物”入库时归一化为新分类树的值。
        assertEquals("用户备注",result.record.note);assertEquals("购物/日常",result.record.bill.category)
        assertEquals(old.bill.amountCents,result.record.bill.amountCents);assertEquals(old.bill.occurredAt,result.record.bill.occurredAt)
        assertEquals(old.uid,result.record.uid);assertEquals(1,store.all().size)
        assertArrayEquals(byteArrayOf(9),store.merchantIcon(old.id));assertEquals(2,store.captureHistory(old.id).size)
        store.ingest(capture("合成商贸",2000),bill("合成商贸"),screenshot=byteArrayOf(2))
        assertEquals(1,store.all().size);assertArrayEquals(byteArrayOf(9),store.merchantIcon(old.id))
    }

    @Test fun manualShortenedMerchantIsNotReplacedOrGivenAnotherNamesIcon() {
        val old=(store.ingest(capture("合成商贸"),bill("合成商贸")) as IngestResult.Saved).record
        store.saveEdited(old.copy(bill=old.bill.copy(merchant="合成商")))
        store.ingest(capture("合成商贸",1000),bill("合成商贸"),merchantIcon=byteArrayOf(9))
        assertEquals("合成商",store.get(old.id)!!.bill.merchant);assertNull(store.merchantIcon(old.id));assertEquals(1,store.all().size)
    }

    @Test fun oneUncorroboratedPrefixExtensionCannotRenameTheMerchant() {
        val old=(store.ingest(capture("合成商"),bill("合成商")) as IngestResult.Saved).record
        store.ingest(Capture(Source.OCR,PaymentApps.WECHAT,"合成商贸\n-100.60",at+1000),bill("合成商贸"),merchantIcon=byteArrayOf(9))
        assertEquals("合成商",store.get(old.id)!!.bill.merchant);assertNull(store.merchantIcon(old.id))
    }

    @Test fun laterMissingIconAndShorterOrDifferentMerchantCannotDowngradeOriginal() {
        val old=(store.ingest(capture("合成商贸"),bill("合成商贸"),merchantIcon=byteArrayOf(9)) as IngestResult.Saved).record
        store.ingest(capture("合成商",1000),bill("合成商"))
        store.ingest(capture("另一家商户",2000),bill("另一家商户"),merchantIcon=byteArrayOf(8))
        assertEquals("合成商贸",store.get(old.id)!!.bill.merchant);assertArrayEquals(byteArrayOf(9),store.merchantIcon(old.id));assertEquals(1,store.all().size)
    }

    @Test fun sameImageCanGainAnIconOnSecondPassWithoutAddingHistoryOrExpense() {
        val old=(store.ingest(capture("合成商贸"),bill("合成商贸"),screenshot=byteArrayOf(1)) as IngestResult.Saved).record
        store.ingest(capture("合成商贸",1000),bill("合成商贸"),screenshot=byteArrayOf(1),merchantIcon=byteArrayOf(9))
        assertEquals(1,store.all().size);assertEquals(1,store.captureHistory(old.id).size);assertArrayEquals(byteArrayOf(9),store.merchantIcon(old.id))
    }

    @Test fun correctingNameWithoutANewCropKeepsTheExistingIcon() {
        val old=(store.ingest(capture("合成商"),bill("合成商"),merchantIcon=byteArrayOf(9)) as IngestResult.Saved).record
        store.ingest(capture("合成商贸",1000),bill("合成商贸"))
        assertEquals("合成商贸",store.get(old.id)!!.bill.merchant);assertArrayEquals(byteArrayOf(9),store.merchantIcon(old.id))
    }
}
