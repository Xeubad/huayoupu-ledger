package net.ankio.ledger.ui

import net.ankio.ledger.data.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MigrationHistoryReviewTest {
    @Test fun onlyActiveCandidatesCanReceiveHistory() {
        val review = fixture()
        assertEquals(listOf("INSERT", "APPEND_HISTORY", "SKIP"), review.options())
        assertEquals(listOf(activeA, activeB), review.appendTargets())
        assertEquals(listOf(activeA, activeB, deleted), review.duplicateCandidates())
    }

    @Test fun sourceWithoutHistoryKeepsTheTwoOriginalActions() {
        val review = fixture(withHistory = false)
        assertEquals(listOf("INSERT", "SKIP"), review.options())
        assertTrue(review.appendTargets().isEmpty())
    }

    @Test fun deletedOnlyAndWithinBackupDuplicatesCannotReceiveHistory() {
        for (review in listOf(fixture(localKeys = listOf(deleted)), fixture(localKeys = emptyList()))) {
            assertEquals("REVIEW", review.item.action)
            assertEquals(listOf("INSERT", "SKIP"), review.options())
            assertTrue(review.appendTargets().isEmpty())
        }
    }

    @Test fun transferAndReadOnlyJsonNeverOfferHistoryAppend() {
        val review = fixture()
        val transfer = review.item.copy(kind = "transfer")
        assertEquals(listOf("INSERT", "SKIP"), transfer.options(hasHistoryTarget = true))
        val legacy = fixture(zip = false)
        assertTrue(legacy.appendTargets().isEmpty())
    }

    @Test fun appendDecisionNamesTheChosenBillAndRequiresMatchingPlanOutput() {
        val review = fixture()
        val plan = review.plan.choose(source, "APPEND_HISTORY", activeB.uid)
        assertEquals(Resolution("record", source.uid, "APPEND_HISTORY", activeB.uid), plan.decisions.single())
        assertFalse(plan.acceptsHistoryAppend(source, activeA.uid))

        val chosen = review.item.copy(action = "APPEND_HISTORY", targetUid = activeB.uid)
        val history = MigrationEntity("histories", source.uid, activeB.uid, "synthetic", "UPDATE")
        // 人工构造规划输出，仅验证界面解读。实际写入由数据层测试覆盖。
        fun reply(vararg entities: MigrationEntity) = ImportPlan(plan.source, plan.target, plan.decisions,
            plan.mode, entities.toList(), emptyList(), emptyList(), plan.decisionHash, emptyMap())
        assertFalse(reply(chosen).acceptsHistoryAppend(source, activeB.uid))
        assertFalse(reply(chosen, history.copy(targetUid = activeA.uid)).acceptsHistoryAppend(source, activeB.uid))
        assertTrue(reply(chosen, history).acceptsHistoryAppend(source, activeB.uid))
    }

    @Test fun originalActionsStillInsertOrSkipTheSourceBill() {
        val review = fixture()
        for (action in listOf("INSERT", "SKIP")) {
            val plan = review.plan.choose(source, action)
            assertEquals(action, plan.entities.single { it.kind == "record" }.action)
            assertEquals(if (action == "INSERT") "INSERT" else "SKIP", plan.entities.single { it.kind == "histories" }.action)
            assertEquals(if (action == "INSERT") "INSERT" else "SKIP", plan.entities.single { it.kind == "merchantIcons" }.action)
        }
    }

    @Test fun decisionHasAnExplicitLabelInTheReviewAndReceipt() {
        assertEquals("补入旧截图与识别历史", migrationLabel("APPEND_HISTORY"))
    }

    private fun fixture(withHistory: Boolean = true, localKeys: List<MigrationKey> = listOf(activeA, activeB, deleted),
                        zip: Boolean = true): Fixture {
        val row = JSONObject("""{
            "uid":"${source.uid}","source":"MANUAL","origin":"synthetic","text":"","receivedAt":1700000006000,
            "amount":3000,"direction":"EXPENSE","merchant":"合成商户","occurredAt":1700000006000,"category":"餐饮",
            "transactionId":"synthetic-txn","reliable":true,"timeExplicit":true,"state":"POSTED","reason":"",
            "note":"合成来源备注","tags":[],"requiresReimbursement":false,"accountEffect":0
        }""")
        val ledger = JSONObject("""{
            "format":"simple-ledger","version":9,"accounts":[],"transfers":[],"channelDefaultAccounts":{},
            "channels":{"ocr":false,"sms":false,"page":false,"notification":false},
            "customCategories":{"expense":[],"income":[]}
        }""")
        val records = JSONArray().put(row)
        if (localKeys.isEmpty()) {
            // 第一笔在同一包内，先被规划器看到，来源账单因此进入 REVIEW。
            records.put(0, JSONObject(row.toString()).put("uid", "00000000-0000-0000-0000-000000000005"))
            records.put(row)
        }
        ledger.put("records", records)
        if (withHistory) {
            val history = RecordCaptureHistory(1, 1700000006000L, "payment", 3000L, 0L, "合成识别文本", false, "cumulative")
            ledger.put("histories", JSONObject().put(source.uid, JSONArray().put(LedgerBackup.historyJson(history))))
        }
        val icons = JSONObject().put(source.uid, "a".repeat(64))
        val first = JSONObject().put("ledger", ledger).put("merchantIcons", icons)
        if (zip) first.put("format", "simple-ledger-archive").put("version", 1)
        val text = first.toString()
        val preview = ImportPreview("simple-ledger", 9, text.toByteArray().migrationHash(), emptyMap(), emptyList(), verified = text)
        fun localRows(kind: String) = JSONArray(localKeys.filter { it.kind == kind }.map { key ->
            JSONObject(row.toString()).put("uid", key.uid).put("note", "合成本地备注 ${key.uid.last()}")
        })
        val local = JSONObject().put("records", localRows("record")).put("deletedRecords", localRows("deleted"))
        val plan = MigrationPlanner.planImport(preview, TargetSnapshot(1, local), emptyList())
        val item = plan.entities.single { it.kind == source.kind && it.sourceUid == source.uid }
        return Fixture(plan, item, ledger.migrationRows(), local.migrationRows())
    }

    private data class Fixture(val plan: ImportPlan, val item: MigrationEntity, val incoming: Map<MigrationKey, String>,
                               val local: Map<MigrationKey, String>) {
        fun duplicateCandidates() = plan.localDuplicateCandidates(item, local, incoming[source])
        fun appendTargets() = plan.historyAppendTargets(item, duplicateCandidates(), incoming)
        fun options() = item.options(hasHistoryTarget = appendTargets().isNotEmpty())
    }

    private companion object {
        val source = MigrationKey("record", "00000000-0000-0000-0000-000000000001")
        val activeA = MigrationKey("record", "00000000-0000-0000-0000-000000000002")
        val activeB = MigrationKey("record", "00000000-0000-0000-0000-000000000003")
        val deleted = MigrationKey("deleted", "00000000-0000-0000-0000-000000000004")
    }
}
