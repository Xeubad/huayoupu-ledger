package net.ankio.ledger

import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.os.ParcelFileDescriptor
import android.webkit.WebView
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

import net.ankio.ledger.core.Capture
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.ParsedBill
import net.ankio.ledger.core.PaymentApps
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.core.RefundInfo
import net.ankio.ledger.core.Source
import net.ankio.ledger.data.IngestResult
import net.ankio.ledger.data.LedgerRecord
import net.ankio.ledger.ui.MainActivity
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class StatisticsPeriodUiTest {
    private val app get() = ApplicationProvider.getApplicationContext<LedgerApp>()

    private fun capture(name: String, scenario: ActivityScenario<MainActivity>, ui: WebUiProbe) {
        if (InstrumentationRegistry.getArguments().getString("statisticsEvidence") != "true") return
        val instrument = InstrumentationRegistry.getInstrumentation()
        ui.run("document.querySelector('#stats-trend').scrollIntoView({block:'center',behavior:'instant'})")
        // 大字号可能把趋势推到首屏外，截图要确保实际取到柱形。
        ui.await("(() => { const bar=document.querySelector('#stats-trend .stats-bar-mark.stats-negative-mark')?.getBoundingClientRect(); return bar && bar.top>=0 && bar.bottom<=innerHeight })()")
        awaitWebViewPaint(scenario)
        val file = File(app.filesDir, "statistics-$name.png")
        ParcelFileDescriptor.AutoCloseInputStream(instrument.uiAutomation.executeShellCommand("screencap -p")).use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
        }
    }


    private fun WebUiProbe.showBarTrend() {
        showStatisticsTab("trend")
        clickStatistics("#stats-chart-modes [data-chart-mode=bar]")
    }

    private fun expense(date: String, amount: Long, state: RecordState = RecordState.POSTED,
                        hour: Int = 12, minute: Int = 0, direction: Direction = Direction.EXPENSE,
                        reimbursement: Boolean = false, category: String = "餐饮"): Long {
        val time = LocalDate.parse(date).atTime(hour, minute).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val fixture = LedgerRecord(
            capture = Capture(Source.MANUAL, "stats-test", UUID.randomUUID().toString(), time),
            bill = ParsedBill(amount, direction, "统计测试$date", category, time, null, true, "", true),
            state = state,
            requiresReimbursement = reimbursement,
        )
        // 合并夹具保留待确认状态，手动保存会直接入账。
        if (state == RecordState.POSTED) return app.store.saveEdited(fixture).id
        check(app.store.merge(listOf(fixture)) == 1)
        return app.store.all().single { it.uid == fixture.uid }.id
    }

    @Test fun currentMonthComparesOnlyDaysThatExistInBothMonths() {
        val ids = listOf(expense("2009-02-28", 2000), expense("2009-03-28", 3000), expense("2009-03-29", 4500, category = "交通"))
        try {
            app.changed()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val ui = WebUiProbe(scenario)
                ui.ready()
                ui.run("Date.now=()=>new Date(2009,2,30,12).getTime()")
                ui.openStatistics()
                ui.pickStatisticsPeriod("month", "2009-03-30", expectedRange = "2009-03-01 至 2009-03-30")
                ui.awaitStatistics("overview", "#analysis-total", "¥ 75")
                assertEquals("¥ 75", ui.text("document.querySelector('#analysis-total').textContent.trim()"))
                assertEquals("较上月增加 50%", ui.text("document.querySelector('#stats-change').textContent.trim()"))
                assertEquals("2009-03-01 至 2009-03-28 对比 2009-02-01 至 2009-02-28", ui.text("document.querySelector('#stats-compare-range').textContent.trim()"))
                ui.showStatisticsTab("structure")
                assertEquals("交通 60%,餐饮 40%", ui.text("Array.from(document.querySelectorAll('#donut-labels text'), e=>e.textContent).sort().join(',')"))
                assertEquals("2", ui.value("document.querySelectorAll('#donut-labels polyline').length"))
                assertEquals("true", ui.text("document.querySelector('#donut-labels').getAttribute('aria-hidden')"))
            }
        } finally {
            ids.forEach(app.store::delete)
            app.changed()
        }
    }

    @Test fun reimbursementFilterAppliesToBothPeriodsAndDrilldown() {
        val required = expense("2011-09-15", 8000, reimbursement = true)
        val ordinary = expense("2011-09-15", 2900)
        val priorRequired = expense("2011-08-21", 4000, reimbursement = true)
        val priorOrdinary = expense("2011-08-21", 7800)
        val review = expense("2011-09-15", 6300, state = RecordState.REVIEW, reimbursement = true)
        val deleted = expense("2011-09-15", 8900, reimbursement = true)
        try {
            app.store.softDelete(deleted)
            app.changed()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val ui = WebUiProbe(scenario)
                ui.ready()
                ui.openStatistics()
                ui.pickStatisticsPeriod("month", "2011-09-15", expectedRange = "2011-09-01 至 2011-09-30")
                ui.awaitStatistics("overview", "#analysis-total", "¥ 109")
                ui.chooseStatisticsReimbursement("required")
                ui.awaitStatistics("overview", "#analysis-total", "¥ 80")
                assertEquals("¥ 80", ui.text("document.querySelector('#analysis-total').textContent"))
                ui.awaitStatistics("overview", "#stats-change", "较上月增加 100%")
                ui.showStatisticsTab("structure")
                ui.awaitStatistics("structure", "#stats-count", "共 1 笔")
                ui.clickStatistics("#stats-analyze")
                assertEquals(app.store.statisticsRevision(app.revision.value).token, ui.text("AssistantScreen.statisticsContext().revision"))
                assertEquals("8000", ui.value("AssistantScreen.statisticsContext().range.amountCents"))
                assertEquals("4000", ui.value("AssistantScreen.statisticsContext().comparison.previous.amountCents"))
                for ((source, id) in listOf("range" to required, "previous" to priorRequired)) {
                    ui.clickStatistics("[data-statistics-source=$source]")
                    ui.awaitStatisticsDetails(id.toString())
                    ui.run("LedgerUI.back()")
                    ui.awaitStatisticsSheetClosed()
                }
                ui.clickStatistics("#ranking [data-ranking-category=餐饮]")
                ui.awaitStatisticsDetails(required.toString())
            }
        } finally {
            listOf(required, ordinary, priorRequired, priorOrdinary, review, deleted).forEach(app.store::delete)
            app.changed()
        }
    }

    @Test fun comparisonDistinguishesAFullRefundFromNoBills() {
        val current = expense("2012-10-12", 8000)
        val ids = mutableListOf(current)
        try {
            app.changed()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val ui = WebUiProbe(scenario)
                ui.ready()
                ui.openStatistics()
                ui.pickStatisticsPeriod("month", "2012-10-12", expectedRange = "2012-10-01 至 2012-10-31")
                ui.awaitStatistics("overview", "#analysis-total", "¥ 80")
                ui.awaitStatistics("overview", "#stats-change", "上期暂无账单")
                assertEquals("2012-10-01 至 2012-10-31 对比 2012-09-01 至 2012-09-30", ui.text("document.querySelector('#stats-compare-range').textContent"))

                // 通过退款入账路径更新原支出，保留真实的零金额账单用于对比。
                val at = LocalDate.of(2012, 9, 12).atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                val capture = Capture(Source.OCR, "shake:${PaymentApps.WECHAT}", "合成付款详情", at)
                val payment = ParsedBill(10000, Direction.EXPENSE, "合成退款商户", "餐饮", at, UUID.randomUUID().toString(), true, "", true)
                val original = app.store.ingest(capture, payment) as IngestResult.Saved
                ids += original.record.id
                val refund = app.store.ingest(
                    capture.copy(text = "合成全额退款详情", receivedAt = at + 60_000),
                    payment.copy(amountCents = 0, refund = RefundInfo("wechat", 10000, 10000)),
                ) as IngestResult.Saved
                if (refund.record.id != original.record.id) ids += refund.record.id
                assertEquals(original.record.id, refund.record.id)
                app.changed()
                ui.awaitStatistics("overview", "#stats-change", "较上月增加 ¥ 80")
                ui.clickStatistics("#stats-prev")
                ui.awaitStatistics("overview", "#analysis-total", "¥ 0")
                assertEquals("2012-09-01 至 2012-09-30", ui.text("document.querySelector('#stats-range').title"))
                ui.showStatisticsTab("structure")
                ui.awaitStatistics("structure", "#stats-count", "共 1 笔")
                ui.clickStatistics("#stats-prev")
                ui.await("document.querySelector('#stats-page-status').getClientRects().length > 0 && document.querySelector('#stats-page-status').textContent==='本期暂无账单' && document.querySelector('#stats-range').title==='2012-08-01 至 2012-08-31'")
                ui.await("document.querySelector('#stats-structure').hidden")
            }
        } finally {
            ids.forEach(app.store::delete)
            app.changed()
        }
    }

    @Test fun annualStatisticsGroupsByMonthWithoutChangingTheLedgerMonth() {
        val january = expense("2014-01-08", 2000)
        val december = expense("2014-12-25", 3500)
        val nextYear = expense("2015-01-01", 7700)
        try {
            app.changed()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val ui = WebUiProbe(scenario)
                ui.ready()
                ui.run("""
                    document.querySelector('#month').click();
                    document.querySelector('#month-picker').value='2014-04';
                    document.querySelector('#month-apply').click();
                """.trimIndent())
                ui.await("!document.querySelector('#sheet').open && !sheetClosing && document.querySelector('#month h1').textContent==='2014年4月'")
                ui.openStatistics()
                ui.pickStatisticsPeriod("year", "2014-12-25", expectedRange = "2014-01-01 至 2014-12-31")
                ui.awaitStatistics("overview", "#analysis-total", "¥ 55")
                assertEquals("¥ 55", ui.text("document.querySelector('#analysis-total').textContent"))
                ui.showBarTrend()
                ui.clickStatistics("#stats-trend [data-trend-type=expense]")
                assertEquals("12", ui.value("document.querySelectorAll('#stats-trend [data-bucket]').length"))
                ui.run("document.querySelector('#stats [aria-label=首页]').click()")
                ui.await("document.querySelector('#ledger').classList.contains('mobile-active')")
                assertEquals("2014年4月", ui.text("document.querySelector('#month h1').textContent"))
            }
        } finally {
            listOf(january, december, nextYear).forEach(app.store::delete)
            app.changed()
        }
    }

    @Test fun trendDetailsRetryAndPageInOrderWhenBillsShareATimestamp() {
        // 同一时间的账单必须按 ID 续页，否则到第二页会重复或漏单。
        val ids = mutableListOf<Long>()
        try {
            repeat(201) { ids += expense("2013-06-12", 100) }
            app.changed()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val ui = WebUiProbe(scenario)
                ui.ready()
                ui.openStatistics()
                ui.pickStatisticsPeriod("custom", "2013-06-12", expectedRange = "2013-06-12")
                ui.awaitStatistics("overview", "#analysis-total", "¥ 201")
                ui.showBarTrend()
                ui.clickStatistics("#stats-trend [data-trend-type=expense]")
                ui.clickStatistics("#stats-trend [data-bucket=\"2013-06-12\"]")
                val firstPage = ids.asReversed().take(200).joinToString(",")
                ui.awaitStatisticsDetails(firstPage)
                val renderedIds = statisticsDetailIds
                // 模拟下一页原生结果无法读取，重试仍用真实查询和原来的分页位置。
                ui.run("""
                    const parse = JSON.parse;
                    const lastId = ${ids.first()};
                    JSON.parse = (...args) => {
                        const result = parse(...args);
                        if(result.ok && result.records?.[0]?.id === lastId) throw Error('模拟明细读取失败');
                        return result;
                    };
                    try { document.querySelector('#category-more').click(); }
                    finally { JSON.parse = parse; }
                """.trimIndent())
                assertEquals("明细读取失败，重试", ui.text("document.querySelector('#category-more').textContent"))
                assertEquals(ids.asReversed().take(200).joinToString(","), ui.text(renderedIds))
                ui.clickStatistics("#category-more")
                ui.awaitStatisticsDetails(ids.asReversed().joinToString(","))
                assertEquals("true", ui.text("String(!document.querySelector('#category-more'))"))
            }
        } finally {
            ids.forEach(app.store::delete)
            app.changed()
        }
    }

    @Test fun balanceShowsNegativeNetAndSeparatesIncomeAndExpenseAtTheLastDay() {
        val expense = expense("2008-02-29", 7000, hour = 23, minute = 59)
        val income = expense("2008-02-29", 3000, direction = Direction.INCOME)
        val nextDay = expense("2008-03-01", 9000, hour = 0)
        try {
            app.changed()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val ui = WebUiProbe(scenario)
                ui.ready()
                ui.openStatistics()
                ui.pickStatisticsPeriod("custom", "2008-02-29", expectedRange = "2008-02-29")
                ui.awaitStatistics("overview", "#analysis-total", "¥ 70")
                assertEquals("¥ 70", ui.text("document.querySelector('#analysis-total').textContent.trim()"))
                assertEquals("¥ 70,¥ 30,−¥ 40", ui.text("Array.from(document.querySelectorAll('#stats-type strong'), e=>e.textContent).join(',')"))
                ui.showBarTrend()
                ui.clickStatistics("#stats-trend [data-trend-type=income]")
                ui.awaitStatistics("trend", "#stats-trend h2", "收入趋势")
                ui.await("document.querySelector('#stats-trend-picked').textContent.includes('收入 ¥ 30')")
                ui.await("document.querySelector('#stats-type').hidden")
                assertEquals("expense", ui.text("document.querySelector('#stats-type .active').dataset.type"))
                ui.clickStatistics("#stats-trend [data-trend-type=balance]")
                ui.await("document.querySelector('#stats-trend-picked').textContent.includes('结余 −¥ 40')")
                // 负结余柱应由零线向下延伸，金额正确但柱形未显示也要报错。
                val geometry = JSONObject(ui.text("""
                    (() => {
                        const bar = document.querySelector('#stats-trend [data-bucket="2008-02-29"] .stats-bar-mark.stats-negative-mark');
                        const axis = bar.closest('.stats-chart-axis');
                        const mark = bar.getBoundingClientRect();
                        const zero = axis.getBoundingClientRect().top + parseFloat(getComputedStyle(axis,'::before').top);
                        return JSON.stringify({valid:mark.width > 0 && mark.height > 0 && Math.abs(mark.top - zero) < 1 && mark.bottom > zero, mark, zero});
                    })()
                """.trimIndent()))
                assertTrue(geometry.toString(), geometry.getBoolean("valid"))
                capture("balance", scenario, ui)

                ui.showStatisticsTab("structure")
                ui.await("document.querySelector('#ranking').getClientRects().length > 0")
                ui.clickStatistics("#stats-type [data-type=balance]")
                ui.awaitStatistics("structure", "#stats-total", "¥ 70")
                assertEquals("支出分类明细", ui.text("document.querySelector('#stats-ranking-heading').textContent"))
                ui.showStatisticsTab("overview")
                ui.awaitStatistics("overview", "#analysis-total", "−¥ 40")
                ui.clickStatistics("#stats-type [data-type=income]")
                ui.awaitStatistics("overview", "#analysis-total", "¥ 30")
                ui.showStatisticsTab("trend")
                assertEquals("结余趋势", ui.text("document.querySelector('#stats-trend h2').textContent"))
                ui.clickStatistics("#stats-trend [data-bucket=\"2008-02-29\"]")
                ui.awaitStatisticsDetails("$income,$expense")
                assertEquals("收入,支出", ui.text("Array.from(document.querySelectorAll('#sheet .stats-detail-section h3'), e=>e.textContent).join(',')"))
                ui.clickStatistics("#sheet [data-category-record=\"$expense\"]")
                ui.awaitStatisticsEditor(expense)
                ui.run("LedgerUI.back()")
                ui.awaitStatisticsDetails("$income,$expense")
            }
        } finally {
            listOf(expense, income, nextDay).forEach(app.store::delete)
            app.changed()
        }
    }

    @Test fun longCustomRangeClipsTheFirstAndLastMonthForTotalsAndDrilldown() {
        val outsideStart = expense("2010-03-19", 9900)
        val start = expense("2010-03-20", 2000)
        val april = expense("2010-04-15", 1200)
        val end = expense("2010-05-10", 800)
        val outsideEnd = expense("2010-05-11", 9900)
        try {
            app.changed()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val ui = WebUiProbe(scenario)
                ui.ready()
                ui.openStatistics()
                ui.openStatisticsPicker("custom")
                ui.setStatisticsDateField("#stats-pick-from", "2010-03-20", "input")
                ui.setStatisticsDateField("#stats-pick-through", "2199-01-01", "input")
                ui.clickStatistics("#stats-pick-apply")
                ui.await("document.querySelector('#sheet').open && document.querySelector('#stats-pick-error').textContent.includes('今天')")
                ui.setStatisticsDateField("#stats-pick-through", "2010-05-10", "input")
                ui.applyStatisticsPeriod("2010-03-20 至 2010-05-10")
                ui.chooseStatisticsMetric("expense")
                ui.awaitStatistics("overview", "#analysis-total", "¥ 40")
                assertEquals("¥ 40", ui.text("document.querySelector('#analysis-total').textContent.trim()"))
                assertEquals("2010-03-20 至 2010-05-10 对比 2010-01-27 至 2010-03-19", ui.text("document.querySelector('#stats-compare-range').textContent"))
                ui.showBarTrend()
                ui.clickStatistics("#stats-trend [data-trend-type=expense]")
                assertEquals("2010-03,2010-04,2010-05", ui.text("Array.from(document.querySelectorAll('#stats-trend [data-bucket]'),e=>e.dataset.bucket).join(',')"))
                for ((month, id) in listOf("2010-03" to start, "2010-05" to end)) {
                    ui.clickStatistics("#stats-trend [data-bucket=\"$month\"]")
                    ui.awaitStatisticsDetails(id.toString())
                    ui.run("LedgerUI.back()")
                    ui.awaitStatisticsSheetClosed()
                }
            }
        } finally {
            listOf(outsideStart, start, april, end, outsideEnd).forEach(app.store::delete)
            app.changed()
        }
    }

    @Test fun remembersEachPeriodAndMetricWhenReopened() {
        val fixtures = listOf(expense(LocalDate.now().toString(), 100), expense("2009-07-15", 100), expense("2009-03-15", 200))
        try {
            app.changed()
            // 刻意从首次使用开始，避免其他用例已记住的自定义日期影响断言。
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val ui = WebUiProbe(scenario)
                ui.ready()
                ui.run("""
                    localStorage.removeItem('ledger.statistics.v1');
                    localStorage.removeItem('ledger.statistics.display.v1');
                """.trimIndent())
                scenario.recreate()
                ui.ready()
                ui.openStatistics(selectDefaults = false)
                ui.awaitStatistics("overview", "#analysis-total", "¥ 1")
                assertEquals("expense", ui.text("document.querySelector('#stats-type .active').dataset.type"))
                ui.pickStatisticsPeriod("month", "2009-03-15", expectedRange = "2009-03-01 至 2009-03-31")
                ui.awaitStatistics("overview", "#analysis-total", "¥ 2")
                ui.clickStatistics("#stats-period [data-period=custom]")
                // 工具栏 #stats-month 用短标签，完整区间在 #stats-range 的 title。
                assertEquals("03-01–03-31", ui.text("document.querySelector('#stats-month').textContent"))
                ui.pickStatisticsPeriod("custom", "2009-07-10", "2009-07-20", "2009-07-10 至 2009-07-20")
                ui.clickStatistics("#stats-type [data-type=income]")
                ui.awaitStatistics("overview", "#analysis-total", "¥ 0")
                ui.showStatisticsTab("trend")
                ui.clickStatistics("#stats-trend [data-trend-type=balance]")
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val ui = WebUiProbe(scenario)
                ui.ready()
                ui.openStatistics(selectDefaults = false)
                ui.awaitStatistics("overview", "#analysis-total", "¥ 0")
                assertEquals("custom", ui.text("document.querySelector('#stats-period .active').dataset.period"))
                assertEquals("income", ui.text("document.querySelector('#stats-type .active').dataset.type"))
                ui.showStatisticsTab("trend")
                assertEquals("balance", ui.text("document.querySelector('#stats-trend [data-trend-type][aria-pressed=true]').dataset.trendType"))
                assertEquals("07-10–07-20", ui.text("document.querySelector('#stats-month').textContent"))
                ui.clickStatistics("#stats-period [data-period=month]")
                ui.showStatisticsTab("overview")
                ui.awaitStatistics("overview", "#stats-expense", "¥ 2")
                assertEquals("2009年3月", ui.text("document.querySelector('#stats-month').textContent"))
            }
        } finally {
            fixtures.forEach { app.store.delete(it) }
            app.changed()
        }
    }

    @Test fun weekIncludesBothEndsAcrossTheYearAndOpensOnlyTheSelectedDay() {
        // 上次测试进程若被中断，只清理此夹具的残留账单。
        app.store.all().filter { it.capture.origin == "stats-test" }.forEach { app.store.delete(it.id) }
        val first = expense("2007-12-31", 500)
        val last = expense("2008-01-06", 800)
        val outside = expense("2008-01-07", 3200)
        try {
            app.changed()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val ui = WebUiProbe(scenario)
                ui.ready()
                ui.openStatistics()
                assertEquals("周", ui.text("document.querySelector('#stats-period [data-period=week]')?.textContent.trim() || ''"))
                ui.pickStatisticsPeriod("week", "2008-01-06", expectedRange = "2007-12-31 至 2008-01-06")
                ui.awaitStatistics("overview", "#analysis-total", "¥ 13")
                assertEquals("¥ 13", ui.text("document.querySelector('#analysis-total').textContent.trim()"))
                assertEquals("2007-12-31–2008-01-06", ui.text("document.querySelector('#stats-month').textContent"))
                ui.showBarTrend()
                ui.clickStatistics("#stats-trend [data-trend-type=expense]")
                ui.clickStatistics("#stats-trend [data-bucket=\"2008-01-06\"]")
                ui.awaitStatisticsDetails(last.toString())
            }
        } finally {
            listOf(first, last, outside).forEach(app.store::delete)
            app.changed()
        }
    }
}

