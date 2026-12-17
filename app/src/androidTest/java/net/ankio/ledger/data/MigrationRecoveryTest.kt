package net.ankio.ledger.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MigrationRecoveryTest {
    @Test fun legacyDefaultsAndRefundTailSurviveSqlRoundTrip() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val account = "00000000-0000-0000-0000-000000000001"
        val uid = "00000000-0000-0000-0000-000000000006"
        // v7 没有 includedInAssets，旧流水可缺 identities。默认账户由数据库回读时推导。
        val ledger = JSONObject("""{
            "format":"simple-ledger","version":7,
            "channels":{"ocr":false,"sms":false,"page":false,"notification":false},
            "accounts":[{"uid":"$account","name":"合成资产","description":"","kind":"custom","amountCents":80000,"type":"ASSET"}],
            "customCategories":{"expense":[],"income":[]},"channelDefaultAccounts":{},
            "records":[{"uid":"$uid","source":"MANUAL","origin":"synthetic","text":"","receivedAt":1700000006000,
              "amount":9000,"direction":"EXPENSE","merchant":"合成甲","occurredAt":1700000006000,"category":"餐饮",
              "transactionId":"synthetic-refund","reliable":true,"timeExplicit":true,"state":"POSTED","reason":"",
              "note":"","tags":[],"requiresReimbursement":false,"accountUid":"$account","accountEffect":-9000,
              "refund":{"provider":"wechat","originalAmountCents":10000,"refundedCents":1000,"mode":"cumulative"}}]
        }""")
        val events = JSONArray()
        ledger.put("histories", JSONObject().put(uid, events))
        fun append(total: Long, id: String?, amount: Long?) {
            val seq = events.length() + 1
            events.put(LedgerBackup.historyJson(RecordCaptureHistory(seq, 1700000010000L + seq,
                if (id == null) "payment" else "partial_refund", 10000L - total, total, "合成", false,
                if (id == null) "cumulative" else "single", id, amount)))
        }
        append(0, null, null)
        append(1000, "A", 1000)
        SQLiteDatabase.create(null).use { db ->
            val name = "synthetic-migration.db"
            LedgerStore(context, name).onCreate(db)
            MigrationSql.createSchema(db)
            val sql = MigrationSql(db, MigrationRelated(MigrationFiles(MigrationSnapshot(context, name, db), null)))
            val target = JSONObject()
            fun apply(choices: List<Resolution>) {
                val raw = JSONObject().put("ledger", ledger).put("merchantIcons", JSONObject()).toString()
                val preview = ImportPreview("simple-ledger", 7, raw.toByteArray().migrationHash(), emptyMap(), emptyList(), verified = raw)
                val plan = MigrationPlanner.planImport(preview, TargetSnapshot(7, JSONObject(target.toString())), choices)
                assertTrue(plan.blockers.toString(), plan.canApply)
                sql.prepare(RecoverySnapshot(JSONObject().put("batch", plan.batchId).put("source", plan.sourceHash)
                    .put("config", "模拟").put("original", JSONObject()).put("added", JSONObject())
                    .put("before", "old").put("after", "new").put("databaseBefore", "old")).encode())
                sql.transaction {
                    sql.write(plan)
                    sql.finish(plan, MigrationReport.result("COMMITTED", "通过", plan))
                }
                sql.clearPending(plan.batchId)
                val records = MigrationRecordCodec.encode(db.migrationQuery("SELECT * FROM records", read = MigrationRecordCodec::read))
                assertEquals(plan.expected.getValue(MigrationKey("record", uid)), canonicalJson(records.getJSONObject(0)))
                assertEquals(1, db.migrationQuery("SELECT included_in_assets FROM accounts") { it.getInt(0) }.single())
                assertEquals(account, AccountPostings.defaultUid(db))
                target.put("records", records).put("defaultAccountUid", account)
                    .put("accounts", JSONArray().put(JSONObject(plan.expected.getValue(MigrationKey("account", account)))))
                    .put("histories", JSONObject().put(uid, JSONArray(events.toString())))
            }
            apply(listOf(Resolution("account", account, "SNAPSHOT", cents = 80000)))
            ledger.rows("records").single().put("amount", 7000).put("accountEffect", -7000)
                .getJSONObject("refund").put("refundedCents", 3000)
            append(3000, "B", 2000)
            apply(listOf(Resolution("record", uid, "UPDATE"), Resolution("account", account, "DELTA", cents = 2000)))
            assertEquals(82000L, AccountPostings.account(db, account)?.first)
            assertEquals(listOf("A", "B"), db.migrationQuery(
                "SELECT refund_id FROM capture_history WHERE refund_id IS NOT NULL ORDER BY sequence") { it.getString(0) })
        }
    }

    private val store = object : MigrationStoreAdapter {
        override fun recordValues(row: LedgerRecord): ContentValues = error("样例无账单")
        override fun writeRelated(db: SQLiteDatabase, plan: ImportPlan) {
            check(db.inTransaction() && plan.entities.all { it.kind in setOf("transfer", "account") })
        }
        override fun screenshotHash(recordId: Long, sequence: Int): String? = null
    }

    private fun transferPlan(): ImportPlan {
        val entities = listOf(MigrationEntity("account", "a", "a", "a-hash", "MAP"),
            MigrationEntity("account", "b", "b", "b-hash", "INSERT"),
            MigrationEntity("transfer", "t", "t", "t-hash", "INSERT"))
        val accounts = listOf(MigrationBalance("a", "ASSET", 50000, -3000, 47000, "DELTA", true),
            MigrationBalance("b", "LIABILITY", null, -3000, -900, "SNAPSHOT", true))
        val expected = mapOf(
            MigrationKey("account", "a") to """{"uid":"a","type":"ASSET","amountCents":47000}""",
            MigrationKey("account", "b") to """{"uid":"b","type":"LIABILITY","name":"乙","description":"","kind":"卡","amountCents":-900,"includedInAssets":true}""",
            MigrationKey("transfer", "t") to """{"uid":"t","fromUid":"a","toUid":"b","amountCents":3000,"occurredAt":123,"note":"","fromEffect":-3000,"toEffect":-3000}""")
        val preview = ImportPreview("simple-ledger", 10, "source", emptyMap(), emptyList())
        return ImportPlan(preview, TargetSnapshot(7, JSONObject()), emptyList(), "MERGE", entities, accounts,
            emptyList(), "confirmed", expected)
    }

    @Test fun rollbackThenRetryKeepsBothLegsAndReceiptAtomic() {
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("""CREATE TABLE accounts(uid TEXT PRIMARY KEY, name TEXT, description TEXT,
                amount INTEGER CHECK(amount>=0), kind TEXT, type TEXT, balance_adjustment INTEGER, included_in_assets INTEGER)""")
            db.execSQL("INSERT INTO accounts(uid,type,amount,balance_adjustment) VALUES('a','ASSET',50000,0)")
            AccountTransfers.createSchema(db)
            MigrationSql.createSchema(db)
            val sql = MigrationSql(db, store)
            val plan = transferPlan()
            val snapshot = RecoverySnapshot(JSONObject().put("batch", plan.batchId).put("source", plan.sourceHash)
                .put("config", "模拟").put("original", JSONObject()).put("added", JSONObject())
                .put("before", "old").put("after", "new").put("databaseBefore", "old")).encode()
            sql.prepare(snapshot)
            val report = MigrationReport.result("COMMITTED", "通过", plan)
            fun commit(fail: Boolean) = sql.transaction {
                sql.write(plan)
                sql.finish(plan, report)
                if (fail) error("模拟回执写入后故障")
            }
            assertEquals("模拟回执写入后故障", runCatching { commit(true) }.exceptionOrNull()?.message)
            assertEquals(snapshot, sql.pending())
            assertNull(sql.receipt(plan.sourceHash))
            assertEquals(50000L, AccountPostings.account(db, "a")?.first)
            assertNull(AccountPostings.account(db, "b"))
            commit(false)
            assertEquals(47000L, AccountPostings.account(db, "a")?.first)
            assertEquals(-900L, AccountPostings.account(db, "b")?.first)
            db.rawQuery("SELECT from_effect,to_effect FROM account_transfers", null).use {
                assertTrue(it.moveToFirst())
                assertEquals(-3000L, it.getLong(0))
                assertEquals(-3000L, it.getLong(1))
                assertFalse(it.moveToNext())
            }
            assertEquals(report.json, MigrationSql(db, store).receipt(plan.sourceHash)?.json)
            assertEquals(snapshot, sql.pending())
            sql.clearPending(plan.batchId)
            assertNull(sql.pending())
            db.execSQL("UPDATE migration_receipts SET checksum='broken'")
            assertTrue(runCatching { sql.receipt(plan.sourceHash) }.isFailure)
        }
    }
}
