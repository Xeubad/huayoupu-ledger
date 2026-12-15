package net.ankio.ledger

import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.ankio.ledger.core.Capture
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.ParsedBill
import net.ankio.ledger.core.Source
import net.ankio.ledger.data.LedgerRecord
import net.ankio.ledger.ui.MainActivity
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID

/** UI events must persist through the actual native bridge, rather than prototype-only arrays. */
@RunWith(AndroidJUnit4::class)
class ReferenceV2UiTest {
    private val app get() = ApplicationProvider.getApplicationContext<LedgerApp>()

    @Test fun manualEntryCategoryDirectionNoteAndDraftSurviveRecreation() {
        val prefix = "V2-${UUID.randomUUID()}"
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.ready()
                web.run("document.querySelector('[aria-label=\"添加记账\"]').click()")
                web.await("manualOpen && !document.querySelector('#manual-panel').hidden")
                web.run("document.querySelector('#manual-type [data-type=\"expense\"]').click();document.querySelector('#category-grid [data-category-parent=交通]').click()")
                web.await("document.querySelector('#category-grid [data-category-parent=交通][aria-expanded=true]') && document.querySelector('#category-grid .category-children [data-category=交通]')")
                web.run("document.querySelector('#category-grid .category-children [data-category=交通]').click();document.querySelector('#manual-amount').value='12.34';document.querySelector('#manual-note').value=${quote(prefix + " 支出")};document.querySelector('#manual-note').dispatchEvent(new Event('input',{bubbles:true}))")
                scenario.recreate()
                web.ready()
                web.await("manualOpen && !document.querySelector('#manual-panel').hidden && document.querySelector('#manual-amount').value==='12.34' && document.querySelector('#manual-note').value===${quote(prefix + " 支出")} && document.querySelector('#category-grid [data-category-parent=\"交通\"]').classList.contains('active')")
                web.run("document.querySelector('#manual-form').dispatchEvent(new Event('submit',{bubbles:true,cancelable:true}))")
                web.await("document.querySelector('#ledger').classList.contains('mobile-active') && JSON.parse(LedgerNative.snapshot()).records.some(r=>r.note===${quote(prefix + " 支出")}&&r.amountCents===1234&&r.direction==='EXPENSE'&&r.category==='交通'&&r.source==='MANUAL')")
                web.run("document.querySelector('[aria-label=\"添加记账\"]').click();document.querySelector('#manual-type [data-type=\"income\"]').click();document.querySelector('#manual-amount').value='56.78';document.querySelector('#manual-note').value=${quote(prefix + " 收入")};document.querySelector('#manual-form').dispatchEvent(new Event('submit',{bubbles:true,cancelable:true}))")
                web.await("document.querySelector('#ledger').classList.contains('mobile-active') && JSON.parse(LedgerNative.snapshot()).records.some(r=>r.note===${quote(prefix + " 收入")}&&r.amountCents===5678&&r.direction==='INCOME')")
                scenario.recreate()
                web.ready()
                val saved = app.store.all().filter { it.note.startsWith(prefix) }
                assertEquals(2, saved.size)
                assertEquals(setOf(Direction.EXPENSE, Direction.INCOME), saved.map { it.bill.direction }.toSet())
                assertTrue(saved.all { it.capture.source == Source.MANUAL })
            }
        } finally { cleanupRecords(prefix) }
    }

    @Test fun statisticsUsesActualSelectedMonthRecordsForTotalsCountAndBothFilters() {
        val prefix = "V2-${UUID.randomUUID()}"
        // 统计日期选择器限制为不晚于今天，因此用固定历史月份验证真实选择流程。
        val expectedRange = "2017-07-01 至 2017-07-31"
        val time = LocalDateTime.of(2017, 7, 15, 12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val created = listOf(
            seed(prefix + " 支出一", "餐饮", 1234, Direction.EXPENSE, time),
            seed(prefix + " 支出二", "交通", 250, Direction.EXPENSE, time + 60_000),
            seed(prefix + " 收入", "其他收入", 4567, Direction.INCOME, time + 120_000),
        )
        try {
            assertEquals("其他收益", created.last().bill.category)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.ready()
                web.openStatistics()
                web.pickStatisticsPeriod("month", "2017-07-15", expectedRange = expectedRange)
                web.awaitStatistics("overview", "#analysis-total", "¥ 14.84")
                web.showStatisticsTab("structure")
                web.awaitStatistics("structure", "#stats-total", "¥ 14.84")
                web.awaitStatistics("structure", "#stats-count", "共 2 笔")
                // 环图随屏宽缩放，检查圆环、中心容器及内孔比例。
                web.await("(()=>{const donut=document.querySelector('#donut').getBoundingClientRect(),center=document.querySelector('.donut-center').getBoundingClientRect(),hole=getComputedStyle(document.querySelector('#donut'),':before');return donut.width>0 && Math.abs(donut.width-donut.height)<1 && Math.abs(center.width-donut.width)<1 && Math.abs(center.height-donut.height)<1 && Math.abs(parseFloat(hole.width)-donut.width*.625)<1 && Math.abs(parseFloat(hole.height)-donut.height*.625)<1})()")
                web.awaitStatistics("structure", "#ranking [data-ranking-category=餐饮] .category-amount", "¥ 12.34")
                web.awaitStatistics("structure", "#ranking [data-ranking-category=交通] .category-amount", "¥ 2.5")

                web.showStatisticsTab("overview")
                web.chooseStatisticsMetric("income")
                web.awaitStatistics("overview", "#analysis-total", "¥ 45.67")
                web.showStatisticsTab("structure")
                web.awaitStatistics("structure", "#stats-total", "¥ 45.67")
                web.awaitStatistics("structure", "#stats-count", "共 1 笔")
                val incomeRank = "#ranking [data-ranking-category=其他收益]"
                web.awaitStatistics("structure", "$incomeRank .category-name", "其他收益")
                web.awaitStatistics("structure", "$incomeRank .category-amount", "¥ 45.67")

                scenario.recreate()
                try {
                    web.ready()
                    // 原生恢复会直接打开统计，新的 WebView 默认显示概览分栏。
                    web.awaitStatistics("overview", "#analysis-total", "¥ 45.67")
                    web.await("""
                        document.querySelector('#stats-month').textContent==='2017年7月' &&
                        document.querySelector('#stats-range').title===${quote(expectedRange)} &&
                        document.querySelector('#stats-type [data-type=income].active[aria-pressed=true]') &&
                        document.querySelector('#stats-reimbursement [data-reimbursement=""][aria-pressed=true]')
                    """.trimIndent())
                } catch (failure: IllegalStateException) {
                    val diagnostics = runCatching {
                        web.value("""
                            (() => {
                                const entry = document.querySelector('#ledger [aria-label=统计]');
                                const status = document.querySelector('#stats-page-status');
                                const total = document.querySelector('#analysis-total');
                                return {
                                    readyState: document.readyState,
                                    ledgerUIReady: !!window.LedgerUI,
                                    rangeBridgeReady: typeof window.LedgerNative?.statisticsRange==='function',
                                    screen: document.querySelector('.screen.mobile-active')?.id,
                                    ledgerEntryVisible: !!entry?.getClientRects().length && getComputedStyle(entry).visibility==='visible',
                                    ledgerEntryEnabled: !!entry && !entry.disabled,
                                    tab: document.querySelector('#stats [data-stats-tab][aria-pressed=true]')?.dataset.statsTab,
                                    statusVisible: status ? !status.hidden : null,
                                    retryOffered: !!document.querySelector('#stats-retry'),
                                    totalVisible: !!total?.getClientRects().length && getComputedStyle(total).visibility==='visible',
                                    expectedTotal: total?.textContent.trim()==='¥ 45.67',
                                    expectedMonth: document.querySelector('#stats-month')?.textContent==='2017年7月',
                                    expectedRange: document.querySelector('#stats-range')?.title===${quote(expectedRange)},
                                    incomeSelected: !!document.querySelector('#stats-type [data-type=income].active[aria-pressed=true]'),
                                    allReimbursementsSelected: !!document.querySelector('#stats-reimbursement [data-reimbursement=""][aria-pressed=true]')
                                };
                            })()
                        """.trimIndent(), timeoutMs = 1_500)
                    }.getOrDefault("无法读取当前 WebView 的界面状态")
                    throw AssertionError("Activity 重建后统计恢复失败，界面状态 $diagnostics", failure)
                }
            }
        } finally { created.forEach { app.store.delete(it.id) }; app.changed() }
    }

    @Test fun customCategoryPersistsAndManualSaveUsesIt() {
        val prefix = "V2-${UUID.randomUUID()}"
        // Native length limit is deliberately respected despite UUID isolation.
        val category = "分类" + UUID.randomUUID().toString().take(8)
        val choice = "#category-grid [data-category-parent=\"$category\"]"
        fun createdCategory() = app.store.customCategories().singleOrNull {
            it.direction == Direction.EXPENSE && it.name == category && it.parent.isNullOrEmpty()
        }
        assertNull(createdCategory())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val web = WebUiProbe(scenario)
            web.ready()
            try {
                web.run("document.querySelector('[aria-label=添加记账]').click()")
                web.await("manualOpen && !document.querySelector('#manual-panel').hidden")
                web.run("document.querySelector('#manual-type [data-type=expense]').click();document.querySelector('#manage-category').click()")
                web.await("document.querySelector('#category-manager [data-kind=expense][aria-pressed=true]') && document.querySelector('#category-create:enabled')")
                web.run("document.querySelector('#category-create').click()")
                web.await("document.querySelector('#category-editor #new-category-name') && document.querySelector('#new-category-parent').value==='' && document.querySelector('#save-category:enabled')")
                web.run("document.querySelector('#new-category-name').value=${quote(category)};document.querySelector('#save-category').click()")
                web.await("document.querySelector('#category-manager [data-category-open=\"$category\"]') && JSON.parse(LedgerNative.snapshot()).customCategories.expense.some(c=>c.name===${quote(category)}&&!c.parent)")
                web.run("document.querySelector('#category-back').click()")
                web.await("manualOpen && !document.querySelector('#sheet').open && !sheetClosing")
                scenario.recreate()
                web.ready()
                web.await("manualOpen && document.querySelector('$choice')")
                web.run("document.querySelector('$choice').click()")
                web.await("manualCategory===${quote(category)} && document.querySelector('$choice[aria-pressed=true]')")
                web.run("document.querySelector('#manual-amount').click()")
                web.await("!document.querySelector('#manual .entry-keyboard').hidden")
                web.run("""
                    for (const key of '3.21') document.querySelector('#manual .entry-keyboard [aria-label="'+key+'"]').click();
                    document.querySelector('#manual-note').value=${quote(prefix)};
                    document.querySelector('#manual-note').dispatchEvent(new Event('input',{bubbles:true}));
                """.trimIndent())
                web.await("document.querySelector('#manual-amount').value==='3.21' && document.querySelector('#manual .entry-save:enabled')")
                web.run("document.querySelector('#manual .entry-save').click()")
                web.await("JSON.parse(LedgerNative.snapshot()).records.some(r=>r.note===${quote(prefix)}&&r.category===${quote(category)}&&r.amountCents===321&&r.direction==='EXPENSE'&&r.source==='MANUAL')")
            } finally {
                cleanupRecords(prefix)
                createdCategory()?.let { app.store.deleteCategory(it); app.changed() }
            }
        }
    }

    @Test fun assetsAddEditLiabilityHideAndDeletePersistAcrossRecreation() {
        // 新账户有 20 字上限，用短随机后缀避免重跑时撞名。
        val prefix = "V2-${UUID.randomUUID().toString().take(12)}"

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val web = WebUiProbe(scenario)
            web.ready()
            try {
                web.run("go('assets');document.querySelector('#add-account').click()")
                web.await("document.querySelector('#account-name') && document.querySelector('#save-account')")
                fillAccount(web, prefix, "88.88", "ASSET")
                web.await("JSON.parse(LedgerNative.snapshot()).accounts.some(a=>a.name===${quote(prefix)}&&a.amountCents===8888&&a.type==='ASSET')")
                val account = snapshotItems(web, "accounts").single { it.getString("name") == prefix }
                val id = account.getLong("id")
                web.await("document.querySelector('[data-account=\"$id\"]').textContent.includes('88.88')")
                web.run("document.querySelector('[data-account=\"$id\"]').click();document.querySelector('#account-calibrate').click()")
                fillAccount(web, prefix, "11.11", "LIABILITY")
                web.await("JSON.parse(LedgerNative.snapshot()).accounts.some(a=>a.id===$id&&a.amountCents===1111&&a.type==='LIABILITY')")
                web.run("go('assets')")
                val includedAccounts = snapshotItems(web, "accounts").filter { it.optBoolean("includedInAssets", true) }
                val expected = includedAccounts.sumOf {
                    val cents = it.getLong("amountCents")
                    if (it.getString("type") == "LIABILITY") -cents else cents
                }
                // 负号与数字之间可能有货币符号，去掉排版字符后仍校验实际正负和金额。
                web.await("""
                    (()=>{
                        const text=document.querySelector('#net-amount').textContent;
                        const amount=text.replace('−','-').replace(/[¥,\s]/g,'');
                        return /^-?\d+(\.\d+)?${'$'}/.test(amount) && Math.round(Number(amount)*100)===$expected;
                    })()
                """.trimIndent())

                web.run("document.querySelector('#hide-assets').click()")
                web.await("document.querySelector('#net-amount').textContent.includes('****') && !document.querySelector('[data-account=\"$id\"]').textContent.includes('11.11')")
                scenario.recreate()
                web.ready()
                web.await("document.querySelector('#assets').classList.contains('mobile-active') && document.querySelector('#net-amount').textContent.includes('****') && document.querySelector('[data-account=\"$id\"]')")
                web.run("document.querySelector('#hide-assets').click();document.querySelector('[data-account=\"$id\"]').click();document.querySelector('#account-calibrate').click()")
                web.await("document.querySelector('#account-name').value===${quote(prefix)} && document.querySelector('#account-amount').value==='11.11' && document.querySelector('#account-type').value==='LIABILITY'")
                web.run("closeSheet(false);document.querySelector('#account-overflow').click();document.querySelector('#account-delete-action').click()")
                web.await("!document.querySelector('[data-account=\"$id\"]') || document.querySelector('#account-delete-confirm')")
                web.run("document.querySelector('#account-delete-confirm')?.click()")
                web.await("!JSON.parse(LedgerNative.snapshot()).accounts.some(a=>a.id===$id) && !document.querySelector('[data-account=\"$id\"]')")
                scenario.recreate()
                web.ready()
                web.await("!document.querySelector('[data-account=\"$id\"]')")
            } finally {
                snapshotItems(web, "accounts").filter { it.getString("name").startsWith(prefix) }.forEach { a -> web.run("LedgerNative.deleteAccount(${a.getLong("id")})") }
            }
        }
    }

    private fun fillAccount(web: WebUiProbe, name: String, amount: String, type: String) {
        web.run("""
            document.querySelector('[data-account-kind=bank]').click();
            document.querySelector('#account-name').value=${quote(name)};
            document.querySelector('#account-description').value='合成测试账户';
            document.querySelector('#account-amount').value=${quote(amount)};
            document.querySelector('#account-type').value=${quote(type)};
            document.querySelector('#save-account').click();
        """.trimIndent())
    }

    private fun snapshotItems(web: WebUiProbe, key: String): List<JSONObject> {
        val array = JSONObject(web.text("LedgerNative.snapshot()")).getJSONArray(key)
        return (0 until array.length()).map { array.getJSONObject(it) }
    }

    private fun seed(name: String, category: String, cents: Long, direction: Direction, time: Long): LedgerRecord = app.store.saveEdited(
        LedgerRecord(capture=Capture(Source.MANUAL,"manual","",time),bill=ParsedBill(cents,direction,name,category,time,null,true,"",true),state=net.ankio.ledger.core.RecordState.POSTED)
    )

    private fun cleanupRecords(prefix: String) {
        app.store.all().filter { it.note.startsWith(prefix) || it.bill.merchant.startsWith(prefix) }.forEach { app.store.delete(it.id) }
        app.changed()
    }
    private fun quote(value: String) = JSONObject.quote(value)
}