internal fun WebUiProbe.clickStatistics(selector: String) {
    val target = "document.querySelector(${JSONObject.quote(selector)})"
    await("$target?.getClientRects().length > 0 && getComputedStyle($target).visibility==='visible' && !$target.disabled")
    run("$target.click()")
}

internal fun WebUiProbe.openStatistics(selectDefaults: Boolean = true) {
    clickStatistics("#ledger [aria-label=统计]")
    await("page==='stats' && document.querySelector('#stats').classList.contains('mobile-active')")
    showStatisticsTab("overview")
    if (selectDefaults) chooseStatisticsReimbursement("")
}

internal fun WebUiProbe.showStatisticsTab(tab: String) {
    val selector = "[data-stats-tab=\"$tab\"]"
    clickStatistics(selector)
    await("document.querySelector(${JSONObject.quote(selector)}).getAttribute('aria-pressed')==='true'")
}

internal fun WebUiProbe.awaitStatistics(tab: String, selector: String, expected: String) {
    await("""
        (() => {
            const target = document.querySelector(${JSONObject.quote(selector)});
            return page==='stats' && document.querySelector('[data-stats-tab="$tab"]').getAttribute('aria-pressed')==='true' &&
                document.querySelector('#stats-page-status').hidden && target?.getClientRects().length > 0 &&
                getComputedStyle(target).visibility==='visible' && target.textContent.trim()===${JSONObject.quote(expected)};
        })()
    """.trimIndent())
}

