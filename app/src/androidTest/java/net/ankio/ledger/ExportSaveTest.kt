package net.ankio.ledger

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.provider.MediaStore
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.ankio.ledger.core.*
import net.ankio.ledger.data.*
import net.ankio.ledger.ui.MainActivity
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Exercise the Activity's real asynchronous document-result save path, not just the serializers. */
@RunWith(AndroidJUnit4::class)
class ExportSaveTest {
    /** 系统文件选择器是另一个应用，ActivityMonitor 拦不住，改为关闭跳转后直接注入 onActivityResult。 */
    private fun ActivityScenario<MainActivity>.skipDocumentPicker() {
        onActivity { it.skipDocumentPickerForTest=true }
    }

    @Test fun selectedDocumentReceivesBothCsvFormatsAndCompleteZip() {
        val app=ApplicationProvider.getApplicationContext<LedgerApp>()
        val at=System.currentTimeMillis()-70L*86400000
        val record=app.store.saveEdited(LedgerRecord(capture=Capture(Source.MANUAL,"test","",at),
            bill=ParsedBill(12345,Direction.INCOME,"跨月导出验证","工资",at,null,true,"",true),state=RecordState.POSTED))
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web=WebUiProbe(scenario);scenario.skipDocumentPicker();web.ready()
                val rangePreview=JSONObject().put("ok",true).put("mode","range").put("from","2026-01-01").put("through","2026-01-31").put("count",1).put("token","synthetic-cancelled-export")
                web.run("window.__exportMessage='';window.__originalNotify=notify;notify=(message)=>{window.__exportMessage=message;window.__originalNotify(message)}")
                scenario.onActivity { activity ->
                    activity.exportPreparedCsvForTest(rangePreview,listOf(record))
                    MainActivity::class.java.getDeclaredMethod("onActivityResult",Int::class.javaPrimitiveType,Int::class.javaPrimitiveType,Intent::class.java)
                        .apply { isAccessible=true }.invoke(activity,MainActivity.CSV_PREPARED_REQUEST,Activity.RESULT_CANCELED,Intent())
                }
                web.await("document.querySelector('#export-start')!==null")
                assertEquals("range",web.text("document.querySelector('input[name=\\\"export-scope-mode\\\"]:checked').value"))
                assertEquals("2026-01-01",web.text("document.querySelector('#export-from').value"))
                assertEquals("2026-01-31",web.text("document.querySelector('#export-through').value"))
                assertEquals("",web.text("window.__exportMessage"))
                // 真实路径点“选择保存位置”会先关掉 sheet，这里直接注入原生结果，需手动复现。
                web.run("closeSheet(false)")
                val preview=JSONObject().put("ok",true).put("mode","all").put("from","").put("through","").put("count",1).put("token","synthetic-export-token")
                scenario.onActivity { it.exportPreparedCsvForTest(preview,listOf(record)) }
                for(code in listOf(MainActivity.CSV_PREPARED_REQUEST,MainActivity.CSV_QIANJI_REQUEST,MainActivity.EXPORT_REQUEST)) {
                    val zip=code==MainActivity.EXPORT_REQUEST
                    val uri=app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME,"zhiyu-export-test-${UUID.randomUUID()}.${if(zip)"zip" else "csv"}")
                        put(MediaStore.MediaColumns.MIME_TYPE,if(zip)"application/zip" else "text/csv")
                    })!!
                    try {
                        web.run("window.__exportMessage=''")
                        scenario.onActivity { activity ->
                            MainActivity::class.java.getDeclaredMethod("onActivityResult",Int::class.javaPrimitiveType,Int::class.javaPrimitiveType,Intent::class.java)
                                .apply { isAccessible=true }.invoke(activity,code,Activity.RESULT_OK,Intent().setData(uri))
                        }
                        web.await("window.__exportMessage.startsWith('${if(zip)"完整备份已导出" else "已导出 "}')")
                        val bytes=app.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
                        if(zip) LedgerArchive.read(bytes.inputStream(),app.cacheDir).use { prepared ->
                            assertTrue(prepared.backup.records.any { it.uid==record.uid });assertTrue(prepared.recordCount>0)
                        } else {
                            val csv=bytes.toString(Charsets.UTF_8)
                            assertTrue(csv.startsWith("\uFEFF\"时间\""));assertTrue(csv.contains("123.45"));assertTrue(csv.contains("跨月导出验证"))
                            assertEquals(code==MainActivity.CSV_QIANJI_REQUEST,csv.lineSequence().first().contains("二级分类"))
                            assertTrue(csv.contains("收入"))
                        }
                        // 导出完成提示先于“文件处理中”sheet 关闭，等待关闭完成再断言。
                        web.await("!document.querySelector('#sheet').open")
                    } finally { app.contentResolver.delete(uri,null,null) }
                }
            }
        } finally { app.store.delete(record.id);app.changed() }
    }

    @Test fun rangePreviewCountMatchesCsvRowsIncludingFullRefundAndExcludingReview() {
        val app=ApplicationProvider.getApplicationContext<LedgerApp>()
        val date=java.time.LocalDate.now().plusYears(5)
        val at=date.atTime(12,0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        fun synthetic(name:String,state:RecordState,amount:Long,refund:RefundInfo?=null)=LedgerRecord(
            capture=Capture(Source.MANUAL,"synthetic","",at),
            bill=ParsedBill(amount,Direction.EXPENSE,name,"餐饮",at,null,true,"",true,refund),state=state)
        val inserted=mutableListOf<LedgerRecord>()
        val uri=app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME,"synthetic-range-${UUID.randomUUID()}.csv")
            put(MediaStore.MediaColumns.MIME_TYPE,"text/csv")
        })!!
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web=WebUiProbe(scenario);scenario.skipDocumentPicker();web.ready()
                val posted=synthetic("合成普通支出",RecordState.POSTED,1234)
                val review=synthetic("不应导出的待确认",RecordState.REVIEW,500)
                val fullRefund=synthetic("合成全额退款",RecordState.POSTED,0,RefundInfo("wechat",1000,1000))
                scenario.onActivity {
                    inserted+=app.store.saveEdited(posted)
                    // 用备份合并构造已完成的退款，避免把本测试绑定到退款确认流程。
                    assertEquals(2,app.store.merge(listOf(review,fullRefund)))
                    inserted+=app.store.posted(at,at+1).single { it.uid==fullRefund.uid }
                    inserted+=app.store.all().single { it.uid==review.uid }
                    assertEquals(0L,inserted[1].bill.amountCents)
                    assertEquals(RecordState.REVIEW,inserted[2].state)
                    app.changed()
                }
                web.run("refresh();window.__exportMessage='';window.__originalNotify=notify;notify=(message)=>{window.__exportMessage=message;window.__originalNotify(message)};LedgerNative.prepareCsvExport('range',${JSONObject.quote(date.toString())},${JSONObject.quote(date.toString())})")
                web.await("document.querySelector('#export-preview-save')!==null")
                assertTrue(web.text("document.querySelector('#sheet-content').textContent").contains("账单数量：2 笔"))
                web.run("document.querySelector('#export-preview-save').click()")
                scenario.onActivity { activity ->
                    // 预览按钮走正常保存入口，这里只替代系统选择器返回的结果。
                    MainActivity::class.java.getDeclaredMethod("onActivityResult",Int::class.javaPrimitiveType,Int::class.javaPrimitiveType,Intent::class.java)
                        .apply { isAccessible=true }.invoke(activity,MainActivity.CSV_PREPARED_REQUEST,Activity.RESULT_OK,Intent().setData(uri))
                }
                web.await("window.__exportMessage.startsWith('已导出 ')")
                val csv=app.contentResolver.openInputStream(uri)!!.use { it.readBytes().toString(Charsets.UTF_8) }
                assertEquals(3,csv.removePrefix("﻿").split("\r\n").count { it.isNotEmpty() })
                assertTrue(csv.contains("\"0.00\""))
                assertFalse(csv.contains("不应导出的待确认"))
            }
        } finally {
            app.contentResolver.delete(uri,null,null)
            inserted.forEach { app.store.delete(it.id) }
            app.changed()
        }
    }
}
