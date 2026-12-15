package net.ankio.ledger

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import net.ankio.ledger.core.Capture
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.ParsedBill
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.core.Source
import net.ankio.ledger.data.IngestResult
import net.ankio.ledger.data.LedgerStore
import net.ankio.ledger.data.MerchantNames
import net.ankio.ledger.data.MerchantProfile
import net.ankio.ledger.data.MerchantProfiles
import net.ankio.ledger.ocr.CategoryMemory
import net.ankio.ledger.ocr.OcrClient
import net.ankio.ledger.ocr.RecognitionBackend
import net.ankio.ledger.ocr.RecognitionResult
import net.ankio.ledger.ocr.VisionAiClient
import net.ankio.ledger.ocr.VisionAiTransport
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class BrandRecognitionPostingTest {
    @Test
    fun unlinkBetweenRecognitionAndPostingDoesNotTrainBranch() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = LedgerStore(context, "synthetic-brand-${UUID.randomUUID()}.db")
        try {
            val side = Direction.EXPENSE
            val brandName = "合成咖啡店"
            val branchName = "合成咖啡店东店"
            val brand = requireNotNull(MerchantNames.key(brandName))
            val branch = requireNotNull(MerchantNames.key(branchName))
            MerchantProfiles.upsert(store.writableDatabase, MerchantProfile(brand, side, brandName, "餐饮"))
            val originalBranch = MerchantProfile(branch, side, branchName, "购物", source = MerchantProfiles.SOURCE_AUTO)
            MerchantProfiles.upsert(store.writableDatabase, originalBranch)
            fun manage(action: String, key: String = branch, path: String = "") = store.knowledge.action(JSONObject()
                .put("action", action).put("key", key).put("brandKey", brand).put("path", path)
                .put("direction", side.name).put("confirmed", true).put("opId", UUID.randomUUID().toString())
                .put("expectedRev", store.knowledge.snapshot().first)).getJSONObject("data")
            manage("SET", brand, "餐饮")
            assertEquals("餐饮", manage("LINK").getString("path"))

            suspend fun recognize(amount: Long): ParsedBill {
                val bill = ParsedBill(amount, side, branchName, "购物", 1783000000000L, null, true, "")
                val client = OcrClient(
                    backend = RecognitionBackend { _, _, _, _, _, _ -> RecognitionResult("合成付款", bill) },
                    vision = VisionAiClient(VisionAiTransport { _, _, _ -> error("合成识别应留在本地") }),
                    consentSnapshot = { error("合成识别无需读取授权") },
                    categoryMemory = CategoryMemory { name, direction ->
                        val key = requireNotNull(MerchantNames.key(name))
                        CategoryMemory.Suggestion(store.merchantCategory(key, direction), emptyMap(),
                            store.categoryNames(direction), manual = store.merchantPreference(key, direction),
                            brand = store.resolveAlias(key, direction)?.preference(key, direction))
                    })
                val recognized = requireNotNull(client.recognizePrepared(byteArrayOf(1), expenseOnly = true).bill)
                assertEquals("餐饮", recognized.category)
                return recognized
            }
            fun post(bill: ParsedBill) = (store.ingest(Capture(Source.OCR, "shake", "合成付款", bill.occurredAt),
                bill) as IngestResult.Saved).record

            val beforeUnlink = recognize(1200L)
            val beforeManualChoice = recognize(2800L)
            assertEquals("购物", manage("UNLINK").getString("path"))

            val posted = post(beforeUnlink)
            assertEquals(RecordState.POSTED, posted.state)
            assertEquals("餐饮", posted.bill.category)
            assertEquals("购物", store.merchantCategory(branch, side))
            assertEquals(emptyMap<String, Int>(), store.categoryHistory(branchName, side))
            // 留空使门店符合重建条件，验证品牌账单仍不会成为重建证据。
            MerchantProfiles.upsert(store.writableDatabase, originalBranch.copy(category = ""))
            assertEquals(0, store.rebuildMerchantProfiles())
            assertEquals(null, store.merchantCategory(branch, side))

            manage("SET", branch, "交通")
            assertEquals("交通", post(beforeManualChoice).bill.category)
            assertEquals(mapOf("交通" to 1), store.categoryHistory(branchName, side))
        } finally {
            store.close()
        }
    }
}