internal fun WebUiProbe.openStatisticsPicker(period: String) {
    clickStatistics("#stats-period [data-period=$period]")
    await("document.querySelector('#stats-period [data-period=$period]').getAttribute('aria-pressed')==='true'")
    clickStatistics("#stats-range")
    await("document.querySelector('#sheet').open && !sheetClosing")
}

internal fun WebUiProbe.setStatisticsDateField(selector: String, value: String, event: String) {
    val target = "document.querySelector(${JSONObject.quote(selector)})"
    await("$target?.getClientRects().length > 0")
    run("$target.value=${JSONObject.quote(value)}; $target.dispatchEvent(new Event(${JSONObject.quote(event)}, {bubbles:true}))")
}

internal fun WebUiProbe.pickStatisticsPeriod(period: String, from: String, through: String = from, expectedRange: String) {
    openStatisticsPicker(period)
    when (period) {
        "month", "year" -> {
            setStatisticsDateField("#stats-pick-year", from.substring(0, 4), "change")
            if (period == "month") setStatisticsDateField("#stats-pick-month", from.substring(5, 7), "change")
        }
        "week" -> setStatisticsDateField("#stats-pick-date", from, "input")
        "custom" -> {
            setStatisticsDateField("#stats-pick-from", from, "input")
            setStatisticsDateField("#stats-pick-through", through, "input")
        }
    }
    applyStatisticsPeriod(expectedRange)
    chooseStatisticsMetric("expense")
}

