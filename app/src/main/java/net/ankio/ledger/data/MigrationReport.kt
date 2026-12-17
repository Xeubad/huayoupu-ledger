package net.ankio.ledger.data

import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.RecordState
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger

internal class MigrationReport private constructor(val json: String, private val payload: JSONObject) {
    constructor(json: String) : this(json, JSONObject(json))
    val status = payload.getString("status")
    val reason = payload.getString("reason")
    val batchId = payload.getString("batchId")
    val mode = payload.getString("mode")
    val missing = payload.getJSONArray("missing")
    val inserted = payload.getJSONObject("inserted")
    val skipped = payload.getJSONObject("skipped")
    val conflicts = payload.getJSONArray("conflicts")
    val accountDiffs = payload.getJSONArray("accountDiffs")
    val recordTotals = payload.getJSONObject("recordTotals")
    val refunds = payload.getJSONObject("refunds")
    val transfers = payload.getJSONObject("transfers")
    val mediaChecks = payload.getJSONObject("mediaChecks")
    val reconciliation: JSONObject? get() = payload.optJSONObject("reconciliation")

    companion object {
        fun result(status: String, reason: String, plan: ImportPlan? = null,
                   media: Map<String, String> = emptyMap(), added: Int = 0, batch: String = ""): MigrationReport {
            val applied = plan?.takeIf { status == "COMMITTED" }
            val written = applied?.entities.orEmpty().filter { it.action == "INSERT" || it.action == "UPDATE" }
            fun rows(kind: String) = written.filter { it.kind == kind }.map {
                JSONObject(requireNotNull(applied).expected.getValue(MigrationKey(kind, requireNotNull(it.targetUid))))
            }
            val records = rows("record")
            val totals = JSONObject()
            for ((key, value) in recordTotals(records)) {
                totals.put(key, JSONObject().put("count", value.count).put("cents", value.cents))
            }
            val accounts = JSONArray()
            for (account in applied?.accountPlans.orEmpty()) {
                accounts.put(JSONObject().put("uid", account.uid).put("kind", account.kind).put("basis", account.basis)
                    .put("beforeCents", account.beforeCents ?: JSONObject.NULL).put("deltaCents", account.deltaCents)
                    .put("afterCents", account.afterCents ?: JSONObject.NULL))
            }
            val conflicts = JSONArray()
            for (entity in plan?.entities.orEmpty().filter { it.reason.isNotEmpty() }) {
                conflicts.put(JSONObject().put("kind", entity.kind).put("uid", entity.sourceUid)
                    .put("action", entity.action).put("reason", entity.reason))
            }
            fun counts(vararg actions: String) = JSONObject(applied?.entities.orEmpty().filter { it.action in actions }
                .groupingBy { it.kind }.eachCount())
            val missing = plan?.source?.sections.orEmpty().filterValues { it == "MISSING" }.keys
            val payload = JSONObject().put("status", status).put("reason", reason)
                .put("batchId", plan?.batchId ?: batch).put("mode", plan?.mode.orEmpty())
                .put("missing", JSONArray(missing)).put("excluded", JSONArray(migrationExclusions))
                .put("inserted", counts("INSERT")).put("updated", counts("UPDATE"))
                .put("skipped", counts("SKIP", "DUPLICATE")).put("conflicts", conflicts)
                .put("accountDiffs", accounts).put("recordTotals", totals)
                .put("refunds", JSONObject(refundTotals(records))).put("transfers", JSONObject(transferTotals(rows("transfer"))))
                .put("mediaChecks", JSONObject().put("verified", media.size).put("added", added).put("reused", media.size - added))
            if (applied != null) payload.put("reconciliation", JSONObject()
                .put("before", migrationReconciliation(applied.target.copyData().migrationRows()))
                .put("after", migrationReconciliation(applied.expected)))
            return MigrationReport(canonicalJson(payload))
        }
    }
}

/** 按向导核对过的有效账本统计，截图文件按引用的内容摘要去重。 */
internal fun migrationReconciliation(rows: Map<MigrationKey, String>): JSONObject {
    val recordUids = mutableSetOf<String>()
    var accountCount = 0
    var categoryCount = Direction.entries.sumOf { CategoryCatalog.builtInNames(it).size }
    val counts = mutableMapOf<Direction, Int>()
    val cents = mutableMapOf<Direction, BigInteger>()
    for ((key, raw) in rows) when (key.kind) {
        "account" -> accountCount++
        "category" -> categoryCount++
        "record" -> {
            recordUids.add(key.uid)
            val record = JSONObject(raw)
            if (record.getString("state") == RecordState.POSTED.name) {
                val direction = Direction.valueOf(record.getString("direction"))
                counts[direction] = counts.getOrDefault(direction, 0) + 1
                cents[direction] = cents.getOrDefault(direction, BigInteger.ZERO) + BigInteger.valueOf(record.integer("amount"))
            }
        }
    }
    val screenshotHashes = mutableSetOf<String>()
    var screenshotRefs = 0
    for ((key, raw) in rows) {
        if (key.kind != "histories" || key.uid !in recordUids) continue
        val events = JSONArray(raw)
        for (index in 0 until events.length()) {
            val hash = events.getJSONObject(index).textOrNull("asset") ?: continue
            screenshotRefs++
            screenshotHashes.add(hash)
        }
    }
    return JSONObject().put("billCount", recordUids.size)
        .put("expenseCount", counts.getOrDefault(Direction.EXPENSE, 0))
        .put("expenseCents", cents.getOrDefault(Direction.EXPENSE, BigInteger.ZERO).toString())
        .put("incomeCount", counts.getOrDefault(Direction.INCOME, 0))
        .put("incomeCents", cents.getOrDefault(Direction.INCOME, BigInteger.ZERO).toString())
        .put("categoryCount", categoryCount).put("screenshotRefCount", screenshotRefs)
        .put("screenshotFileCount", screenshotHashes.size).put("accountCount", accountCount)
}
