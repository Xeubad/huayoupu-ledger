package net.ankio.ledger.assistant

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.awaitCancellation
import net.ankio.ledger.LedgerApp
import net.ankio.ledger.WebUiProbe
import net.ankio.ledger.core.Capture
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.ParsedBill
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.core.Source
import net.ankio.ledger.data.LedgerRecord
import net.ankio.ledger.ui.MainActivity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class AssistantReportUiTest {
    @Test
    fun reportOpensExactCategoryAndAllRecordsInWebView() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as LedgerApp
        val assistant = app.assistant
        val vision = app.visionSettings
        val priorVision = vision.config()
        val priorAssistant = assistant.settings.config()
        val priorTransport = assistant.transport
        val wroteSyntheticKey = !priorVision.hasApiKey
        val ids = mutableListOf<Long>()
        val sessionId = assistant.sessions.create().getString("id")
        val month = LocalDate.now().withDayOfMonth(1)
        val tag = "助手验收${System.nanoTime().toString().takeLast(8)}"
        val requests = mutableListOf<JSONObject>()
        val toolArgs = JSONObject().put("period", "this_month").put("baseline", "recent_three_months")
            .put("tags", JSONArray().put(tag)).toString()

        fun seed(date: LocalDate, amount: Long, category: String, merchant: String) {
            val at = date.atTime(1, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            val record = LedgerRecord(
                capture = Capture(Source.MANUAL, "report-ui-test", "", at),
                bill = ParsedBill(amount, Direction.EXPENSE, merchant, category, at, null, true, "", true),
                state = RecordState.POSTED,
                tags = listOf(tag),
            )
            ids += app.store.saveEdited(record).id
        }
        fun shot(web: WebUiProbe, name: String, sheetOpen: Boolean = false) {
            if (InstrumentationRegistry.getArguments().getString("reportScreenshots") != "true") return
            // 账单节点先于弹层动画就绪，等变形结束再抓屏才能看到完整内容。
            web.await("document.getElementById('sheet').open === $sheetOpen && " +
                "!document.querySelector('#sheet.fluid-pending, #sheet.fluid-active') && " +
                "!document.querySelector('.asst-turn')?.getAnimations().some(a => a.playState === 'running')")
            web.run("window.reportPainted=false;requestAnimationFrame(()=>requestAnimationFrame(()=>window.reportPainted=true))")
            web.await("window.reportPainted")
            // uiAutomation.takeScreenshot 会漏掉 WebView 的独立合成层（弹层标题整块缺失），
            // 改走 SurfaceFlinger 的 screencap 取真实合成画面。
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .executeShellCommand("screencap -p").use { pfd ->
                    app.openFileOutput("$name.png", 0).use { out ->
                        java.io.FileInputStream(pfd.fileDescriptor).copyTo(out)
                    }
                }
        }

        try {
            for (offset in 1L..3L) seed(month.minusMonths(offset), 12000, "餐饮", "合成历史账单")
            seed(month, 48500, "餐饮/外卖", "合成餐厅")
            seed(month, 16300, "购物", "合成商店")
            seed(month, 6200, "交通", "合成交通")
            seed(month.minusMonths(1), 9500, "交通", "合成上月交通")
            // 使用可控传输，任何请求都不会离开模拟器。
            assistant.transport = object : AssistantTransport {
                override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                    requests += JSONObject(body.toString())
                    val message = if (requests.size == 1) JSONObject().put("tool_calls", JSONArray().put(
                        JSONObject().put("id", "report-test").put("function", JSONObject()
                            .put("name", "ledger_compare").put("arguments", toolArgs)),
                    )) else JSONObject().put("content", "模型占位文字")
                    return JSONObject().put("choices", JSONArray().put(JSONObject().put("message", message)))
                }
            }
            val url = "https://assistant.example.invalid/v1"
            vision.save(false, false, "custom", url, "vision-test", 0,
                if (wroteSyntheticKey) "synthetic-test-key" else null)
            assistant.settings.save(true, true, "assistant-test", url)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.await("window.LedgerUI && document.readyState === 'complete' && document.querySelector('#month h1')", 45_000)
                web.run("go('assistant')")
                web.await("!document.getElementById('asst-question').disabled")
                // 走用户的输入和发送入口，让报告经过正常的保存与轮询链路。
                web.run("document.getElementById('asst-question').value='这个月花多了吗';document.getElementById('asst-send').click()")
                web.await("document.querySelector('.asst-report') && !document.getElementById('asst-question').disabled", 20_000)
                assertEquals("¥710.00", web.text("document.querySelector('.asst-report-total strong').textContent"))
                assertFalse(web.text("document.querySelector('.asst-report').textContent").contains("超预算"))
                assertEquals("3", web.value("document.querySelectorAll('.asst-report-row').length"))
                web.run("document.getElementById('asst-log').scrollTop=0")
                shot(web, "assistant-report")
                web.run("document.querySelector('.asst-report-row').click()")
                web.await("document.querySelectorAll('[data-category-record]').length===1")
                assertEquals("合成餐厅", web.text("document.querySelector('[data-category-record] b').textContent"))
                assertEquals(true, web.text("document.querySelector('[data-category-record] strong').textContent").contains("485"))
                shot(web, "assistant-report-category", sheetOpen = true)
                web.run("document.querySelector('[data-category-record]').click()")
                web.await("recordPanelOpen")
                web.run("cancelEditor()")
                web.await("!recordPanelOpen && document.querySelectorAll('[data-category-record]').length===1")
                // 旧报告继续保留快照；再次打开明细时汇总应按现时账本重查。
                seed(month, 2000, "餐饮/外卖", "后补合成账单")
                web.run("closeSheet(false);document.querySelector('.asst-report-open').click()")
                web.await("document.querySelectorAll('[data-category-record]').length===4")
                val summaryText = web.text("document.querySelector('.sheet-copy').textContent")
                assertTrue(summaryText, summaryText.contains("4 笔 · ¥ 730"))
                val headingVisible = web.value("(() => { const e=document.querySelector('#sheet-title'); const r=e.getBoundingClientRect(); return r.height>0 && r.top>=0 && r.bottom<=innerHeight && getComputedStyle(e).visibility==='visible' })()")
                val headingMetrics = web.text("""(() => { const e=document.querySelector('#sheet-title'); const r=e.getBoundingClientRect(); return JSON.stringify({rect:[r.x,r.y,r.width,r.height],visibility:getComputedStyle(e).visibility,display:getComputedStyle(e).display,open:document.querySelector('#sheet').open,classes:document.querySelector('#sheet').className}) })()""")
                assertTrue("heading=$headingMetrics", headingVisible == "true")
                val closeVisible = web.value("""(() => { const e=document.querySelector('#sheet .sheet-heading button[aria-label="关闭"]'); const r=e.getBoundingClientRect(); return r.width>0 && r.height>0 && r.top>=0 && r.bottom<=innerHeight && getComputedStyle(e).visibility==='visible' })()""")
                val closeMetrics = web.text("""(() => { const e=document.querySelector('#sheet .sheet-heading button[aria-label="关闭"]'); const r=e.getBoundingClientRect(); return JSON.stringify({rect:[r.x,r.y,r.width,r.height],visibility:getComputedStyle(e).visibility,display:getComputedStyle(e).display,open:document.querySelector('#sheet').open,classes:document.querySelector('#sheet').className}) })()""")
                assertTrue("close=$closeMetrics", closeVisible == "true")
                shot(web, "assistant-report-all", sheetOpen = true)
                web.run("""document.querySelector('#sheet .sheet-heading button[aria-label="关闭"]').click()""")
                web.await("!document.getElementById('sheet').open")
                assertEquals(2, requests.size)
                assertFalse(requests.last().toString().contains("合成餐厅"))
                assertFalse(requests.last().toString().contains("48500"))

                // 让下一轮停在传输层，确认点击停止会取消请求并保留刚完成的报告。
                val entered = CountDownLatch(1)
                val cancelled = CountDownLatch(1)
                assistant.transport = object : AssistantTransport {
                    override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                        entered.countDown()
                        try {
                            awaitCancellation()
                        } finally {
                            cancelled.countDown()
                        }
                    }
                }
                web.run("closeSheet(false);document.getElementById('asst-question').value='再查一次';document.getElementById('asst-send').click()")
                assertTrue("第二轮应进入可控传输", entered.await(10, TimeUnit.SECONDS))
                web.run("document.getElementById('asst-stop').click()")
                assertTrue("停止应取消传输", cancelled.await(10, TimeUnit.SECONDS))
                web.await("!document.getElementById('asst-question').disabled && " +
                    "document.getElementById('asst-log').textContent.includes('本轮已停止')")
                assertEquals("¥710.00", web.text("document.querySelector('.asst-report-total strong').textContent"))
            }
        } finally {
            assistant.cancel()
            assistant.transport = priorTransport
            assistant.sessions.delete(sessionId)
            ids.forEach(app.store::delete)
            vision.save(priorVision.enabled, priorVision.consent, priorVision.provider, priorVision.baseUrl,
                priorVision.model, priorVision.retries, null)
            if (wroteSyntheticKey) vision.clearApiKey()
            assistant.settings.save(priorAssistant.enabled, priorAssistant.chatConsent, priorAssistant.model,
                priorAssistant.consentBaseUrl)
            app.changed()
        }
    }

    /** 差额不足一分时页面必须显示涨跌，不能因为取整为 0 就写「持平」。 */
    @Test
    fun subCentDropIsShownAsDecreaseInsteadOfFlat() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as LedgerApp
        val assistant = app.assistant
        val vision = app.visionSettings
        val priorVision = vision.config()
        val priorAssistant = assistant.settings.config()
        val priorTransport = assistant.transport
        val wroteSyntheticKey = !priorVision.hasApiKey
        val ids = mutableListOf<Long>()
        val sessionId = assistant.sessions.create().getString("id")
        val month = LocalDate.now().withDayOfMonth(1)
        val tag = "微额验收${System.nanoTime().toString().takeLast(8)}"
        val toolArgs = JSONObject().put("period", "this_month").put("baseline", "recent_three_months")
            .put("tags", JSONArray().put(tag)).toString()

        fun seed(date: LocalDate, amount: Long) {
            val at = date.atTime(1, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            ids += app.store.saveEdited(
                LedgerRecord(
                    capture = Capture(Source.MANUAL, "report-ui-test", "", at),
                    bill = ParsedBill(amount, Direction.EXPENSE, "微额商户", "餐饮", at, null, true, "", true),
                    state = RecordState.POSTED,
                    tags = listOf(tag),
                )
            ).id
        }

        try {
            // 前三个月合计 4 分，本期 1 分：月均 1.33 分，差额取整为 0，但实际下降 25%。
            for ((offset, amount) in listOf(3L to 1L, 2L to 1L, 1L to 2L)) seed(month.minusMonths(offset).plusDays(1), amount)
            seed(month, 1)
            assistant.transport = object : AssistantTransport {
                override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                    val message = JSONObject().put("tool_calls", JSONArray().put(
                        JSONObject().put("id", "sub-cent").put("function", JSONObject()
                            .put("name", "ledger_compare").put("arguments", toolArgs)),
                    ))
                    return JSONObject().put("choices", JSONArray().put(JSONObject().put("message", message)))
                }
            }
            val url = "https://assistant.example.invalid/v1"
            vision.save(false, false, "custom", url, "vision-test", 0,
                if (wroteSyntheticKey) "synthetic-test-key" else null)
            assistant.settings.save(true, true, "assistant-test", url)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.await("window.LedgerUI && document.readyState === 'complete' && document.querySelector('#month h1')", 45_000)
                web.run("go('assistant')")
                web.await("!document.getElementById('asst-question').disabled")
                web.run("document.getElementById('asst-question').value='这个月花多了吗';document.getElementById('asst-send').click()")
                web.await("document.querySelector('.asst-report') && !document.getElementById('asst-question').disabled", 20_000)
                val compare = web.text("document.querySelector('.asst-report-compare').textContent")
                assertTrue(compare, compare.contains("减少"))
                assertFalse(compare, compare.contains("持平"))
                assertTrue(compare, compare.contains("25.0%"))
            }
        } finally {
            assistant.cancel()
            assistant.transport = priorTransport
            assistant.sessions.delete(sessionId)
            ids.forEach(app.store::delete)
            vision.save(priorVision.enabled, priorVision.consent, priorVision.provider, priorVision.baseUrl,
                priorVision.model, priorVision.retries, null)
            if (wroteSyntheticKey) vision.clearApiKey()
            assistant.settings.save(priorAssistant.enabled, priorAssistant.chatConsent, priorAssistant.model,
                priorAssistant.consentBaseUrl)
            app.changed()
        }
    }
}