internal fun WebUiProbe.applyStatisticsPeriod(expectedRange: String) {
    clickStatistics("#stats-pick-apply")
    awaitStatisticsSheetClosed()
    await("document.querySelector('#stats-range').title===${JSONObject.quote(expectedRange)}")
}

internal fun WebUiProbe.awaitStatisticsSheetClosed() {
    await("!document.querySelector('#sheet').open && !sheetClosing")
}

internal fun WebUiProbe.chooseStatisticsMetric(metric: String) {
    val selector = "#stats-type [data-type=$metric]"
    clickStatistics(selector)
    await("document.querySelector('$selector').getAttribute('aria-pressed')==='true'")
}

internal fun WebUiProbe.chooseStatisticsReimbursement(mode: String) {
    val selector = "#stats-reimbursement [data-reimbursement=\"$mode\"]"
    clickStatistics("#stats-reimbursement summary")
    clickStatistics(selector)
    await("!document.querySelector('#stats-reimbursement').open && document.querySelector(${JSONObject.quote(selector)}).getAttribute('aria-pressed')==='true'")
}

internal val statisticsDetailIds =
    "Array.from(document.querySelectorAll('#sheet [data-category-record]'), e=>e.dataset.categoryRecord).join(',')"

internal fun WebUiProbe.awaitStatisticsDetails(ids: String) {
    await("""
        page==='stats' && !recordPanelOpen && !recordPanelClosing && !sheetClosing &&
            document.querySelector('#sheet').open && !document.querySelector('#sheet')._morph &&
            document.querySelector('#sheet [data-category-record]')?.getClientRects().length > 0 &&
            $statisticsDetailIds===${JSONObject.quote(ids)}
    """.trimIndent())
}

internal fun WebUiProbe.awaitStatisticsEditor(id: Long) {
    await("""
        (() => {
            const panel = document.querySelector('#record-panel');
            return page==='stats' && recordPanelOpen && !recordPanelClosing && draft?.id===$id &&
                panel.open && panel.getClientRects().length > 0 && !panel.classList.contains('morphing');
        })()
    """.trimIndent())
}

// JS 布局更新后，等 WebView 提交这次画面再截图。
internal fun awaitWebViewPaint(scenario: ActivityScenario<MainActivity>) {
    val painted = CountDownLatch(1)
    scenario.onActivity { activity ->
        activity.webView.postVisualStateCallback(System.nanoTime(), object : WebView.VisualStateCallback() {
            override fun onComplete(requestId: Long) {
                activity.webView.invalidate()
                painted.countDown()
            }
        })
    }
    check(painted.await(5, TimeUnit.SECONDS))
    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
}
