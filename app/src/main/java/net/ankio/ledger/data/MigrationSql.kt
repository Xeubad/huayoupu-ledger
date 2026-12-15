package net.ankio.ledger.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject

// 接入时复用 Store 的账单编码。侧表、历史、报销、来源隔离和变更日志须使用同一连接写入。
internal interface MigrationStoreAdapter {
    fun recordValues(row: LedgerRecord): ContentValues
    fun writeRelated(db: SQLiteDatabase, plan: ImportPlan)
}

internal class MigrationSql(private val db: SQLiteDatabase, private val store: MigrationStoreAdapter) : MigrationDatabase {
    companion object {
        fun createSchema(db: SQLiteDatabase) {
            db.execSQL("""CREATE TABLE IF NOT EXISTS migration_pending(
                singleton INTEGER PRIMARY KEY CHECK(singleton=1), batch TEXT NOT NULL, snapshot TEXT NOT NULL)""")
            db.execSQL("""CREATE TABLE IF NOT EXISTS migration_receipts(
                source_hash TEXT PRIMARY KEY NOT NULL, batch TEXT UNIQUE NOT NULL, report TEXT NOT NULL, checksum TEXT NOT NULL)""")
            db.execSQL("""CREATE TABLE IF NOT EXISTS migration_entities(
                kind TEXT NOT NULL, source_uid TEXT NOT NULL, content_hash TEXT NOT NULL,
                target_uid TEXT NOT NULL, batch TEXT NOT NULL, PRIMARY KEY(kind,source_uid,content_hash))""")
        }
    }

    // 日志和回执必须能装入 Android 游标窗口。过大时在提交之前失败。
    private fun bounded(text: String): String {
        require(text.toByteArray().size <= 512 * 1024)
        return text
    }

    override fun pending(): String? = db.rawQuery("SELECT snapshot FROM migration_pending WHERE singleton=1", null).use {
        if (it.moveToFirst()) it.getString(0) else null
    }

    override fun prepare(snapshot: String) {
        check(!db.inTransaction())
        val saved = RecoverySnapshot.decode(snapshot)
        check(receipt(saved.source) == null)
        db.insertOrThrow("migration_pending", null, ContentValues().apply {
            put("singleton", 1)
            put("batch", saved.batch)
            put("snapshot", bounded(snapshot))
        })
    }

    override fun clearPending(batch: String) {
        check(!db.inTransaction())
        check(db.delete("migration_pending", "singleton=1 AND batch=?", arrayOf(batch)) == 1)
    }

    override fun receipt(source: String): MigrationReport? = db.rawQuery(
        "SELECT batch,report,checksum FROM migration_receipts WHERE source_hash=?", arrayOf(source)
    ).use { cursor ->
        if (!cursor.moveToFirst()) return@use null
        val json = cursor.getString(1)
        check((source + json).toByteArray().migrationHash() == cursor.getString(2))
        MigrationReport(json).also { check(it.batchId == cursor.getString(0) && it.status == "COMMITTED") }
    }

