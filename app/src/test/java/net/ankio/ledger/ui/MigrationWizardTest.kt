package net.ankio.ledger.ui

import net.ankio.ledger.data.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MigrationWizardTest {
    @Test fun differentIdReviewShowsOnlyMatchingLocalBillsIncludingDeleted() {
        val base = syntheticPlan("unresolved-similar")
        val target = base.target.copyData()
        val active = target.rows("records").single()
        val deletedUid = syntheticUid("expense") + "-deleted"
        val deleted = JSONObject(active.toString()).put("uid", deletedUid).put("merchant", "合成回收站")
        val unrelated = JSONObject(deleted.toString()).put("uid", deletedUid + "-other").put("transactionId", "other")
        target.getJSONArray("records").put(unrelated)
        target.put("deletedRecords", JSONArray().put(deleted))

        val plan = MigrationPlanner.planImport(base.source, TargetSnapshot(base.targetRev, target), emptyList())
        val record = plan.entities.single { it.kind == "record" }
        val key = MigrationKey(record.kind, record.sourceUid)
        assertEquals("REVIEW", record.action)
        assertNull(record.targetUid)
        val local = target.migrationRows()
        val source = base.source.manifest().getJSONObject("ledger").migrationRows().getValue(key)
        assertEquals(listOf(MigrationKey("record", syntheticUid("similar")), MigrationKey("deleted", deletedUid)),
            plan.localDuplicateCandidates(record, local, source))
        assertTrue(migrationValue(MigrationKey("deleted", deletedUid), local).contains("合成回收站"))
        assertTrue(migrationValue(MigrationKey("deleted", deletedUid), local).contains("¥30.00"))
        for (choice in listOf("INSERT", "SKIP")) {
            val decided = plan.choose(key, choice)
            assertEquals(plan.localDuplicateCandidates(record, local, source), decided.localDuplicateCandidates(
                decided.entities.single { it.kind == "record" }, local, source))
        }
    }

    @Test fun transferReviewUsesMappedAccountAndIncludesTheLocalCandidate() {
        val base = syntheticPlan("bothSides")
        val target = base.target.copyData()
        val a = syntheticUid("A")
        val mapped = syntheticUid("otherAccount")
        target.rows("accounts").single { it.getString("uid") == a }.put("uid", mapped)
        val uid = syntheticUid("transfer") + "-local"
        val localTransfer = base.source.manifest().getJSONObject("ledger").rows("transfers").single()
            .put("uid", uid).put("fromUid", mapped)
        target.put("transfers", JSONArray().put(localTransfer))
        val plan = MigrationPlanner.planImport(base.source, TargetSnapshot(base.targetRev, target),
            listOf(Resolution("account", a, "MAP", mapped)))
        val transfer = plan.entities.single { it.kind == "transfer" }
        assertEquals("REVIEW", transfer.action)
        val source = base.source.manifest().getJSONObject("ledger").migrationRows()
            .getValue(MigrationKey("transfer", transfer.sourceUid))
        assertEquals(listOf(MigrationKey("transfer", uid)), plan.localDuplicateCandidates(transfer, target.migrationRows(), source))
    }

    @Test fun withinSourceReviewHasNoLocalCandidate() {
        val base = syntheticPlan("sameWithinSource")
        val manifest = base.source.manifest()
        val ledger = manifest.getJSONObject("ledger")
        val records = ledger.getJSONArray("records")
        val another = JSONObject(records.getJSONObject(0).toString()).put("uid", syntheticUid("similar"))
        records.put(another)
        val source = ImportPreview(base.source.format, base.source.version, "synthetic-source", base.source.sections,
            emptyList(), verified = manifest.toString())
        val plan = MigrationPlanner.planImport(source, base.target, emptyList())
        val review = plan.entities.single { it.action == "REVIEW" }
        assertEquals(syntheticUid("similar"), review.sourceUid)
        assertTrue(plan.localDuplicateCandidates(review, base.target.copyData().migrationRows(), another.toString()).isEmpty())
    }

    @Test fun ordinaryMergeRejectsAssetBindings() {
        val empty = ValidatedBackup(emptyList(), emptyMap())
        assertTrue(empty.canMergeLegacyJson())
        assertFalse(empty.copy(defaultAccountUid = syntheticUid("A")).canMergeLegacyJson())
        assertFalse(empty.copy(channelDefaultAccounts = mapOf("image" to syntheticUid("A"))).canMergeLegacyJson())
    }

    @Test fun unresolvedStops() {
        val ready = syntheticPlan("full")
        val pending = syntheticPlan("fullPending")
        val other = syntheticPlan("existing")
        var calls = 0
        val submit: (ImportPlan) -> MigrationReport = {
            calls++
            MigrationReport.result("COMMITTED", "", it)
        }
        assertNull(MigrationApproval(pending, submit).applyChecked(pending.source, pending.target))
        assertNull(MigrationApproval(ready, null).applyChecked(ready.source, ready.target))
        val stale = MigrationApproval(ready, submit)
        assertNull(stale.applyChecked(other.source, ready.target))
        assertNull(stale.applyChecked(ready.source, ready.target))
        assertNull(MigrationApproval(ready, submit).applyChecked(ready.source, other.target))
        val changed = TargetSnapshot(ready.targetRev + 1, ready.target.copyData())
        assertNull(MigrationApproval(ready, submit).applyChecked(ready.source, changed))
        val cancelled = MigrationApproval(ready, submit)
        cancelled.cancel()
        assertNull(cancelled.applyChecked(ready.source, ready.target))
        assertEquals(0, calls)

        val once = MigrationApproval(ready, submit)
        assertEquals("COMMITTED", once.applyChecked(ready.source, ready.target)?.status)
        assertNull(once.applyChecked(ready.source, ready.target))
        assertEquals(1, calls)
    }

    @Test fun replanDiscardsConfirmationsAndPreservesMapping() {
        val full = syntheticPlan("full")
        val expense = MigrationKey("record", syntheticUid("expense"))
        val partial = full.choose(expense, "SKIP")
        assertFalse(partial.canApply)
        val account = partial.accountPlans.single()
        assertEquals("MANUAL", account.basis)
        val manual = partial.confirmBalance(account, "720.00")!!
        assertEquals(72000L, manual.accountPlans.single().afterCents)
        assertTrue(manual.canApply)
        assertNull(partial.confirmBalance(account, "720.001"))
        assertNull(partial.confirmBalance(account, "1000000000"))
        val reset = manual.choose(expense, null)
        assertFalse(reset.canApply)
        assertEquals(80000L, reset.confirmBalance(reset.accountPlans.single())!!.accountPlans.single().afterCents)

        val mapped = syntheticPlan("unresolved-nameClash").choose(
            MigrationKey("account", syntheticUid("A")), "MAP", syntheticUid("otherAccount"))
        val confirmed = mapped.confirmBalance(mapped.accountPlans.single())!!
        assertEquals(syntheticPlan("mapAccount").decisions, confirmed.decisions)
        assertEquals(47000L, confirmed.accountPlans.single().afterCents)
    }

    @Test fun skipGroupInvalidatesBothSidesAndDeletedRecordCannotBeReinstated() {
        val transfer = syntheticPlan("bothSides").choose(MigrationKey("account", syntheticUid("B")), "SKIP")
        assertEquals("SKIP", transfer.entities.single { it.kind == "transfer" }.action)
        assertTrue(transfer.accountPlans.all { it.deltaCents == 0L })
        assertEquals(1, transfer.decisions.size)
        val deleted = syntheticPlan("unresolved-recycle").entities.single { it.kind == "record" }
        assertEquals("BLOCKED", deleted.action)
        assertEquals(listOf("SKIP"), deleted.options())
    }

    @Test fun reportAndMissingSectionsAreExplicit() {
        val old = syntheticPlan("missingSnapshot").source
        assertTrue(sourceSummary(old).contains("旧包未提供"))
        val ready = syntheticPlan("full")
        for (status in listOf("BLOCKED", "ROLLED_BACK", "LOCKED")) {
            val report = MigrationReport.result(status, "合成原因", ready)
            assertFalse(reportTitle(report).contains("成功"))
            assertTrue(reportSummary(report).contains("合成原因"))
        }
        val report = MigrationReport.result("COMMITTED", "", ready)
        assertTrue(reportTitle(report).contains("成功"))
        assertTrue(reportSummary(report).contains("采集已暂停"))
    }

    @Test fun replayReportDisplaysOriginalBatchWithoutClaimingCaptureIsPaused() {
        val report = MigrationReport.result("COMMITTED", "对账通过，采集已暂停", syntheticPlan("full"))
        val text = reportSummary(report, historical = true)
        assertTrue(text.contains(report.batchId))
        assertTrue(text.contains("采集状态未改变"))
        assertFalse(text.contains("采集已暂停"))
    }

    @Test fun submissionReportKeepsReceiptStatesAndRetryRulesDistinct() {
        val plan = syntheticPlan("full")
        val pending = submissionPresentation(MigrationSubmission.Attempt(
            MigrationReport.result("BLOCKED", "", plan), ReceiptLookup.Pending))
        assertEquals("迁移待恢复", pending.title)
        assertTrue(pending.summary.contains("重新启动"))
        assertFalse(pending.canReselect)

        val bad = submissionPresentation(MigrationSubmission.Attempt(
            MigrationReport.result("LOCKED", "合成回执损坏证据", plan), ReceiptLookup.BadReceipt(null, "损坏")))
        assertEquals("迁移回执无法核验", bad.title)
        assertTrue(bad.summary.contains("合成回执损坏证据"))
        assertFalse(bad.canReselect)

        val invalid = submissionPresentation(MigrationSubmission.Attempt(
            MigrationReport.result("BLOCKED", "", plan), ReceiptLookup.Invalid))
        assertEquals("备份未通过校验", invalid.title)
        assertTrue(invalid.canReselect)

        val locked = submissionPresentation(MigrationSubmission.Attempt(MigrationReport.result("LOCKED", "", plan)))
        assertEquals("已停止写入 · 等待恢复", locked.title)
        assertTrue(locked.summary.contains("重新启动"))
        assertFalse(locked.canReselect)
    }
}
