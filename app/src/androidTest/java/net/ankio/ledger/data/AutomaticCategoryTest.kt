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
    @Test fun defaultOnlyFillsOtherAndManualSelectionSurvivesRepeatedRecognition() {
        val context=ApplicationProvider.getApplicationContext<Context>()
        val dbName="automatic-category-${UUID.randomUUID()}.db"
        try {
            LedgerStore(context,dbName).use { store ->
                val now=System.currentTimeMillis()
                val capture=Capture(Source.OCR,PaymentApps.WECHAT,"合成支付记录",now)
                val unknown=ParsedBill(1200,Direction.EXPENSE,"合成商户","其他",now,"SYNTHETIC-${UUID.randomUUID()}",true,"")
                fun save(bill:ParsedBill,category:String?="居住",review:Boolean=false)=
                    (store.ingest(capture,bill,requireReview=review,defaultCategory=category) as IngestResult.Saved).record
                val fallback=save(unknown)
                val known=save(unknown.copy(category="餐饮美食",amountCents=1300,transactionId="SYNTHETIC-${UUID.randomUUID()}"))
                val review=save(unknown.copy(amountCents=1400,transactionId="SYNTHETIC-${UUID.randomUUID()}"),review=true)
                assertEquals("居住",fallback.bill.category)
                // 识别器的旧一级名在入库前归一化到新分类树。
                assertEquals("餐饮",known.bill.category)
                assertEquals("其他支出",review.bill.category)
                assertEquals(RecordState.REVIEW,review.state)
                assertFalse(store.updateBillCategory(fallback.id,"stale", "日用"))
                assertFalse(store.updateBillCategory(fallback.id,fallback.uid,"工资"))
                assertTrue(store.updateBillCategory(fallback.id,fallback.uid,"购物/生活用品"))
                // 用户改分类即学习：商户记忆写入，同商户历史可统计。
                val merchantKey=requireNotNull(MerchantNames.key("合成商户"))
                assertEquals("购物/生活用品",store.merchantCategory(merchantKey,Direction.EXPENSE))
                assertEquals(mapOf("购物/生活用品" to 1,"餐饮" to 1),
                    store.categoryHistory("合成商户",Direction.EXPENSE))
                store.ingest(capture,unknown,defaultCategory="居住")
                assertEquals(fallback.copy(bill=fallback.bill.copy(category="购物/生活用品")),store.get(fallback.id))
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
