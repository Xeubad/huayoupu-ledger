package net.ankio.ledger.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

internal fun syntheticUid(name: String) = MigrationFixtures.targets.getJSONObject("ids").getString(name)
internal fun syntheticPlan(id: String): ImportPlan {
    val case = MigrationFixtures.cases.rows("plan").single { it.getString("id") == id }
    val target = MigrationFixtures.targets.getJSONObject("targets").getJSONObject(case.getString("target"))
    val decisions = case.getJSONArray("decisions")
    val choices = buildList {
        for (i in 0 until decisions.length()) {
            val parts = decisions.getString(i).split(':')
            val name = parts[0]
            val action = parts[1]
            if (action == "reuseVerified") continue
            if (name in setOf("monthlyBudgetCents", "resultPopup")) {
                add(Resolution("config", name, "UPDATE"))
                continue
            }
            val kind = when (name) {
                "A", "B", "otherAccount" -> "account"
                "transfer" -> "transfer"
                else -> "record"
            }
            val uid = syntheticUid(name)
            add(when (action) {
                "map" -> Resolution(kind, uid, "MAP", syntheticUid(parts[2]))
                "skip", "skipGroup", "keepLocal", "keepDeleted" -> Resolution(kind, uid, "SKIP")
                "accept" -> Resolution(kind, uid, "INSERT")
                "bindVerifiedOriginal" -> Resolution(kind, uid, "UPDATE")
                else -> Resolution(kind, uid, action.uppercase(), cents = parts[2].toLong())
            })
        }
    }
    return MigrationPlanner.planImport(MigrationFixtures.preview(case.getString("source")), TargetSnapshot(7, target), choices)
}

class MigrationPlannerTest {
    @Test fun legacyStorageDefaultsPreserveOriginalDigestsAndMissingSections() {
        for (version in 1..9) {
            val source = MigrationFixtures.preview("v$version")
            val original = source.manifest().getJSONObject("ledger")
            val sections = source.sections.toMap()
            val decisions = original.rows("accounts").map {
                Resolution("account", it.getString("uid"), "SNAPSHOT", cents = it.integer("amountCents"))
            }
            val plan = MigrationPlanner.planImport(source, TargetSnapshot(1, JSONObject()), decisions)
            assertTrue("v$version ${plan.blockers}", plan.canApply)
            assertEquals(sections, plan.source.sections)
            assertEquals(canonicalJson(original), canonicalJson(plan.source.manifest().getJSONObject("ledger")))
            for ((key, raw) in original.migrationRows()) {
                val entity = plan.entities.single { it.kind == key.kind && it.sourceUid == key.uid }
                assertEquals(raw.toByteArray().migrationHash(), entity.contentHash)
            }
            val record = JSONObject(plan.expected.getValue(MigrationKey("record", syntheticUid("expense"))))
            for (field in listOf("tags", "identities", "requiresReimbursement", "accountUid", "accountEffect")) {
                assertTrue("v$version $field", record.has(field))
            }
            if (version < 6) {
                assertTrue(record.isNull("accountUid"))
                assertEquals(0L, record.integer("accountEffect"))
            }
            if (version >= 2) {
                val account = syntheticUid("A")
                assertTrue(JSONObject(plan.expected.getValue(MigrationKey("account", account))).getBoolean("includedInAssets"))
                assertEquals(canonicalJson(account), plan.expected[MigrationKey("config", "defaultAccountUid")])
                assertFalse(plan.entities.any { it.kind == "config" && it.sourceUid == "defaultAccountUid" })
            }
        }
    }

