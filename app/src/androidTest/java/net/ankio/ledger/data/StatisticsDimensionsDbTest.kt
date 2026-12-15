package net.ankio.ledger.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDateTime
import java.time.ZoneId

@RunWith(AndroidJUnit4::class)
class StatisticsDimensionsDbTest {
    private val first = "2024-02-29"
    private val last = "2024-03-01"

    private fun withStore(test: (LedgerStore, LedgerReadView) -> Unit) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "statistics-dimensions-${System.nanoTime()}.db"
        val store = LedgerStore(context, name)
        try {
            test(store, LedgerReadView(store))
        } finally {
            store.close()
            context.deleteDatabase(name)
        }
    }

    private fun time(date: String, clock: String = "00:00") =
        LocalDateTime.parse("${date}T$clock").atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun row(
        db: SQLiteDatabase, uid: String, amount: Long, at: Long = time(first, "07:00"),
        direction: String = "EXPENSE", category: String = "餐饮", state: String = "POSTED",
        required: Boolean = false, merchant: String = "合成商家", merchantKey: String? = null,
        account: String? = null,
    ) {
        db.execSQL(
            """INSERT INTO records(uid,source,origin,raw_text,received_at,amount,direction,merchant,category,
                occurred_at,reliable,time_explicit,state,reason,note,requires_reimbursement,account_uid)
                VALUES(?,'MANUAL','manual','合成原始证据',?,?,?,?,?,?,1,1,?,'','',?,?)""",
            arrayOf<Any?>(uid, at, amount, direction, merchant, category, at, state, if (required) 1 else 0, account),
        )
        if (merchantKey != null) {
            db.execSQL("INSERT INTO record_origin VALUES(?,'MANUAL','LOCAL',1,1,?)", arrayOf(uid, merchantKey))
        }
    }

    private fun JSONObject.rows(key: String): List<JSONObject> = getJSONArray(key).let { rows ->
        List(rows.length()) { rows.getJSONObject(it) }
    }

    private fun byDirection(summary: JSONObject, field: String, direction: String = "EXPENSE") =
        summary.rows(field).filter { it.getString("direction") == direction }.associateBy { it.getString("key") }

    private fun query(
        drill: StatisticsReadQuery.Drill? = null, direction: String = "EXPENSE", reimbursement: String = "",
    ) = StatisticsReadQuery(first, last, reimbursement, direction, drill, null, "fixture-v1")

    @Test fun oldCursorIsRejectedAtCommitBeforeTheAppRevisionChanges() = withStore { store, view ->
        // 用固定的应用版本刻意保留 SQLite COMMIT 与应用通知之间的窗口。
        val appRevision = 7L
        val db = store.writableDatabase
        db.disableWriteAheadLogging()
        for (wal in listOf(false, true)) {
            if (wal) assertTrue(db.enableWriteAheadLogging())
            val old = store.statisticsRevision(appRevision).token
            assertEquals(old, store.statisticsRevision(appRevision).token)
            db.beginTransaction()
            try {
                row(db, "rolled-back-$wal", 100)
            } finally {
                db.endTransaction()
            }
            assertEquals(old, store.statisticsRevision(appRevision).token)

            val request = query().copy(cursor = StatisticsReadQuery.Cursor(time(last), Long.MAX_VALUE), expectedRevision = old)
            var queried = false
            row(db, "committed-$wal", 100)
            val expired = request.readVersioned({ store.statisticsRevision(appRevision).token }) {
                queried = true
                view.statisticsDimensionRecords(request)
            }
            assertTrue(expired.getBoolean("reset"))
            assertFalse(expired.has("records"))
            assertFalse(queried)
            val current = store.statisticsRevision(appRevision).token
            val fresh = request.copy(expectedRevision = current)
            assertTrue(fresh.readVersioned({ store.statisticsRevision(appRevision).token }) {
                view.statisticsDimensionRecords(fresh)
            }.rows("records").any { it.getString("uid") == "committed-$wal" })
            val changedDuringRead = fresh.readVersioned({ store.statisticsRevision(appRevision).token }) {
                val page = view.statisticsDimensionRecords(fresh)
                row(db, "changed-during-read-$wal", 100)
                page
            }
            assertTrue(changedDuringRead.getBoolean("reset"))
            assertFalse(changedDuringRead.has("records"))
        }
        val beforeClose = store.statisticsRevision(appRevision).token
        val beforeAppChange = store.statisticsRevision(appRevision + 1).token
        assertNotEquals(beforeClose, beforeAppChange)
        store.close()
        assertNotEquals(beforeAppChange, store.statisticsRevision(appRevision + 1).token)
    }

    private fun assertGroupMatchesPage(
        view: LedgerReadView, group: JSONObject, expectedUids: Set<String>, reimbursement: String = "",
    ) {
        val drill = group.getJSONObject("drill")
        val page = view.statisticsDimensionRecords(query(StatisticsReadQuery.Drill(drill.getString("type"),
            drill.getString("key")), group.getString("direction"), reimbursement))
        val rows = page.rows("records")
        assertEquals(expectedUids, rows.map { it.getString("uid") }.toSet())
        assertEquals(group.getInt("count"), rows.size)
        assertEquals(group.getLong("amount"), rows.sumOf { it.getLong("statisticalAmountCents") })
        assertFalse(page.toString().contains("合成原始证据"))
    }

    @Test fun localBucketsAndDimensionsUseTheSameFilteredNetAmounts() = withStore { store, view ->
        val db = store.writableDatabase
        row(db, "before", 9_999, time(first) - 1)
        row(db, "netZero", 0, time(first), required = true)
        row(db, "negative", -100, time(last) - 1, required = true)
        row(db, "march", 1_000, time(last))
        row(db, "receipt", 900, time(last, "15:00"), direction = "INCOME", required = true)
        row(db, "fullyRepaid", 500, direction = "INCOME", required = true)
        db.execSQL("""INSERT INTO reimbursement_repayments VALUES
            ('split','fixture','receipt',300,1,''),('full','fixture','fullyRepaid',500,1,'')""")
        val fromAccount = store.saveAccount(LedgerAccount(name = "合成转出账户", amountCents = 10_000))
        val toAccount = store.saveAccount(LedgerAccount(name = "合成转入账户", amountCents = 0))
        AccountTransfers(store).save(AccountTransfer(
            fromUid = fromAccount.uid, toUid = toAccount.uid, amountCents = 9_999, occurredAt = time(first, "07:00"),
        ))
        row(db, "review", 9_999, state = "REVIEW", required = true)
        row(db, "deleted", 9_999, required = true)
        db.execSQL("INSERT INTO record_deletions SELECT id,9223372036854775807 FROM records WHERE uid='deleted'")
        row(db, "after", 9_999, time("2024-03-02"))

        val summary = view.statistics(first, last, true, "")
        val totals = summary.getJSONObject("totals")
        assertEquals(900L, totals.getLong("expense"))
        assertEquals(3, totals.getInt("expenseCount"))
        assertEquals(600L, totals.getLong("income"))
        assertEquals(1, totals.getInt("incomeCount"))
        assertEquals(mapOf("2024-02" to -100L, "2024-03" to 1_000L),
            byDirection(summary, "buckets").mapValues { it.value.getLong("amount") })
        assertEquals(mapOf(first to 2, last to 1), byDirection(summary, "dailyBuckets").mapValues { it.value.getInt("count") })
        assertGroupMatchesPage(view, byDirection(summary, "hours").getValue("0"), setOf("netZero", "march"))
        assertGroupMatchesPage(view, byDirection(summary, "weekdays").getValue("4"), setOf("netZero", "negative"))
        assertGroupMatchesPage(view, byDirection(summary, "amountBands").getValue("zero"), setOf("netZero"))
        assertGroupMatchesPage(view, byDirection(summary, "amountBands").getValue("negative"), setOf("negative"))
        val required = view.statistics(first, last, false, "required")
        assertEquals(listOf(first), byDirection(required, "buckets").keys.toList())
        assertGroupMatchesPage(view, byDirection(required, "amountBands", "INCOME").getValue("under10"),
            setOf("receipt"), "required")
        assertEquals(setOf("march"), view.statisticsDimensionRecords(query(reimbursement = "notRequired"))
            .rows("records").map { it.getString("uid") }.toSet())
        val allDetails = view.statisticsDimensionRecords(query(direction = "")).rows("records")
        assertEquals(listOf("receipt", "march", "negative", "netZero"), allDetails.map { it.getString("uid") })
    }

    @Test fun merchantAccountAndCategoryDrillsKeepIdentitiesAndArchivedRecords() = withStore { store, view ->
        val db = store.writableDatabase
        store.addCategory(CustomCategory("会员", net.ankio.ledger.core.Direction.EXPENSE))
        store.addCategory(CustomCategory("茶点", net.ankio.ledger.core.Direction.EXPENSE, "会员"))
        store.setCategoryDisabled(net.ankio.ledger.core.Direction.EXPENSE, "会员/茶点", true)
        db.execSQL("""INSERT INTO accounts(uid,name,description,amount,kind,type) VALUES
            ('walletA','同名账户','',0,'cash','ASSET'),('walletB','同名账户','',0,'cash','ASSET')""")
        row(db, "root", 120, category = "会员", merchantKey = "Shop:A", account = "walletA")
        row(db, "archived", 500, category = "会员/茶点", merchantKey = "Shop:B", account = "walletB")
        row(db, "slashRoot", 40, category = "会员/通讯", merchant = "  备用商家\t")
        row(db, "slashChild", 80, category = "会员/通讯/话费", merchant = "备用商家")
        row(db, "blank", 60, category = "未收录分类", merchant = "\t　 ")

        val summary = view.statistics(first, last, false, "")
        val merchants = byDirection(summary, "merchants")
        assertEquals("合成商家", merchants.getValue("merchant:Shop:A").getString("label"))
        assertEquals("合成商家", merchants.getValue("merchant:Shop:B").getString("label"))
        assertEquals("未填写商家", merchants.getValue("unfilled").getString("label"))
        assertGroupMatchesPage(view, merchants.getValue("merchant:Shop:A"), setOf("root"))
        assertGroupMatchesPage(view, merchants.getValue("merchant:Shop:B"), setOf("archived"))
        assertGroupMatchesPage(view, merchants.getValue("text:备用商家"), setOf("slashRoot", "slashChild"))
        assertGroupMatchesPage(view, merchants.getValue("unfilled"), setOf("blank"))
        val accounts = byDirection(summary, "accounts")
        assertEquals("同名账户", accounts.getValue("account:walletA").getString("label"))
        assertEquals("同名账户", accounts.getValue("account:walletB").getString("label"))
        assertEquals("未知账户", accounts.getValue("unknown").getString("label"))
        assertGroupMatchesPage(view, accounts.getValue("account:walletA"), setOf("root"))
        assertGroupMatchesPage(view, accounts.getValue("account:walletB"), setOf("archived"))
        assertGroupMatchesPage(view, accounts.getValue("unknown"), setOf("slashRoot", "slashChild", "blank"))

        val categories = summary.rows("categories").associate { it.getString("name") to it.getInt("count") }
        assertEquals(mapOf("会员" to 2, "会员/通讯" to 2, "未收录分类" to 1), categories)
        fun categoryUids(type: String, key: String) = view.statisticsDimensionRecords(query(StatisticsReadQuery.Drill(type, key)))
            .rows("records").map { it.getString("uid") }.toSet()
        assertEquals(setOf("root", "archived"), categoryUids("categoryTree", "会员"))
        assertEquals(setOf("root"), categoryUids("categoryExact", "会员"))
        assertEquals(setOf("archived"), categoryUids("categoryExact", "会员/茶点"))
        assertEquals(setOf("slashRoot", "slashChild"), categoryUids("categoryTree", "会员/通讯"))
        assertEquals(setOf("slashRoot"), categoryUids("categoryExact", "会员/通讯"))
        assertEquals(setOf("blank"), categoryUids("categoryExact", "未收录分类"))
    }

    @Test fun amountBandsUseExactBoundariesAndPageFilteredRowsWithEqualTimestamps() = withStore { store, view ->
        val db = store.writableDatabase
        val amounts = listOf(-1L, 0L, 1L, 999L, 1_000L, 9_999L, 10_000L, 49_999L, 50_000L, 99_999L)
        db.beginTransaction()
        try {
            amounts.forEachIndexed { index, amount -> row(db, "edge-$index", amount) }
            repeat(201) { index ->
                row(db, "large-$index", 100_000L + index, required = true)
                row(db, "other-$index", 100_000L + index)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        val all = view.statistics(first, last, false, "")
        assertEquals(mapOf("negative" to 1, "zero" to 1, "under10" to 2, "10to100" to 2,
            "100to500" to 2, "500to1000" to 2, "atLeast1000" to 402),
            byDirection(all, "amountBands").mapValues { it.value.getInt("count") })
        val required = view.statistics(first, last, false, "required")
        assertEquals(201, byDirection(required, "amountBands").getValue("atLeast1000").getInt("count"))
        assertEquals(6, required.rows("top").size)
        val request = query(StatisticsReadQuery.Drill("amountBand", "atLeast1000"), reimbursement = "required")
        val page = request.readVersioned({ "fixture-v1" }) { view.statisticsDimensionRecords(request) }
        assertEquals("fixture-v1", page.getString("revision"))
        assertEquals(200, page.rows("records").size)
        assertTrue(page.getBoolean("hasMore"))
        val cursor = page.getJSONObject("nextCursor")
        val continuation = request.copy(cursor = StatisticsReadQuery.Cursor(cursor.getLong("occurredAt"), cursor.getLong("id")))
        val tail = continuation.readVersioned({ "fixture-v1" }) { view.statisticsDimensionRecords(continuation) }
        assertFalse(tail.getBoolean("hasMore"))
        assertTrue(tail.isNull("nextCursor"))
        val rows = page.rows("records") + tail.rows("records")
        assertEquals((200 downTo 0).map { "large-$it" }, rows.map { it.getString("uid") })
        val reset = continuation.readVersioned({ "fixture-v2" }) { error("过期请求不应查询数据库") }
        assertTrue(reset.getBoolean("reset"))
        assertFalse(reset.has("records"))
    }
}
