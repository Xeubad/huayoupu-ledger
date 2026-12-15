package net.ankio.ledger

import androidx.test.core.app.ActivityScenario
import net.ankio.ledger.data.LedgerAccount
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

/** 分享和手选均需核对后入账，来源和返回行为独立。 */
@RunWith(AndroidJUnit4::class)
class ShareImportTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.ledger
    private fun response(): JSONObject {
        val transactionId = UUID.randomUUID().toString()
        val merchant = "合成咖啡店-${transactionId.take(8)}"
        val occurredAt = LocalDateTime.now().minusMinutes(2).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
        val json = JSONObject().put("is_bill",true).put("amount","28.50").put("direction","expense")
            .put("merchant",merchant).put("category","餐饮").put("transaction_id",transactionId)
            .put("occurred_at",occurredAt)
            .put("raw_text","支付宝 支付成功 支付金额 28.50元 商户 $merchant 付款时间 $occurredAt 交易号 $transactionId")
            .put("reliable",true)
        return JSONObject().put("choices",JSONArray().put(JSONObject().put("message",JSONObject().put("content",json.toString()))))
    }
    private fun fixture(): File {
        val file = File(app.cacheDir,"share-import-${UUID.randomUUID()}.png")
        val bitmap = Bitmap.createBitmap(100,100,Bitmap.Config.ARGB_8888)
        try { file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) } } finally { bitmap.recycle() }
        return file
    }
    private fun postedUids() = app.store.all().filter { it.state == RecordState.POSTED }.map { it.uid }.toSet()

    @Test fun confirmingSharedExpenseWithoutAccountChoiceUsesDefault() = runBlocking {
        confirmWithDefault(repeatShare = false)
    }

    @Test fun confirmingRepeatedShareUsesOnlyExpenseAccountAndDebitsOnce() = runBlocking {
        confirmWithDefault(repeatShare = true)
    }

    @Test fun reliableManualImageOpensSameReviewAndDebitsOnlyOnce() = runBlocking {
        confirmWithDefault(repeatShare = true, origin = "image")
    }

    private suspend fun confirmWithDefault(repeatShare: Boolean, origin: String = "share") {
        val file = fixture()
        val before = app.store.all().map { it.id }.toSet()
        val postedBefore = postedUids()
        val previousDefault = app.store.defaultAccount()?.uid
        val previousAlipay = app.store.channelDefaultAccounts()["alipay"]
        val fallback = app.store.saveAccount(LedgerAccount(name="合成默认账户",amountCents=10000))
        val alipay = app.store.saveAccount(LedgerAccount(name="合成支付宝默认账户",amountCents=10000))
        val recognition = response()
        val importer = ImageImporter(app,OcrClient(app,SyntheticRecognitionBackend { _,_,_,_ -> recognition }))
        val tasks = mutableListOf<Long>()

        suspend fun share(): IngestResult {
            tasks += requireNotNull(importer.start(Uri.fromFile(file),origin=origin))
            val state = withTimeout(10_000) { importer.state.first { it is ImageImportState.Finished || it is ImageImportState.Failed } }
            assertTrue(state.toString(),state is ImageImportState.Finished)
            return (state as ImageImportState.Finished).result
        }

        try {
            app.store.setDefaultAccount(fallback.uid)
            // 分享识别出的渠道不是自动识别来源，不能改用支付宝专用默认账户。
            app.store.setChannelDefaultAccount("alipay",alipay.uid)
            val pending = (share() as IngestResult.Saved).record
            assertEquals(origin,pending.capture.origin)
            assertEquals(RecordState.REVIEW,pending.state)
            assertTrue(pending.bill.reason,pending.bill.reliable)
            assertNotNull(pending.bill.transactionId)
            val confirmationId = if (repeatShare) {
                // 用可核对的同一交易号触发精确去重，再打开第二次识别定位到的原账单。
                assertEquals(IngestResult.DuplicateSkipped,share())
                requireNotNull(app.tasks.recordId(tasks.last())).also { assertEquals(pending.id,it) }
            } else pending.id
            assertEquals(RecordState.REVIEW,app.store.get(confirmationId)?.state)
            assertEquals(before + pending.id,app.store.all().map { it.id }.toSet())
            assertEquals(postedBefore,postedUids())
            assertEquals(10000L,app.store.getAccount(fallback.id)!!.amountCents)

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.ready()
                if (origin == "image") {
                    web.run("""beginManual();document.getElementById('manual-amount').value='32.50';
                        document.getElementById('manual-note').value='午餐';remember()""")
                    val lunch = web.value("JSON.stringify(LedgerUI.getState().manual)")
                    fun startReview(taskId: Long) {
                        web.run("""manualImport={working:false,interrupted:false};
                            LedgerUI.event('importStatus',{origin:'image',taskId:$taskId,working:true})""")
                    }
                    fun deliver(taskId: Long, result: IngestResult) {
                        scenario.onActivity { it.openManualImage(taskId, confirmationId, result) }
                    }
                    startReview(tasks.last())
                    deliver(tasks.first(), IngestResult.Saved(pending))
                    assertEquals("true", web.value("manualOpen && !recordPanelOpen && manualImport.working"))
                    deliver(tasks.last(), IngestResult.DuplicateSkipped)
                    web.await("recordPanelOpen && document.querySelector('#import-form .primary').disabled")
                    web.run("cancelEditor(true)")
                    web.await("manualOpen && !recordPanelOpen")
                    deliver(tasks.last(), IngestResult.DuplicateSkipped)
                    assertEquals("true", web.value("manualOpen && !recordPanelOpen"))
                    assertEquals(lunch, web.value("JSON.stringify(LedgerUI.getState().manual)"))
                    assertEquals(postedBefore, postedUids())
                    startReview(tasks.first())
                    deliver(tasks.first(), IngestResult.Saved(pending))
                } else web.run("openRecord($confirmationId)")
                assertUntouchedExpenseAccount(web)
                web.run("document.querySelector('#import-form button[type=submit]').click()")
                web.await("!document.querySelector('#record-panel').open")
            }
            val saved = requireNotNull(app.store.get(pending.id))
            assertEquals(RecordState.POSTED,saved.state)
            assertEquals(pending.uid,saved.uid)
            assertEquals(fallback.uid,saved.accountUid)
            assertNull(saved.userProvider)
            if (origin == "image") {
                assertEquals(IngestResult.DuplicateSkipped,share())
                assertEquals(saved.id,app.tasks.recordId(tasks.last()))
                app.store.saveEdited(saved)
            }
            assertEquals(7150L,app.store.getAccount(fallback.id)!!.amountCents)
            assertEquals(10000L,app.store.getAccount(alipay.id)!!.amountCents)
            assertEquals(before + pending.id,app.store.all().map { it.id }.toSet())
            assertEquals(postedBefore + saved.uid,postedUids())
        } finally {
            importer.cancel()
            tasks.forEach(app.tasks::delete)
            app.store.all().filter { it.id !in before && it.capture.origin == origin }.forEach { app.store.delete(it.id) }
            app.store.setChannelDefaultAccount("alipay",previousAlipay)
            app.store.setDefaultAccount(previousDefault)
            app.store.deleteAccount(alipay.id)
            app.store.deleteAccount(fallback.id)
            app.recognitionSession.invalidate(); file.delete()
        }
    }

    private fun assertUntouchedExpenseAccount(web: WebUiProbe) {
        web.await("recordPanelOpen && document.querySelector('#record-account-label').textContent==='支出账户'")
        assertEquals("1",web.value("document.querySelectorAll('#record-account').length"))
        assertEquals("true",web.value("document.querySelector('#share-provider')===null && !Object.prototype.hasOwnProperty.call(readDraft(),'accountUid')"))
        assertEquals("保存时使用默认账户",web.text("document.querySelector('#record-account .record-select-value').textContent"))
    }

    @Test fun sharedImageStaysPendingUntilUserConfirms() = runBlocking {
        val file = fixture(); val before = postedUids()
        val previousDefault = app.store.defaultAccount()?.uid
        val fallback = app.store.saveAccount(LedgerAccount(name="合成默认账户",amountCents=10000))
        val selected = app.store.saveAccount(LedgerAccount(name="合成手选账户",amountCents=10000))
        var recordId: Long? = null
        val recognition = response()
        val importer = ImageImporter(app,OcrClient(app,SyntheticRecognitionBackend { _,_,_,_ -> recognition }))
        var taskId: Long? = null
        try {
            app.store.setDefaultAccount(fallback.uid)
            taskId = requireNotNull(importer.start(Uri.fromFile(file),origin="share"))
            val state = withTimeout(10_000) { importer.state.first { it is ImageImportState.Finished || it is ImageImportState.Failed } }
            assertTrue(state.toString(),state is ImageImportState.Finished)
            val result = (state as ImageImportState.Finished).result as IngestResult.Saved
            recordId = result.record.id
            assertEquals(RecordState.REVIEW,result.record.state)
            assertEquals(before,postedUids())
            assertNotNull(app.store.screenshot(result.record.id))
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.ready()
                web.run("openRecord(${result.record.id},true)")
                assertUntouchedExpenseAccount(web)
                web.run("document.querySelector('#record-account').click()")
                web.run("document.querySelector('[data-account-uid=\"${selected.uid}\"]').click();submitDraft()")
                web.await("!document.querySelector('#record-panel').open")
                val saved = requireNotNull(app.store.get(result.record.id))
                assertEquals(RecordState.POSTED,saved.state)
                assertEquals(selected.uid,saved.accountUid)
                assertEquals(7150L,app.store.getAccount(selected.id)!!.amountCents)
                assertEquals(10000L,app.store.getAccount(fallback.id)!!.amountCents)
                assertNull(saved.userProvider)
                assertEquals("share",saved.capture.origin)
                assertEquals(result.record.bill.category,saved.bill.category)
                assertEquals(before + saved.uid,postedUids())

                web.run("openRecord(${saved.id})")
                web.await("recordPanelOpen && draft.accountUid==='${selected.uid}'")
                web.run("document.querySelector('#record-account').click()")
                web.run("document.querySelector('[data-account-uid=\"\"]').click()")
                assertEquals("true",web.value("readDraft().accountUid===null"))
                web.run("submitDraft()")
                web.await("!document.querySelector('#record-panel').open")
                assertNull(app.store.get(saved.id)!!.accountUid)
                assertEquals(10000L,app.store.getAccount(selected.id)!!.amountCents)
            }
        } finally {
            importer.cancel()
            taskId?.let(app.tasks::delete)
            recordId?.let { app.store.delete(it) }
            app.store.setDefaultAccount(previousDefault)
            app.store.deleteAccount(selected.id)
            app.store.deleteAccount(fallback.id)
            app.recognitionSession.invalidate(); file.delete()
        }
    }
}
