package net.ankio.ledger.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.ankio.ledger.core.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AutomaticCategoryTest {
    @Test fun archivedParentBlocksLegacyAndLocalCandidatesAtInsert() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "category-archive-${UUID.randomUUID()}.db"
        try {
            LedgerStore(context, name).use { store ->
                store.setCategoryDisabled(Direction.EXPENSE, "交通", true)
                listOf("交通", "交通出行", "交通/打车", "打车租车", "出租车").forEachIndexed { i, path ->
                    val capture = Capture(Source.OCR, PaymentApps.WECHAT, path, 1700000000000L)
                    val bill = ParsedBill(1200L + i, Direction.EXPENSE, "合成商户$i", path, capture.receivedAt, "TEST-$i", true, "")
                    val saved = store.ingest(capture, bill, defaultCategory = "交通") as IngestResult.Saved
                    assertEquals(path, "其他支出", saved.record.bill.category)
                    assertEquals(path, saved.record.capture.text)
                }
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun failedMerchantLearningRollsBackCategoryAndCanBeRetried() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "category-rollback-${UUID.randomUUID()}.db"
        try {
            LedgerStore(context, dbName).use { store ->
                val now = System.currentTimeMillis()
                val capture = Capture(Source.OCR, PaymentApps.WECHAT, "合成付款", now)
                val bill = ParsedBill(1200, Direction.EXPENSE, "合成商户", "餐饮", now, "TEST-ORDER", true, "")
                val original = (store.ingest(capture, bill) as IngestResult.Saved).record
                val key = requireNotNull(MerchantNames.key(bill.merchant))
                fun profile() = requireNotNull(store.merchantProfile(key, Direction.EXPENSE))
                val before = profile()
                assertEquals(MerchantProfiles.SOURCE_AUTO, before.source)
                val db = store.writableDatabase
                db.execSQL("CREATE TRIGGER reject_profile BEFORE INSERT ON merchant_profiles BEGIN SELECT RAISE(ABORT,'synthetic failure'); END")
                val failure = runCatching { store.updateBillCategory(original.id, original.uid, "交通") }.exceptionOrNull()
                assertTrue(failure is android.database.sqlite.SQLiteException)
                assertFalse(db.inTransaction())
                assertEquals(original, store.get(original.id))
                assertEquals(before, profile())
                db.execSQL("DROP TRIGGER reject_profile")
                assertTrue(store.updateBillCategory(original.id, original.uid, "交通"))
                assertEquals("交通", requireNotNull(store.get(original.id)).bill.category)
                assertEquals("交通", profile().category)
                assertEquals(MerchantProfiles.SOURCE_USER, profile().source)
            }
        } finally { context.deleteDatabase(dbName) }
    }

    @Test fun defaultOnlyFillsOtherAndManualSelectionSurvivesRepeatedRecognition() {
        val context=ApplicationProvider.getApplicationContext<Context>()
        val dbName="automatic-category-${UUID.randomUUID()}.db"
        try {
            LedgerStore(context,dbName).use { store ->
                val now=System.currentTimeMillis()
                val capture=Capture(Source.OCR,PaymentApps.WECHAT,"合成支付记录",now)
                val unknown=ParsedBill(1200,Direction.EXPENSE,"合成商户","其他",now,"SYNTHETIC-${UUID.randomUUID()}",true,"")
                fun save(bill:ParsedBill,category:String?="住宿",review:Boolean=false)=
                    (store.ingest(capture,bill,requireReview=review,defaultCategory=category) as IngestResult.Saved).record
                val fallback=save(unknown)
                val known=save(unknown.copy(category="餐饮美食",amountCents=1300,transactionId="SYNTHETIC-${UUID.randomUUID()}"))
                val review=save(unknown.copy(amountCents=1400,transactionId="SYNTHETIC-${UUID.randomUUID()}"),review=true)
                assertEquals("住宿",fallback.bill.category)
                // 识别器的旧一级名在入库前归一化到新分类树。
                assertEquals("餐饮",known.bill.category)
                assertEquals("其他支出",review.bill.category)
                assertEquals(RecordState.REVIEW,review.state)
                assertFalse(store.updateBillCategory(fallback.id,"stale", "日用"))
                assertFalse(store.updateBillCategory(fallback.id,fallback.uid,"工资"))
                assertTrue(store.updateBillCategory(fallback.id,fallback.uid,"购物/日常"))
                // 用户改分类即学习：商户记忆写入，同商户历史可统计。
                val merchantKey=requireNotNull(MerchantNames.key("合成商户"))
                assertEquals("购物/日常",store.merchantCategory(merchantKey,Direction.EXPENSE))
                assertEquals(mapOf("购物/日常" to 1,"餐饮" to 1),
                    store.categoryHistory("合成商户",Direction.EXPENSE))
                store.ingest(capture,unknown,defaultCategory="住宿")
                assertEquals(fallback.copy(bill=fallback.bill.copy(category="购物/日常")),store.get(fallback.id))
                assertEquals(known,store.get(known.id))
                // 再改一次按最近一次覆盖。
                assertTrue(store.updateBillCategory(known.id,known.uid,"交通"))
                assertEquals("交通",store.merchantCategory(merchantKey,Direction.EXPENSE))
                // 商户档案保留显示名，可列出最近使用的档案。
                val profile=requireNotNull(store.merchantProfile(merchantKey,Direction.EXPENSE))
                assertEquals("合成商户",profile.merchantName)
                assertEquals("交通",profile.category)
                assertTrue(store.recentProfiles(Direction.EXPENSE).any { it.merchantKey==merchantKey })
                // 删除只移除档案，不影响已有账单。
                assertTrue(MerchantProfiles.delete(store.writableDatabase,merchantKey,Direction.EXPENSE))
                assertNull(store.merchantProfile(merchantKey,Direction.EXPENSE))
                assertEquals(3,store.all().size)
            }
        } finally { context.deleteDatabase(dbName) }
    }
}
