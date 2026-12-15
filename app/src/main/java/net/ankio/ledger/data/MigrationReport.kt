package net.ankio.ledger.data

import org.json.JSONArray
import org.json.JSONObject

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
            return MigrationReport(canonicalJson(payload))
        }
    }
}
