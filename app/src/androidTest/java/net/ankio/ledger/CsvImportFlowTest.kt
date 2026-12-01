package net.ankio.ledger

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.os.SystemClock
import android.provider.MediaStore
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.ankio.ledger.core.*
import net.ankio.ledger.data.*
import net.ankio.ledger.ui.MainActivity
import net.ankio.ledger.ui.MintDialog
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** A document result must show preview before writing, then confirm through the real native sheet. */
@RunWith(AndroidJUnit4::class)
class CsvImportFlowTest {
    private fun views(view:View):List<View> = listOf(view)+(if(view is ViewGroup)(0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList())
    @Test fun chosenCsvWaitsForConfirmationAndRepeatedImportShowsDuplicateCount() = verifyImport(false)

    @Test fun chosenKapiWorkbookPreviewsSkipsAndWaitsForConfirmation() = verifyImport(true)

    private fun verifyImport(excel:Boolean) {
        val app=ApplicationProvider.getApplicationContext<LedgerApp>()
        val at=System.currentTimeMillis()/1000*1000
        val workbook=if(excel)KapiXlsxFixture.make() else null
        val original=workbook?.let { LedgerCsvImport.readFile(it.inputStream(),app.cacheDir).records.single() }
            ?: LedgerRecord(capture=Capture(Source.MANUAL,"test","",at),
                bill=ParsedBill(9876,Direction.INCOME,"CSV流程验证","工资",at,null,true,"",true),state=RecordState.POSTED)
        val uri=app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,ContentValues().apply {
            val extension=if(excel) "xlsx" else "csv"
            put(MediaStore.MediaColumns.DISPLAY_NAME,"zhiyu-import-test-${UUID.randomUUID()}.$extension")
            put(MediaStore.MediaColumns.MIME_TYPE,if(excel) KapiXlsxImport.MIME else "text/csv")
        })!!
        try {
            app.contentResolver.openOutputStream(uri)!!.use {
                if(workbook!=null) it.write(workbook) else LedgerCsvExport.write(listOf(original),LedgerCsvExport.Format.GENERAL,it)
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web=WebUiProbe(scenario);web.ready()
                web.run("window.__importMessage='';window.__originalNotify=notify;notify=(message)=>{window.__importMessage=message;window.__originalNotify(message)}")
                fun select():MintDialog {
                    scenario.onActivity { activity -> MainActivity::class.java.getDeclaredMethod("onActivityResult",Int::class.javaPrimitiveType,Int::class.javaPrimitiveType,Intent::class.java)
                        .apply { isAccessible=true }.invoke(activity,MainActivity.CSV_IMPORT_REQUEST,Activity.RESULT_OK,Intent().setData(uri)) }
                    var preview:MintDialog?=null
                    val deadline=SystemClock.elapsedRealtime()+10000
                    while(preview==null && SystemClock.elapsedRealtime()<deadline) {
                        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync {
                            val activity=androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED).filterIsInstance<MainActivity>().singleOrNull()
                            if(activity!=null)preview=MainActivity::class.java.getDeclaredField("csvPreviewSheet").apply { isAccessible=true }.get(activity) as MintDialog?
                        }
                        if(preview==null)SystemClock.sleep(30)
                    }
                    return requireNotNull(preview)
                }
                if(excel) {
                    val cancelled=select()
                    scenario.onActivity {
                        assertTrue(views(cancelled.content).filterIsInstance<TextView>().any { "内部转账与余额调整 1 笔将跳过" in it.text })
                        views(cancelled.content).filterIsInstance<Button>().single { it.text.toString()=="取消" }.performClick()
                    }
                    assertFalse(app.store.all().any { it.uid==original.uid })
                }
                val preview=select()
                assertFalse(app.store.all().any { it.uid==original.uid })
                scenario.onActivity {
                    assertTrue(views(preview.content).filterIsInstance<TextView>().any { "可导入 1 笔" in it.text })
                    views(preview.content).filterIsInstance<Button>().single { it.text.toString()=="确认导入 1 笔" }.performClick()
                }
                web.await("window.__importMessage.startsWith('已导入 1 笔')")
                assertEquals(original.bill.amountCents,app.store.all().single { it.uid==original.uid }.bill.amountCents)
                val repeated=select()
                scenario.onActivity {
                    assertTrue(views(repeated.content).filterIsInstance<TextView>().any { "重复 1 笔" in it.text })
                    assertFalse(views(repeated.content).filterIsInstance<Button>().any { it.text.startsWith("确认导入") })
                    repeated.dismiss()
                }
            }
        } finally {
            app.store.all().filter { it.uid==original.uid }.forEach { app.store.delete(it.id) };app.changed()
            app.contentResolver.delete(uri,null,null)
        }
    }
}
