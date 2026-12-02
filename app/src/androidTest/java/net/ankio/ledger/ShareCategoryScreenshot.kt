package net.ankio.ledger

import android.graphics.Bitmap
import android.net.Uri
import androidx.test.core.app.ActivityScenario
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
import net.ankio.ledger.ui.MainActivity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ShareCategoryScreenshot {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.ledger

    @Test fun captureShareConfirmation() {
        runBlocking {
        val file = File(app.cacheDir, "share-demo-${UUID.randomUUID()}.png")
        val bitmap = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        val before = app.store.all().map { it.uid }.toSet()
        val response = JSONObject().put("is_bill", true).put("amount", "28.50").put("direction", "expense")
            .put("merchant", "晨光咖啡").put("category", "餐饮美食")
            .put("transaction_id", UUID.randomUUID().toString())
            .put("occurred_at", LocalDateTime.now().minusMinutes(2).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")))
            .put("raw_text", "支付成功 支付金额 28.50元 商户 晨光咖啡").put("reliable", true)
        val payload = JSONObject().put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", response.toString()))))
        val importer = ImageImporter(app, OcrClient(app, SyntheticRecognitionBackend { _, _, _, _ -> payload }))
        try {
            importer.start(Uri.fromFile(file), requireReview = true)
            val state = withTimeout(10_000) { importer.state.first { it is ImageImportState.Finished || it is ImageImportState.Failed } }
            assertTrue(state.toString(), state is ImageImportState.Finished)
            val record = (state as ImageImportState.Finished).result as IngestResult.Saved
            assertEquals(RecordState.REVIEW, record.record.state)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.ready()
                web.run("openRecord(${record.record.id},true)")
                web.await("!document.querySelector('#share-provider-field').hidden && document.querySelector('#record-panel').open")
                web.run("document.querySelector('#share-provider').value='alipay';document.querySelector('#share-provider').dispatchEvent(new Event('change'))")
                web.await("document.querySelector('#share-provider').value==='alipay'")
                web.run("document.querySelector('#share-provider-field').scrollIntoView({block:'center'})")
                web.await("(()=>{const e=document.querySelector('#share-provider-field');const r=e.getBoundingClientRect();return r.top>=0&&r.bottom<=innerHeight&&r.width>0})()")
                var previous = ""
                var stableSince = android.os.SystemClock.elapsedRealtime()
                val deadline = stableSince + 8_000
                while (android.os.SystemClock.elapsedRealtime() < deadline) {
                    val current = web.text("(()=>{const e=document.querySelector('#record-panel');const r=e.getBoundingClientRect();return [r.x,r.y,r.width,r.height,document.querySelector('#share-provider-field').getBoundingClientRect().y].join(',')})()")
                    if (current != previous) { previous = current; stableSince = android.os.SystemClock.elapsedRealtime() }
                    if (android.os.SystemClock.elapsedRealtime() - stableSince >= 500) break
                    android.os.SystemClock.sleep(50)
                }
                assertTrue("Record sheet did not settle", android.os.SystemClock.elapsedRealtime() - stableSince >= 500)
                android.os.SystemClock.sleep(250)
                val shot = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()!!
                try { app.openFileOutput("share-confirmation-demo.png", 0).use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) } }
                finally { shot.recycle() }
            }
        } finally {
            importer.cancel()
            app.store.all().filter { it.uid !in before }.forEach { app.store.delete(it.id) }
            app.recognitionSession.invalidate()
            file.delete()
        }
        }
    }
}