    override fun transaction(block: () -> Unit) {
        check(!db.inTransaction())
        db.beginTransaction()
        try {
            block()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun verifyPending(plan: ImportPlan) {
        check(db.inTransaction() && plan.canApply)
        val saved = RecoverySnapshot.decode(checkNotNull(pending()))
        check(saved.batch == plan.batchId && saved.source == plan.sourceHash)
    }

    override fun write(plan: ImportPlan) {
        verifyPending(plan)
        for (balance in plan.accountPlans) {
            check(balance.confirmed)
            if (balance.basis == "SKIP") continue
            val row = JSONObject(plan.expected.getValue(MigrationKey("account", balance.uid)))
            val after = requireNotNull(balance.afterCents)
            check(row.integer("amountCents") == after && row.getString("type") == balance.kind)
            val prior = AccountPostings.account(db, balance.uid)
            if (balance.beforeCents == null) {
                check(prior == null && balance.basis in setOf("MANUAL", "SNAPSHOT"))
                db.insertOrThrow("accounts", null, ContentValues().apply {
                    put("uid", balance.uid)
                    put("name", row.getString("name"))
                    put("description", row.getString("description"))
                    put("amount", maxOf(0L, after))
                    put("balance_adjustment", minOf(0L, after))
                    put("kind", row.getString("kind"))
                    put("type", balance.kind)
                    put("included_in_assets", if (row.getBoolean("includedInAssets")) 1 else 0)
                })
            } else {
                check(balance.basis == "DELTA" && prior?.first == balance.beforeCents && prior.second.name == balance.kind)
                AccountPostings.adjust(db, balance.uid, balance.deltaCents)
            }
            check(AccountPostings.account(db, balance.uid) == (after to AccountType.valueOf(balance.kind)))
        }
        val records by lazy {
            ArchiveManifest.decode(plan.source.manifest().getJSONObject("ledger")).first.records.associateBy { it.uid }
        }
        // 账户使用最终快照或一次净变化，账单和转账仅持久化已核对的影响值。
        for (entity in plan.entities) {
            if (entity.action !in setOf("INSERT", "UPDATE")) continue
            val uid = requireNotNull(entity.targetUid)
            val raw = plan.expected.getValue(MigrationKey(entity.kind, uid))
            when (entity.kind) {
                "record" -> {
                    val row = JSONObject(raw)
                    val record = records.getValue(entity.sourceUid)
                    check(record.uid == uid)
                    val values = store.recordValues(record.copy(id = 0, duplicateId = null, accountUid = row.textOrNull("accountUid")))
                    values.put("manual_merchant", 0)
                    if (entity.action == "INSERT") MerchantKnowledge.insert(db, record, values, WriteKind.MIGRATION, false)
                    else {
                        check(record.bill.refund != null)
                        check(db.update("records", values,
                            "uid=? AND NOT EXISTS(SELECT 1 FROM record_deletions WHERE record_id=records.id)", arrayOf(uid)) == 1)
                        MerchantKnowledge.markMigrated(db, uid)
                    }
                }
                "transfer" -> {
                    check(entity.action == "INSERT")
                    insertTransfer(JSONObject(raw))
                }
                "channelDefaultAccounts" -> AccountPostings.setChannelDefault(db, uid, JSONArray("[$raw]").getString(0))
                "config" -> if (uid == "defaultAccountUid") AccountPostings.setDefault(db, JSONArray("[$raw]").getString(0))
            }
        }
        store.writeRelated(db, plan.forRelatedWrites())
    }

    // 关联表按原序号追加，提交前仍以完整历史对账，避免重复插入旧事件及其截图。
    private fun ImportPlan.forRelatedWrites(): ImportPlan {
        val updates = entities.filter { it.kind == "histories" && it.action == "UPDATE" }
        if (updates.isEmpty()) return this
        val previous = target.copyData().getJSONObject("histories")
        val writes = expected.toMutableMap()
        for (entity in updates) {
            val key = MigrationKey("histories", entity.sourceUid)
            val prefixSize = previous.getJSONArray(key.uid).length()
            val events = JSONArray(expected.getValue(key))
            check(prefixSize in 1 until events.length())
            val tail = JSONArray()
            for (index in prefixSize until events.length()) tail.put(events.getJSONObject(index))
            writes[key] = canonicalJson(tail)
        }
        return ImportPlan(source, target, decisions, mode, entities, accountPlans, blockers, decisionHash, writes)
    }

    private fun insertTransfer(row: JSONObject) {
        val amount = row.integer("amountCents")
        val from = row.getString("fromUid")
        val to = row.getString("toUid")
        check(from != to && amount > 0)
        val outgoing = AccountTransfers.effect(checkNotNull(AccountPostings.account(db, from)).second, amount, true)
        val incoming = AccountTransfers.effect(checkNotNull(AccountPostings.account(db, to)).second, amount, false)
        check(row.integer("fromEffect") == outgoing && row.integer("toEffect") == incoming)
        db.insertOrThrow("account_transfers", null, ContentValues().apply {
            put("uid", row.getString("uid"))
            put("from_uid", from)
            put("to_uid", to)
            put("amount", amount)
            put("occurred_at", row.integer("occurredAt"))
            put("note", row.getString("note"))
            put("from_effect", outgoing)
            put("to_effect", incoming)
        })
    }

    override fun finish(plan: ImportPlan, report: MigrationReport) {
        verifyPending(plan)
        check(report.batchId == plan.batchId && report.status == "COMMITTED")
        for (entity in plan.entities) {
            if (entity.action == "SKIP") continue
            val target = requireNotNull(entity.targetUid)
            val existing = db.rawQuery("""SELECT target_uid FROM migration_entities
                WHERE kind=? AND source_uid=? AND content_hash=?""",
                arrayOf(entity.kind, entity.sourceUid, entity.contentHash)).use { if (it.moveToFirst()) it.getString(0) else null }
            if (existing != null) {
                check(existing == target && entity.action in setOf("DUPLICATE", "MAP"))
                continue
            }
            db.insertOrThrow("migration_entities", null, ContentValues().apply {
                put("kind", entity.kind)
                put("source_uid", entity.sourceUid)
                put("content_hash", entity.contentHash)
                put("target_uid", target)
                put("batch", plan.batchId)
            })
        }
        db.insertOrThrow("migration_receipts", null, ContentValues().apply {
            put("source_hash", plan.sourceHash)
            put("batch", plan.batchId)
            put("report", bounded(report.json))
            put("checksum", (plan.sourceHash + report.json).toByteArray().migrationHash())
        })
    }
}