    @Test fun refundUpdateRequiresExactPrefixAndAllRefundIds() {
        val base = MigrationFixtures.preview("refund")
        val uid = syntheticUid("refund")
        val account = syntheticUid("A")
        val root = base.manifest()
        val ledger = root.getJSONObject("ledger")
        val events = JSONArray()
        ledger.put("histories", JSONObject().put(uid, events))
        fun event(sequence: Int, total: Long, id: String?, amount: Long?) {
            events.put(JSONObject().put("sequence", sequence).put("at", 1000 + sequence)
                .put("kind", if (id == null) "payment" else "partial_refund").put("rawText", "合成")
                .put("amountCents", 10000 - total).put("refundedCents", total).put("image", JSONObject.NULL)
                .put("refundMode", if (id == null) "cumulative" else "single")
                .put("refundId", id ?: JSONObject.NULL).put("refundAmountCents", amount ?: JSONObject.NULL))
        }
        event(1, 0, null, null)
        event(2, 1000, "A", 1000)
        val local = JSONObject(ledger.toString())
        local.rows("records").single().put("amount", 9000).put("accountEffect", -9000)
            .getJSONObject("refund").put("refundedCents", 1000)
        event(3, 3000, "B", 2000)
        fun plan(action: String = "UPDATE", skip: Boolean = false, target: JSONObject = local): ImportPlan {
            val preview = ImportPreview(base.format, base.version, root.toString().toByteArray().migrationHash(),
                base.sections, emptyList(), verified = root.toString())
            val choices = buildList {
                add(Resolution("record", uid, action))
                if (skip) add(Resolution("histories", uid, "SKIP"))
                if (action == "UPDATE") add(Resolution("account", account, "DELTA", cents = 2000))
                if (action == "INSERT") add(Resolution("account", account, "SNAPSHOT", cents = 80000))
            }
            return MigrationPlanner.planImport(preview, TargetSnapshot(1, target), choices)
        }
        val update = plan()
        assertTrue(update.blockers.toString(), update.canApply)
        assertEquals("UPDATE", update.entities.single { it.kind == "histories" }.action)
        assertEquals(canonicalJson(events), update.expected[MigrationKey("histories", uid)])
        assertEquals(82000L, update.accountPlans.single().afterCents)
        assertFalse(plan(skip = true).canApply)
        assertFalse(plan("INSERT", skip = true, target = JSONObject()).canApply)
        val keep = plan("SKIP")
        assertTrue(keep.blockers.toString(), keep.canApply)
        assertEquals(local.migrationRows(), keep.expected)
        events.getJSONObject(1).put("refundId", "X")
        assertFalse(plan().canApply)
        events.getJSONObject(1).put("refundId", "A")
        assertFalse(plan(target = JSONObject(local.toString()).apply { remove("histories") }).canApply)
        ledger.getJSONObject("histories").put(uid, JSONArray().put(events.getJSONObject(0).put("refundedCents", 3000)))
        assertFalse(plan("INSERT", target = JSONObject()).canApply)
        ledger.remove("histories")
        assertFalse(plan().canApply)
    }

    @Test fun plansAgainstSnapshots() {
        for (case in MigrationFixtures.cases.rows("plan")) {
            val expected = case.getJSONObject("expect")
            val id = case.getString("id")
            val plan = syntheticPlan(id)
            val context = "$id ${plan.blockers}"
            if (expected.has("mode")) assertEquals(context, expected.getString("mode"), plan.mode)
            if (expected.has("complete")) assertEquals(context, expected.getBoolean("complete"), plan.complete)
            if (expected.has("canApply")) assertEquals(context, expected.getBoolean("canApply"), plan.canApply)
            for ((key, kind) in mapOf("insertedRecords" to "record", "updatedRecords" to "record",
                "insertedTransfers" to "transfer", "createdAccounts" to "account")) {
                if (!expected.has(key)) continue
                val action = if (key == "updatedRecords") "UPDATE" else "INSERT"
                assertEquals(context, expected.getInt(key), plan.entities.count { it.kind == kind && it.action == action })
            }
            if (id == "forgotten") assertFalse(plan.entities.any { it.kind == "merchantChoices" && it.action == "INSERT" })
            if (id == "legacyPreserve") assertEquals("180000", plan.expected[MigrationKey("config", "monthlyBudgetCents")])
            if (id == "same") assertEquals("DUPLICATE", plan.entities.single { it.kind == "record" }.action)
            if (id.startsWith("unresolved-") || id.startsWith("conflict-") || id == "refundConflict") {
                assertTrue(context, plan.entities.any { it.action in setOf("REVIEW", "CONFLICT", "BLOCKED") })
            }
        }
    }
}
