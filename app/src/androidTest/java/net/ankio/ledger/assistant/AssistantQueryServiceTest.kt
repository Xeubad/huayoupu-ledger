package net.ankio.ledger.assistant

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.ankio.ledger.core.Capture
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.LocalOcrBillParser
import net.ankio.ledger.core.LocalOcrLine
import net.ankio.ledger.core.ParsedBill
import net.ankio.ledger.core.PaymentApps
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.core.Source
import net.ankio.ledger.data.IngestResult
import net.ankio.ledger.data.LedgerReadView
import net.ankio.ledger.data.LedgerRecord
import net.ankio.ledger.data.LedgerStore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId

/** 助手查账与统计页同口径、只读、追问继承与空结果边界。 */
@RunWith(AndroidJUnit4::class)
class AssistantQueryServiceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val zone = ZoneId.systemDefault()
    private fun at(day: String) = LocalDate.parse(day).atStartOfDay(zone).toInstant().toEpochMilli()

    @Test fun unknownAlipayPaymentsCountInTotalsAndDetailsButNotMerchantRanks() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 9500, "支付宝扣款"), row("2026-11-03", 500, "合成早餐铺")))
        val history = store.all()
        val service = AssistantQueryService(store, zone)
        fun args() = JSONObject().put("from", "2026-11-01").put("through", "2026-11-30")
        fun totals() = LedgerReadView(store).statistics("2026-11-01", "2026-11-30", false, "").getJSONObject("totals")
        fun details() = service.execute("ledger_list", args()).getJSONObject("card").getJSONArray("rows")
        val before = totals()
        val count = details().length()
        for ((index, day) in listOf("2026-11-05", "2026-11-07").withIndex()) {
            val lines = buildList {
                add(LocalOcrLine("¥10.00", 300, 1200, 600, 1270))
                if (index == 1) add(LocalOcrLine("支付宝扣款", 330, 1285, 570, 1325))
                add(LocalOcrLine("付款成功", 330, 1530, 570, 1570))
                add(LocalOcrLine("交易单号：2026110500000000000$index"))
            }
            val source = Capture(Source.OCR, PaymentApps.ALIPAY, lines.joinToString("\n") { it.text }, at(day))
            val bill = LocalOcrBillParser.parse(lines, 900, 1800, at(day), origin = source.origin)!!
            assertEquals("支付宝支出", bill.merchant)
            assertFalse(bill.merchantTrusted)
            val saved = store.ingest(source, bill) as IngestResult.Saved
            assertEquals(RecordState.POSTED, saved.record.state)
        }
        val after = totals()
        assertEquals(before.getLong("expense") + 2000L, after.getLong("expense"))
        assertEquals(before.getInt("expenseCount") + 2, after.getInt("expenseCount"))
        assertEquals(count + 2, details().length())
        assertEquals(history, history.map { store.get(it.id) })
        for (limit in listOf(1, 10)) {
            val result = service.execute("ledger_breakdown", args().put("groupBy", "merchant").put("limit", limit))
            val ranks = result.getJSONObject("card").getJSONArray("rows")
            assertEquals(1, ranks.length())
            assertEquals("合成早餐铺", ranks.getJSONObject(0).getString("name"))
            assertEquals(500L, ranks.getJSONObject(0).getLong("amount"))
        }
    }

    private fun row(
        day: String,
        amount: Long?,
        merchant: String = "测试商户",
        category: String = "餐饮",
        direction: Direction = Direction.EXPENSE,
        state: RecordState = RecordState.POSTED,
        note: String = "",
    ) = LedgerRecord(
        capture = Capture(Source.MANUAL, "assistant-test", "", at(day)),
        bill = ParsedBill(amount, direction, merchant, category, at(day), null, true, "", true),
        state = state,
        note = note,
    )

    private fun withStore(block: (LedgerStore) -> Unit) {
        val name = "assistant-${System.nanoTime()}.db"
        val store = LedgerStore(context, name)
        try {
            block(store)
        } finally {
            store.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun monthComparisonStopsAtShorterMonthEnd() = withStore { store ->
        store.merge(listOf(row("2026-02-28", 900), row("2026-03-01", 400), row("2026-03-31", 1500)))
        val service = AssistantQueryService(store, zone) { LocalDate.parse("2026-03-31") }
        val card = service.execute("ledger_compare", JSONObject().put("period", "this_month"))
            .getJSONObject("card")
        assertEquals("2026-02-01", card.getString("baseFrom"))
        assertEquals("2026-02-28", card.getString("baseThrough"))
        assertEquals(900L, card.getLong("base"))
        assertEquals(1900L, card.getLong("current"))
    }

    @Test
    fun monthlyReportRanksChangesAcrossThreeComparableMonths() = withStore { store ->
        store.merge(listOf(
            row("2026-03-02", 1000), row("2026-04-02", 2000), row("2026-05-02", 3000),
            row("2026-05-04", 700, category = "交通"), row("2026-05-18", 9000),
            row("2026-06-02", 1400, category = "餐饮/外卖"), row("2026-06-05", 3000, category = "购物"),
            row("2026-06-06", 1500, category = "餐饮"), row("2026-06-07", 10000, note = "退款"),
            row("2026-06-09", 10000), row("2026-06-03", 5000, direction = Direction.INCOME),
        ))
        val service = AssistantQueryService(store, zone) { LocalDate.parse("2026-06-08") }
        val args = JSONObject().put("period", "this_month").put("baseline", "recent_three_months")
            .put("exclude", JSONArray().put("退款"))
        val card = service.execute("ledger_compare", args).getJSONObject("card")
        assertEquals("report", card.getString("kind"))
        assertEquals(5900L, card.getLong("current"))
        assertEquals(3, card.getInt("count"))
        assertEquals(2233L, card.getLong("base"))
        assertEquals(3667L, card.getLong("delta"))
        assertEquals(2200L, card.getLong("previousDelta"))
        val rows = card.getJSONArray("rows")
        assertEquals("购物", rows.getJSONObject(0).getString("name"))
        assertEquals(3000L, rows.getJSONObject(0).getLong("delta"))
        assertEquals(900L, rows.getJSONObject(1).getLong("delta"))
        assertEquals(2, rows.length())
        val detail = card.getJSONObject("detail")
        val all = service.reportRecords(detail, null, 0, 0)
        assertEquals(3, all.getInt("count"))
        assertEquals(5900L, all.getLong("amount"))
        assertEquals(3, all.getJSONArray("records").length())
        store.merge(listOf(row("2026-06-07", 2000, category = "餐饮/外卖")))
        val refreshed = service.reportRecords(detail, null, 0, 0)
        assertEquals(4, refreshed.getInt("count"))
        assertEquals(7900L, refreshed.getLong("amount"))
        val category = service.reportRecords(detail, "餐饮", 0, 0)
        assertEquals(3, category.getInt("count"))
        assertEquals(4900L, category.getLong("amount"))
        assertEquals(3, category.getJSONArray("records").length())
        assertTrue(category.getJSONArray("records").let { rows ->
            (0 until rows.length()).any { rows.getJSONObject(it).getLong("statisticalAmountCents") == 1400L }
        })
    }

    @Test
    fun monthlyReportKeepsFractionalAverageForRatioAndShowsActualBasePeriods() = withStore { store ->
        store.merge(listOf(
            row("2025-12-02", 2), row("2026-01-02", 1), row("2026-02-02", 1),
            row("2026-03-31", 2),
        ))
        val service = AssistantQueryService(store, zone) { LocalDate.parse("2026-03-31") }
        val card = service.execute("ledger_compare", JSONObject().put("baseline", "recent_three_months"))
            .getJSONObject("card")
        assertEquals(1L, card.getLong("base"))
        assertEquals(0.5, card.getDouble("ratio"), 0.0001)
        val periods = card.getJSONArray("basePeriods")
        assertEquals(3, periods.length())
        assertEquals("2026-02-01", periods.getJSONObject(0).getString("from"))
        assertEquals("2026-02-28", periods.getJSONObject(0).getString("through"))
        assertEquals("2026-01-01", periods.getJSONObject(1).getString("from"))
        assertEquals("2026-01-31", periods.getJSONObject(1).getString("through"))
        assertEquals("2025-12-01", periods.getJSONObject(2).getString("from"))
        assertEquals("2025-12-31", periods.getJSONObject(2).getString("through"))
    }

    /** 不足一分的真实下降仍要给出趋势，不能因为差额取整为 0 就说持平。 */
    @Test
    fun monthlyReportKeepsTrendForSubCentChange() = withStore { store ->
        store.merge(listOf(
            row("2025-12-02", 1), row("2026-01-02", 1), row("2026-02-02", 2),
            row("2026-03-31", 1),
        ))
        val service = AssistantQueryService(store, zone) { LocalDate.parse("2026-03-31") }
        val card = service.execute("ledger_compare", JSONObject().put("baseline", "recent_three_months"))
            .getJSONObject("card")
        // 月均 4/3 分，本期 1 分：绝对差额不足一分，但比例确为下降。
        assertEquals(0L, card.getLong("delta"))
        assertEquals(-0.25, card.getDouble("ratio"), 0.0001)
        assertEquals("lower", card.getString("trend"))
    }

    /** 追问只继承日期、模型未再传 period 时，对比基期仍按自然月同期计算。 */
    @Test
    fun followUpComparisonUsesMonthStartWhenPeriodIsOmitted() = withStore { store ->
        store.merge(listOf(
            row("2026-11-02", 1000), row("2026-11-05", 1000),
            // 紧邻本期的等长区间（11 月 26-30 日）放一笔大额，用来区分两种基期算法。
            row("2026-11-26", 90000),
            row("2026-12-01", 3000),
        ))
        val service = AssistantQueryService(store, zone) { LocalDate.parse("2026-12-05") }
        val previous = JSONObject().put("from", "2026-12-01").put("through", "2026-12-05")
            .put("direction", "expense")
        val card = service.execute("ledger_compare", JSONObject(), previous).getJSONObject("card")
        assertEquals("2026-11-01", card.getString("baseFrom"))
        assertEquals("2026-11-05", card.getString("baseThrough"))
        assertEquals(2000L, card.getLong("base"))
    }

    /** 金额上下限按分做数值比较，不能因为绑定成字符串而失效。 */
    @Test
    fun amountRangeFiltersByCents() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 20000), row("2026-11-03", 5000)))
        val service = AssistantQueryService(store, zone)
        fun rows(args: JSONObject) = service.execute("ledger_list", args).getJSONObject("card").getJSONArray("rows")
        val range = JSONObject().put("from", "2026-11-01").put("through", "2026-11-30")
        val atLeast = rows(JSONObject(range.toString()).put("amountMin", 10000))
        assertEquals(1, atLeast.length())
        assertEquals(20000L, atLeast.getJSONObject(0).getLong("amount"))
        val atMost = rows(JSONObject(range.toString()).put("amountMax", 10000))
        assertEquals(1, atMost.length())
        assertEquals(5000L, atMost.getJSONObject(0).getLong("amount"))
    }

    @Test
    fun monthlyReportKeepsCurrentAmountWhenHistoryIsMissing() = withStore { store ->        store.merge(listOf(row("2026-05-02", 1000), row("2026-06-04", 1500)))
        val service = AssistantQueryService(store, zone) { LocalDate.parse("2026-06-08") }
        val card = service.execute("ledger_compare", JSONObject().put("baseline", "recent_three_months"))
            .getJSONObject("card")
        assertEquals(1500L, card.getLong("current"))
        assertEquals(1, card.getInt("count"))
        assertTrue(card.isNull("base"))
        assertTrue(card.isNull("delta"))
        assertEquals(0, card.getJSONArray("rows").length())
    }

    /** 同一账本上，助手汇总的金额与笔数必须和统计页完全一致。 */
    @Test
    fun summaryMatchesStatisticsTotals() = withStore { store ->
        store.merge(
            listOf(
                row("2026-11-02", 1200),
                row("2026-11-03", 3400, merchant = "美团外卖", category = "餐饮/外卖"),
                row("2026-11-04", 5000, category = "交通"),
                row("2026-11-05", 800000, direction = Direction.INCOME, category = "工作收入"),
                row("2026-11-06", 900, state = RecordState.REVIEW),
                row("2026-10-31", 7000),
            )
        )
        // 软删除的记录不计入统计。
        val removed = store.saveEdited(row("2026-11-07", 1500))
        store.softDelete(removed.id)

        val expected = LedgerReadView(store).statistics("2026-11-01", "2026-11-30", false, "")
            .getJSONObject("totals")
        val result = AssistantQueryService(store, zone).execute(
            "ledger_summary",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30"),
        )
        assertEquals("ok", result.getString("status"))
        val totals = result.getJSONObject("card").getJSONObject("totals")
        assertEquals(expected.getLong("expense"), totals.getLong("expense"))
        assertEquals(expected.getLong("income"), totals.getLong("income"))
        assertEquals(expected.getInt("expenseCount"), totals.getInt("expenseCount"))
        assertEquals(expected.getInt("incomeCount"), totals.getInt("incomeCount"))
        assertEquals(totals.getLong("income") - totals.getLong("expense"), totals.getLong("balance"))
        // 待确认账单不进入已入账汇总。
        assertEquals(3, totals.getInt("expenseCount"))
    }

    /** 一级分类筛选自动包含二级，与统计页分类口径一致。 */
    @Test
    fun topLevelCategoryIncludesChildren() = withStore { store ->
        store.merge(
            listOf(
                row("2026-11-02", 1200, category = "餐饮"),
                row("2026-11-03", 3400, category = "餐饮/外卖"),
                row("2026-11-04", 5000, category = "交通"),
            )
        )
        val result = AssistantQueryService(store, zone).execute(
            "ledger_breakdown",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30")
                .put("category", "餐饮").put("groupBy", "category"),
        )
        assertEquals("ok", result.getString("status"))
        val rows = result.getJSONObject("card").getJSONArray("rows")
        assertEquals(1, rows.length())
        val only = rows.getJSONObject(0)
        assertEquals("餐饮", only.getString("name"))
        assertEquals(4600L, only.getLong("amount"))
        assertEquals(2, only.getInt("count"))
    }

    /** 追问只替换显式给出的条件，其余沿用上一轮。 */
    @Test
    fun followUpInheritsPreviousFilters() = withStore { store ->
        store.merge(
            listOf(
                row("2026-11-02", 1000, merchant = "美团外卖"),
                row("2026-11-03", 2000, merchant = "饿了么"),
                row("2026-10-02", 3000, merchant = "美团外卖"),
            )
        )
        val service = AssistantQueryService(store, zone)
        val first = service.execute(
            "ledger_summary",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30").put("merchant", "美团外卖"),
        )
        assertEquals(1000L, first.getJSONObject("card").getJSONObject("totals").getLong("expense"))
        // 只改日期，商户条件继续生效。
        val second = service.execute(
            "ledger_summary",
            JSONObject().put("from", "2026-10-01").put("through", "2026-10-31"),
            previous = JSONObject().put("from", "2026-11-01").put("through", "2026-11-30").put("merchant", "美团外卖"),
        )
        assertEquals(3000L, second.getJSONObject("card").getJSONObject("totals").getLong("expense"))
    }

    /** 追问只换周期时，分类等条件必须继续生效（真实模型实测踩过）。 */
    @Test
    fun followUpWithNewPeriodKeepsCategory() = withStore { store ->
        store.merge(
            listOf(
                row("2026-11-02", 1000, category = "餐饮"),
                row("2026-11-03", 2000, category = "交通"),
                row("2026-10-02", 3000, category = "餐饮"),
            )
        )
        val previous = JSONObject().put("from", "2026-11-01").put("through", "2026-11-30").put("category", "餐饮")
        val result = AssistantQueryService(store, zone).execute(
            "ledger_summary",
            JSONObject().put("from", "2026-10-01").put("through", "2026-10-31"),
            previous = previous,
        )
        assertEquals(3000L, result.getJSONObject("card").getJSONObject("totals").getLong("expense"))
    }

    /** 模型判断换了话题时传 reset，上一轮条件全部清空。 */
    @Test
    fun resetDropsPreviousFilters() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, category = "餐饮"), row("2026-11-03", 2000, category = "交通")))
        val previous = JSONObject().put("from", "2026-11-01").put("through", "2026-11-30").put("category", "餐饮")
        val result = AssistantQueryService(store, zone).execute(
            "ledger_summary",
            JSONObject().put("reset", true).put("from", "2026-11-01").put("through", "2026-11-30"),
            previous = previous,
        )
        assertEquals(3000L, result.getJSONObject("card").getJSONObject("totals").getLong("expense"))
    }

    /** 新话题不带 previous，旧条件不会残留。 */
    @Test
    fun newTopicStartsWithEmptyFilters() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, merchant = "美团外卖"), row("2026-11-03", 2000, merchant = "饿了么")))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_summary",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30"),
            previous = null,
        )
        assertEquals(3000L, result.getJSONObject("card").getJSONObject("totals").getLong("expense"))
    }

    /** 空结果是 no_match，卡片不会生成。 */
    @Test
    fun emptyRangeReturnsNoMatch() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000)))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_summary",
            JSONObject().put("from", "2026-09-01").put("through", "2026-09-30"),
        )
        assertEquals("no_match", result.getString("status"))
        assertFalse(result.has("card"))
    }

    /** 写入类工具一律拒绝，账本笔数不变。 */
    @Test
    fun writeToolsAreRejectedAndLedgerUntouched() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000)))
        val service = AssistantQueryService(store, zone)
        val before = count(store)
        for (tool in listOf("ledger_add", "ledger_delete", "ledger_update", "sql_query")) {
            val result = service.execute(tool, JSONObject().put("amount", 999))
            assertEquals("unsupported", result.getString("status"))
        }
        assertEquals(before, count(store))
    }

    @Test fun merchantFiltersExcludePlaceholdersWhileDetailsAndKeywordsKeepThem() = withStore { store ->
        store.merge(listOf(
            row("2026-11-02", 1000, "支付宝扣款"), row("2026-11-03", 2000, "收款方：支付宝扣款"),
            row("2026-11-04", 3000, "付款成功"), row("2026-11-05", 4000, "合成支付宝便利店"),
        ))
        val service = AssistantQueryService(store, zone)
        fun args() = JSONObject().put("from", "2026-11-01").put("through", "2026-11-30")
        fun summary(term: String) = service.execute("ledger_summary", args().put("merchant", term))
        for (term in listOf("支付宝扣款", "扣款", "付款成功")) {
            assertEquals(term, "invalid_filter", summary(term).getString("status"))
        }
        for (term in listOf("支付宝", "合成支付宝便利店")) {
            assertEquals(4000L, summary(term).getJSONObject("card").getJSONObject("totals").getLong("expense"))
        }
        fun details(filters: JSONObject) = service.execute("ledger_list", filters).getJSONObject("card").getJSONArray("rows")
        assertEquals(4, details(args()).length())
        assertEquals(2, details(args().put("keyword", "扣款")).length())
        store.merge(listOf(row("2026-11-06", 5000, "合成支付宝书店")))
        val ambiguous = summary("支付宝")
        assertEquals("needs_clarification", ambiguous.getString("status"))
        val candidates = ambiguous.getJSONArray("candidates")
        assertEquals(listOf("合成支付宝书店", "合成支付宝便利店").sorted(),
            (0 until candidates.length()).map { candidates.getString(it) }.sorted())
    }

    /** 商户有多个匹配时返回候选，不静默选一个。 */
    @Test
    fun ambiguousMerchantReturnsCandidates() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, merchant = "美团外卖"), row("2026-11-03", 2000, merchant = "美团酒店")))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_summary",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30").put("merchant", "美团"),
        )
        assertEquals("needs_clarification", result.getString("status"))
        assertEquals("merchant", result.getString("field"))
        val candidates = result.getJSONArray("candidates")
        assertEquals(2, candidates.length())
        assertTrue((0 until candidates.length()).map { candidates.getString(it) }.containsAll(listOf("美团外卖", "美团酒店")))
    }

    /** 用户点选候选后，选择优先于模型给的模糊词。 */
    @Test
    fun selectionOverridesAmbiguousTerm() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, merchant = "美团外卖"), row("2026-11-03", 2000, merchant = "美团酒店")))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_summary",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30").put("merchant", "美团"),
            previous = null,
            selection = JSONObject().put("filters", JSONObject().put("merchant", "美团外卖")),
        )
        assertEquals("ok", result.getString("status"))
        assertEquals(1000L, result.getJSONObject("card").getJSONObject("totals").getLong("expense"))
    }

    /** 消歧后带 selection 继续原查询。 */
    @Test
    fun selectionContinuesOriginalQuery() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, merchant = "美团外卖"), row("2026-11-03", 2000, merchant = "美团酒店")))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_summary",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30"),
            previous = JSONObject().put("from", "2026-11-01").put("through", "2026-11-30"),
            selection = JSONObject().put("filters", JSONObject().put("merchant", "美团外卖")),
        )
        assertEquals(1000L, result.getJSONObject("card").getJSONObject("totals").getLong("expense"))
    }

    /** 基期没有账单时对比返回 no_match，不编造比例。 */
    @Test
    fun compareWithEmptyBaseReturnsNoMatch() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000)))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_compare",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30")
                .put("baseFrom", "2025-11-01").put("baseThrough", "2025-11-30"),
        )
        assertEquals("no_match", result.getString("status"))
    }

    /** 对比按实际区间回显差额与比例。 */
    @Test
    fun compareReturnsDeltaAndRatio() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 3000), row("2026-10-02", 2000)))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_compare",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30")
                .put("baseFrom", "2026-10-01").put("baseThrough", "2026-10-31")
                .put("metric", "amount"),
        )
        val card = result.getJSONObject("card")
        assertEquals(3000L, card.getLong("current"))
        assertEquals(2000L, card.getLong("base"))
        assertEquals(1000L, card.getLong("delta"))
        assertEquals(0.5, card.getDouble("ratio"), 0.0001)
        assertEquals("higher", card.getString("trend"))
    }

    /** keyword 可在备注中匹配，解决「吃了什么」这类内容查询。 */
    @Test
    fun keywordMatchesNote() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, note = "重庆火锅"), row("2026-11-03", 2000)))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_list",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30").put("keyword", "火锅"),
        )
        val rows = result.getJSONObject("card").getJSONArray("rows")
        assertEquals(1, rows.length())
        assertEquals(1000L, rows.getJSONObject(0).getLong("amount"))
    }

    /** keyword 在商户和分类中同样能命中。 */
    @Test
    fun keywordMatchesMerchantAndCategory() = withStore { store ->
        store.merge(listOf(
            row("2026-11-02", 1000, merchant = "瑞幸咖啡", category = "餐饮/咖啡"),
            row("2026-11-03", 2000, merchant = "地铁", category = "交通"),
        ))
        val service = AssistantQueryService(store, zone)
        fun hit(keyword: String) = service.execute(
            "ledger_list",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30").put("keyword", keyword),
        ).getJSONObject("card").getJSONArray("rows")
        assertEquals(1, hit("瑞幸").length())
        assertEquals(1, hit("交通").length())
    }

    /** % 和 _ 按字面匹配，不能当通配符把整表带出来。 */
    @Test
    fun keywordWildcardIsLiteral() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000), row("2026-11-03", 2000)))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_list",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30").put("keyword", "%"),
        )
        assertEquals("no_match", result.getString("status"))
    }

    /** 渠道占位商户（支付宝支出）仍计入金额，不作为异常记录丢掉。 */
    @Test
    fun placeholderMerchantStillCounted() = withStore { store ->
        store.merge(listOf(
            row("2026-11-02", 2850, merchant = "支付宝支出"),
            row("2026-11-03", 1000, merchant = "河南老式烩面"),
        ))
        val service = AssistantQueryService(store, zone)
        val summary = service.execute(
            "ledger_summary",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30"),
        )
        assertEquals(3850L, summary.getJSONObject("card").getJSONObject("totals").getLong("expense"))
        val rows = service.execute(
            "ledger_list",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30"),
        ).getJSONObject("card").getJSONArray("rows")
        // 当前按普通商户返回；「商户未知」标记留待展示层处理。
        assertTrue((0 until rows.length()).any { rows.getJSONObject(it).getString("merchant") == "支付宝支出" })
    }

    /** 明细最多 20 条，count 是返回行数；总数要看 summary，不能拿它当全部命中。 */
    @Test
    fun listCapsAtTwentyWhileSummaryCountsAll() = withStore { store ->
        store.merge((1..25).map { row("2026-11-%02d".format(it), it * 100L) })
        val service = AssistantQueryService(store, zone)
        val list = service.execute(
            "ledger_list",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30"),
        ).getJSONObject("card")
        assertEquals(20, list.getJSONArray("rows").length())
        assertEquals(20, list.getInt("count"))
        val summary = service.execute(
            "ledger_summary",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30"),
        )
        assertEquals(25, summary.getJSONObject("card").getJSONObject("totals").getInt("expenseCount"))
    }

    /** 按金额排序取出金额最大的几笔，不能按备注列排序。 */
    @Test
    fun listByAmountSortsLargestFirst() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000), row("2026-11-03", 9000), row("2026-11-04", 5000)))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_list",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30")
                .put("sort", "amount").put("limit", 2),
        )
        val rows = result.getJSONObject("card").getJSONArray("rows")
        assertEquals(2, rows.length())
        assertEquals(9000L, rows.getJSONObject(0).getLong("amount"))
        assertEquals(5000L, rows.getJSONObject(1).getLong("amount"))
    }

    /** 待确认账单单独列出，不影响已入账汇总。 */
    @Test
    fun reviewOnlyListsPendingRecords() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000), row("2026-11-03", 2500, state = RecordState.REVIEW)))
        val service = AssistantQueryService(store, zone)
        val pending = service.execute(
            "ledger_list",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30").put("state", "review"),
        )
        val rows = pending.getJSONObject("card").getJSONArray("rows")
        assertEquals(1, rows.length())
        assertEquals("REVIEW", rows.getJSONObject(0).getString("state"))
        val posted = service.execute(
            "ledger_summary",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30"),
        )
        assertEquals(1, posted.getJSONObject("card").getJSONObject("totals").getInt("expenseCount"))
    }

    /** 未知筛选字段被丢弃，不会拼进 SQL。 */
    @Test
    fun unknownArgumentsAreIgnored() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000)))
        val dirty = AssistantQueryService(store, zone).execute(
            "ledger_summary",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30")
                .put("where", "1=1").put("url", "https://example.com"),
        )
        assertEquals("ok", dirty.getString("status"))
        val totals = dirty.getJSONObject("card").getJSONObject("totals")
        assertEquals(1000L, totals.getLong("expense"))
        assertEquals(1, totals.getInt("expenseCount"))
    }

    /** 月度趋势补齐空月份，走势才连续。 */
    @Test
    fun trendFillsEmptyMonths() = withStore { store ->
        store.merge(listOf(row("2026-09-10", 1000), row("2026-11-05", 2000)))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_trend",
            JSONObject().put("from", "2026-09-01").put("through", "2026-11-30").put("groupBy", "month"),
        )
        assertEquals("ok", result.getString("status"))
        val series = result.getJSONObject("card").getJSONArray("series")
        assertEquals(3, series.length())
        assertEquals("2026年9月", series.getJSONObject(0).getString("label"))
        assertEquals(1000L, series.getJSONObject(0).getLong("expense"))
        assertEquals(0L, series.getJSONObject(1).getLong("expense"))
        assertEquals(2000L, series.getJSONObject(2).getLong("expense"))
    }

    /** 按周分组以周一为边界，首尾不完整的周也各占一个桶。 */
    @Test
    fun trendGroupsByWeek() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000), row("2026-11-10", 2000)))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_trend",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-15").put("groupBy", "week"),
        )
        val series = result.getJSONObject("card").getJSONArray("series")
        assertEquals(3, series.length())
        assertEquals("2026-10-26", series.getJSONObject(0).getString("from"))
        assertEquals(1000L, series.getJSONObject(1).getLong("expense"))
        assertEquals(2000L, series.getJSONObject(2).getLong("expense"))
    }

    /** 「最近 7 天」按含今天往前数，不落到更早的账单。 */
    @Test
    fun recentDaysIncludesTodayOnly() = withStore { store ->
        val today = LocalDate.now(zone)
        store.merge(listOf(row(today.toString(), 1000), row(today.minusDays(10).toString(), 2000)))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_summary",
            JSONObject().put("days", 7),
        )
        assertEquals(1000L, result.getJSONObject("card").getJSONObject("totals").getLong("expense"))
    }

    /** 「上季度」按自然季度取上一整季。 */
    @Test
    fun lastQuarterResolvesToPreviousQuarter() = withStore { store ->
        val today = LocalDate.now(zone)
        val quarterStart = LocalDate.of(today.year, ((today.monthValue - 1) / 3) * 3 + 1, 1)
        val lastStart = quarterStart.minusMonths(3)
        store.merge(listOf(row(lastStart.plusDays(10).toString(), 5000), row(quarterStart.toString(), 1000)))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_summary",
            JSONObject().put("period", "last_quarter"),
        )
        assertEquals(5000L, result.getJSONObject("card").getJSONObject("totals").getLong("expense"))
    }

    /** 「5月1日到5日」省略年份时，落到最近一次发生的年份。 */
    @Test
    fun monthDayRangeInfersYear() = withStore { store ->
        val today = LocalDate.now(zone)
        val year = if (LocalDate.of(today.year, 5, 1).isAfter(today)) today.year - 1 else today.year
        store.merge(listOf(row("$year-05-03", 1000), row("${year - 1}-05-03", 2000)))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_summary",
            JSONObject().put("from", "05-01").put("through", "05-05"),
        )
        assertEquals(1000L, result.getJSONObject("card").getJSONObject("totals").getLong("expense"))
    }

    /** 排除词在商户、分类和备注中生效，一级分类能连带排除子类。 */
    @Test
    fun excludeTermsRemoveMatchingRecords() = withStore { store ->
        store.merge(listOf(
            row("2026-11-02", 1000, merchant = "海底捞", category = "餐饮"),
            row("2026-11-03", 2000, merchant = "退款", category = "餐饮"),
            row("2026-11-04", 3000, category = "交通/地铁"),
        ))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_summary",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30")
                .put("exclude", JSONArray().put("退款").put("交通")),
        )
        val totals = result.getJSONObject("card").getJSONObject("totals")
        assertEquals(1000L, totals.getLong("expense"))
        assertEquals(1, totals.getInt("expenseCount"))
    }

    /** 排除条件随 carry 进入下一轮追问。 */
    @Test
    fun excludeCarriesIntoFollowUp() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, merchant = "海底捞"), row("2026-11-03", 2000, merchant = "退款")))
        val service = AssistantQueryService(store, zone)
        val first = service.execute(
            "ledger_summary",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30")
                .put("exclude", JSONArray().put("退款")),
        )
        val carry = first.getJSONObject("card").getJSONObject("detail").getJSONObject("carry")
        val second = service.execute("ledger_summary", JSONObject(), previous = carry)
        assertEquals(1000L, second.getJSONObject("card").getJSONObject("totals").getLong("expense"))
    }

    private fun count(store: LedgerStore): Int =
        store.readableDatabase.rawQuery("SELECT COUNT(*) FROM records", null).use { it.moveToFirst(); it.getInt(0) }
}
