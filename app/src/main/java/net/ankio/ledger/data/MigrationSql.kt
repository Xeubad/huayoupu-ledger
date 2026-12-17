package net.ankio.ledger.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject

// 接入时复用 Store 的账单编码。侧表、历史、报销、来源隔离和变更日志须使用同一连接写入。
internal interface MigrationStoreAdapter {
    fun recordValues(row: LedgerRecord): ContentValues
    fun writeRelated(db: SQLiteDatabase, plan: ImportPlan)
    fun screenshotHash(recordId: Long, sequence: Int): String?
}

// 追加历史的纯裁尾：存储前缀逐条核对（含截图哈希），只返回合并尾部供一次性落库。
// 备份、合成行与数据库回读对同一空值的表达不同（缺键或 JSON null），比较前统一归一。
internal fun normalizedHistoryRow(row: JSONObject): JSONObject = JSONObject(row.toString()).apply {
    for (name in namesSet().toList()) if (isNull(name)) remove(name)
}

internal fun appendHistoryTail(
    targetUid: String,
    stored: List<JSONObject>,
    full: JSONArray,
    expectedPrefix: Int? = null,
): String {
    check(stored.size <= full.length()) { "本地历史比计划前缀更长：$targetUid" }
    check(stored.size != full.length()) { "追加历史没有可写入的尾部：$targetUid" }
    val basePrefix = (0 until full.length()).firstOrNull {
        isFormalCaptureHistory(full.getJSONObject(it).getString("kind")).not()
    } ?: full.length()
    // 本地前缀本身可能含旧版事件；已存条数多于正式前缀时仍逐条核对，避免把已存储的事件当尾部追加。
    val prefixSize = expectedPrefix ?: if (stored.size > basePrefix) stored.size else basePrefix
    check(stored.size == prefixSize) { "本地历史前缀条数已变化：$targetUid" }
    for (index in 0 until prefixSize) {
        check(canonicalJson(normalizedHistoryRow(full.getJSONObject(index))) ==
            canonicalJson(normalizedHistoryRow(stored[index]))) {
            "目标历史前缀已变化：$targetUid#${index + 1}"
        }
    }
    val tail = JSONArray()
    for (index in stored.size until full.length()) tail.put(full.getJSONObject(index))
    check(tail.length() > 0) { "追加历史没有可写入的尾部：$targetUid" }
    return canonicalJson(tail)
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

    // 关联表按本地目标裁出唯一的合并尾部，提交前仍以完整历史对账。
    internal fun ImportPlan.forRelatedWrites(): ImportPlan {
        val updates = entities.filter { it.kind == "histories" && it.action == "UPDATE" }
        if (updates.isEmpty()) return this
        val writes = expected.toMutableMap()
        for ((targetUid, group) in updates.groupBy { requireNotNull(it.targetUid) }) {
            val key = MigrationKey("histories", targetUid)
            val full = JSONArray(expected.getValue(key))
            // 事务内重读目标：必须是仍活动的本地账单，历史前缀含截图哈希逐条核对。
            val recordId = db.migrationQuery(
                """SELECT r.id FROM records r LEFT JOIN record_deletions d ON d.record_id=r.id
                   WHERE r.uid=? AND d.record_id IS NULL""", targetUid
            ) { it.getLong(0) }.singleOrNull()
            check(recordId != null) { "追加历史的目标账单不存在或已删除" }
            val stored = db.migrationQuery("""SELECT sequence,at,kind,amount,refunded,raw_text,refund_mode,
                refund_id,refund_amount FROM capture_history WHERE record_id=? ORDER BY sequence""", recordId.toString()) { c ->
                JSONObject().put("sequence", c.getLong(0)).put("at", c.getLong(1)).put("kind", c.getString(2))
                    .put("amountCents", if (c.isNull(3)) JSONObject.NULL else c.getLong(3))
                    .put("refundedCents", c.getLong(4)).put("rawText", c.getString(5))
                    .put("refundMode", if (c.isNull(6)) JSONObject.NULL else c.getString(6))
                    .put("refundId", if (c.isNull(7)) JSONObject.NULL else c.getString(7))
                    .put("refundAmountCents", if (c.isNull(8)) JSONObject.NULL else c.getLong(8))
                    .put("asset", store.screenshotHash(recordId, c.getLong(0).toInt()) ?: JSONObject.NULL)
            }.toMutableList()
            val targetPrefix = target.copyData().optJSONObject("histories")?.rows(targetUid).orEmpty()
            val mainImage = if (stored.isEmpty()) store.screenshotHash(recordId, 1) else null
            if (stored.isEmpty() && targetPrefix.size == 1 && mainImage != null) {
                // 仅有主图的旧账在快照内合成首条历史。追加前先物化该条，沿用原截图 owner，不新建引用。
                val synthesized = JSONObject(targetPrefix.single().toString())
                check(synthesized.textOrNull("asset") == mainImage) { "仅含主图的合成历史与截图不一致" }
                db.execSQL("""INSERT INTO capture_history(record_id,sequence,at,kind,amount,refunded,raw_text,
                    refund_mode,refund_id,refund_amount) VALUES(?,?,?,?,?,?,?,?,?,?)""", arrayOf<Any?>(recordId,
                    synthesized.integer("sequence"), synthesized.integer("at"), synthesized.getString("kind"),
                    if (synthesized.isNull("amountCents")) null else synthesized.integer("amountCents"),
                    synthesized.integer("refundedCents"), synthesized.getString("rawText"),
                    synthesized.textOrNull("refundMode"), synthesized.textOrNull("refundId"),
                    if (synthesized.isNull("refundAmountCents")) null else synthesized.integer("refundAmountCents")))
                if (db.migrationQuery("SELECT 1 FROM capture_images WHERE record_id=?", recordId.toString()) {
                        it.getInt(0)
                    }.isEmpty()) {
                    db.insertOrThrow("capture_images", null, ContentValues().apply { put("record_id", recordId) })
                }
                stored.add(synthesized)
            }
            check(group.all { it.action == "UPDATE" }) { "追加历史只能更新目标历史：$targetUid" }
            writes[key] = appendHistoryTail(targetUid, stored, full, targetPrefix.size)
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
            if (entity.action == "APPEND_HISTORY") continue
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
        // 追加登记与回执同事务落库。主键含来源 UID，已登记时严格失败，不静默接受再次追加。
        for (entity in plan.entities.filter { it.action == "APPEND_HISTORY" }) {
            val target = requireNotNull(entity.targetUid)
            db.insertOrThrow("migration_entities", null, ContentValues().apply {
                put("kind", APPEND_REGISTRATION_KIND)
                put("source_uid", entity.sourceUid)
                put("content_hash", APPEND_REGISTRATION_HASH)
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
