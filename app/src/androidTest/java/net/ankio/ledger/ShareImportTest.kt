package net.ankio.ledger

import androidx.test.core.app.ActivityScenario
import net.ankio.ledger.data.LedgerBackup
import net.ankio.ledger.ui.MainActivity
import android.graphics.Bitmap
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.ankio.ledger.capture.ImageImportState
import net.ankio.ledger.capture.ImageImporter
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.data.IngestResult
import net.ankio.ledger.ledger
import net.ankio.ledger.ocr.OcrClient
import net.ankio.ledger.ocr.SyntheticRecognitionBackend
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

/** 分享进来的图片必须经用户确认才入账，与手动导入的「可靠即入账」不同。 */
@RunWith(AndroidJUnit4::class)
class ShareImportTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.ledger
    private fun response(): JSONObject {
        val json = JSONObject().put("is_bill",true).put("amount","28.50").put("direction","expense")
            .put("merchant","合成咖啡店").put("category","餐饮").put("transaction_id",UUID.randomUUID().toString())
            .put("occurred_at", LocalDateTime.now().minusMinutes(2).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")))
            .put("raw_text","支付成功 支付金额 28.50元 商户 合成咖啡店").put("reliable",true)
        return JSONObject().put("choices",JSONArray().put(JSONObject().put("message",JSONObject().put("content",json.toString()))))
    }
    private fun fixture(): File {
        val file = File(app.cacheDir,"share-import-${UUID.randomUUID()}.png")
        val bitmap = Bitmap.createBitmap(100,100,Bitmap.Config.ARGB_8888)
        try { file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) } } finally { bitmap.recycle() }
        return file
    }
    private fun postedUids() = app.store.all().filter { it.state == RecordState.POSTED }.map { it.uid }.toSet()

    @Test fun sharedImageStaysPendingUntilUserConfirms() = runBlocking {
        val file = fixture(); val before = postedUids()
        val importer = ImageImporter(app,OcrClient(app,SyntheticRecognitionBackend { _,_,_,_ -> response() }))
        try {
            importer.start(Uri.fromFile(file),requireReview=true)
            val state = withTimeout(10_000) { importer.state.first { it is ImageImportState.Finished || it is ImageImportState.Failed } }
            assertTrue(state.toString(),state is ImageImportState.Finished)
            val result = (state as ImageImportState.Finished).result as IngestResult.Saved
            // 分享来源一律待确认：记录已生成，但不进入已入账集合
            assertEquals(RecordState.REVIEW,result.record.state)
            assertEquals(before,postedUids())
            // 图片留在本机识别记录，便于回看
            assertNotNull(app.store.screenshot(result.record.id))
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web=WebUiProbe(scenario);web.ready();web.run("openRecord(${result.record.id},true)")
                web.await("!document.querySelector('#share-provider-field').hidden")
                web.run("const choice=document.querySelector('#share-provider');choice.value='alipay';choice.dispatchEvent(new Event('change'));submitDraft()")
                web.await("!document.querySelector('#record-panel').open")
            }
            val saved=requireNotNull(app.store.get(result.record.id))
            assertEquals(RecordState.POSTED,saved.state)
            assertEquals("alipay",saved.userProvider)
            assertEquals("share",saved.capture.origin)
            assertEquals(result.record.bill.category,saved.bill.category)
            val backup=LedgerBackup.encode(listOf(saved),app.channels,app.store.accounts())
            assertEquals("alipay",LedgerBackup.decode(backup.byteInputStream()).records.single().userProvider)
            assertEquals(before.size + 1,postedUids().size)
        } finally {
            importer.cancel(); app.store.all().filter { it.uid !in before && it.bill.amountCents==2850L }.forEach { app.store.delete(it.id) }
            app.recognitionSession.invalidate(); file.delete()
        }
    }
}
