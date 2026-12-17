package net.ankio.ledger.data

import net.ankio.ledger.ui.MigrationApproval
import net.ankio.ledger.ui.LeasedBackupPreview
import net.ankio.ledger.ui.leaseBackupPreview
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.FutureTask
import java.util.zip.ZipFile

private class PowerLoss : Error()

private class SyntheticStore(val initial: ImportPlan) : MigrationDatabase, MigrationResources {
    private val target = initial.target.copyData()
    val before = target.migrationRows()
    private val bytes = ZipFile(MigrationFixtures.zip("candidate10")).use { zip ->
        initial.source.attachmentManifest.associate { it.path to zip.getInputStream(zip.getEntry(it.path)).readBytes() }
    }
    private val staged = mutableMapOf<String, ByteArray>()
    private var rows = before.filterKeys { it.kind != "config" }
    private var config = before.filterKeys { it.kind == "config" }
    val files = bytes.filterKeys { target.optJSONArray("mediaPaths")?.toString()?.contains(it.substringAfter('/')) == true }.toMutableMap()
    val oldFiles = readMedia()
    var journal: String? = null
    var report: MigrationReport? = null
    var writes = 0
    var fault = ""
    var paused = false
    var discardFault: (() -> Unit)? = null
    var restoreCalls = 0
    var proof: String? = null
    var readLock: () -> String? = { null }
    var pauseFailures = 0
    var inspect: (() -> ImportPreview)? = null
    val calls = mutableListOf<String>()
    override fun pending() = journal.also { calls.add("pending") }
    override fun prepare(snapshot: String) {
        check(journal == null)
        writes++
        journal = snapshot
    }
    override fun clearPending(batch: String) { journal = null }
    override fun receipt(source: String) = report.also {
        calls.add("receipt:$source")
        if (fault == "badReceipt") throw DamagedMigrationReceipt(initial.batchId, "回执校验失败：合成坏回执")
        check(fault != "receiptReadFailure")
    }
    override fun transaction(block: () -> Unit) {
        val old = rows
        val previous = report
        try { block() } catch (error: Throwable) {
            rows = old
            report = previous
            throw error
        }
    }
    override fun write(plan: ImportPlan) {
        check(paused)
        // 追加登记与回执一样在 finish 内写入，不由 write 直接复制。
        rows = plan.expected.filterKeys { it.kind != "config" && it.kind != "appendRegistration" }
    }
    override fun finish(plan: ImportPlan, report: MigrationReport) {
        check(this.report == null)
        // 模拟追加登记：与生产一致地在 finish 内按来源 UID 唯一写入，事务回滚时随之撤销。
        for (entity in plan.entities.filter { it.action == "APPEND_HISTORY" }) {
            val key = MigrationKey("appendRegistration", entity.sourceUid)
            check(rows[key] == null) { "来源已追加过：${entity.sourceUid}" }
            rows = rows + (key to appendRegistration(entity.sourceUid, requireNotNull(entity.targetUid)))
        }
        this.report = report
    }
    override fun preview(): ImportPreview {
        calls.add("preview")
        return inspect?.invoke() ?: if (fault == "sourceHash") MigrationFixtures.preview("v1") else initial.source
    }
    override fun target() = when (fault) {
        "targetRev" -> TargetSnapshot(8, target)
        "targetHash" -> TargetSnapshot(7, target.put("monthlyBudgetCents", 1))
        else -> initial.target
    }.also { calls.add("target") }
    override fun hasSpace(plan: ImportPlan) = fault != "freeBytes"
    override fun pauseCapture() {
        calls.add("pause")
        if (pauseFailures > 0) { pauseFailures--; error("synthetic pause failure") }
        paused = true
    }
    override fun readRows(): Map<MigrationKey, String> = rows + config
    override fun readMedia() = files.mapValues { it.value.migrationHash() }
    override fun configuration() = canonicalJson(JSONObject(config.mapKeys { it.key.uid }))
    override fun expectedConfiguration(plan: ImportPlan, before: String) = canonicalJson(JSONObject(
        plan.expected.filterKeys { it.kind == "config" }.mapKeys { it.key.uid }))
    override fun stage(batch: String, item: MigrationMedia) = bytes.getValue(item.path).also { staged[item.path] = it }
    override fun place(batch: String, item: MigrationMedia) {
        check(item.path !in files)
        files[item.path] = staged.getValue(item.path)
    }
    override fun configure(plan: ImportPlan) { config = plan.expected.filterKeys { it.kind == "config" } }
    override fun restore(snapshot: RecoverySnapshot) {
        restoreCalls++
        val values = JSONObject(snapshot.config)
        config = values.namesSet().associate { MigrationKey("config", it) to values.getString(it) }
        for (path in snapshot.added.keys) {
            check(path !in oldFiles)
            files.remove(path)
        }
    }
    override fun recoveryEvidence(snapshot: RecoverySnapshot, committed: Boolean) = configuration()
    override fun verifyEvidence(snapshot: RecoverySnapshot, committed: Boolean, evidence: String) {
        check(configuration() == evidence)
    }
    override fun readReceiptLock() = readLock()
    override fun readProof() = proof
    override fun writeProof(proof: String) { this.proof = proof }
    override fun discardProof() { proof = null }
    override fun discardStage(batch: String) {
        staged.clear()
        discardFault?.invoke()
    }

    fun inject() {
        fun change(kind: String, uid: String, update: (JSONObject) -> Unit) {
            val key = MigrationKey(kind, syntheticUid(uid))
            rows = rows + (key to canonicalJson(JSONObject(rows.getValue(key)).apply(update)))
        }
        when (fault) {
            "swapExpenseAndRefundNetKeepingSum" -> {
                change("record", "expense") { it.put("amount", 7000) }
                change("record", "refund") { it.put("amount", 3000) }
            }
            "assetPlusOneCent" -> change("account", "A") { it.put("amountCents", 99001) }
            "missingTransferSide" -> change("transfer", "transfer") { it.remove("toEffect") }
            "refundTotalPlusOneCent" -> change("record", "refund") { it.getJSONObject("refund").put("refundedCents", 3001) }
            "wrongMediaDigest" -> files[files.keys.single { it !in oldFiles }] = byteArrayOf(3)
            "wrongConfigReadback" -> config = emptyMap()
        }
    }
}

class MigrationCommitTest {
    @Test fun crashAtEveryPhase() = exercise("crash:")
    @Test fun reconciliationMismatch() = exercise("inject:")
    @Test fun stalePlan() = exercise("change:")
    @Test fun replayZip() = exercise("apply")

    @get:org.junit.Rule val temporary = org.junit.rules.TemporaryFolder()

    @Test fun committedReceiptContainsBeforeAndAfterReconciliationAndReplaysIt() {
        val plan = syntheticPlan("commitBase")
        val store = SyntheticStore(plan)
        val committed = MigrationCommit(store, store, plan).applyImport(plan.planId, plan.decisionHash)
        assertEquals("COMMITTED", committed.status)
        val reconciliation = JSONObject(committed.json).getJSONObject("reconciliation")
        fun assertSnapshot(side: String, expected: Map<String, Long>) {
            val snapshot = reconciliation.getJSONObject(side)
            assertEquals(expected.keys, snapshot.namesSet())
            expected.forEach { (key, value) ->
                val encoded = if (key.endsWith("Cents")) value.toString() else value.toInt()
                assertEquals("$side.$key", encoded, snapshot.get(key))
            }
        }
        val builtInCategories = 60L
        assertSnapshot("before", mapOf("billCount" to 1, "expenseCount" to 1, "expenseCents" to 3000,
            "incomeCount" to 0, "incomeCents" to 0, "categoryCount" to builtInCategories,
            "screenshotRefCount" to 0, "screenshotFileCount" to 0, "accountCount" to 2))
        assertSnapshot("after", mapOf("billCount" to 5, "expenseCount" to 3, "expenseCents" to 13000,
            "incomeCount" to 1, "incomeCents" to 63000, "categoryCount" to builtInCategories + 3,
            "screenshotRefCount" to 2, "screenshotFileCount" to 1, "accountCount" to 2))
        val replay = MigrationCommit(store, store, plan).applyImport(plan.planId, plan.decisionHash)
        assertEquals(committed.json, replay.json)
        assertEquals(1, store.writes)
    }

    @Test fun blockedOrRolledBackResultsAndHistoricalReceiptsCanOmitReconciliation() {
        val plan = syntheticPlan("commitBase")
        val store = SyntheticStore(plan)
        val failed = MigrationCommit(store, store, plan, checkpoint = {
            if (it == "duringReconcile") error("合成对账失败")
        }).applyImport(plan.planId, plan.decisionHash)
        assertEquals("ROLLED_BACK", failed.status)
        assertFalse(JSONObject(failed.json).has("reconciliation"))
        val blocked = MigrationCommit(store, store, plan).applyImport("过期计划", plan.decisionHash)
        assertEquals("BLOCKED", blocked.status)
        assertFalse(JSONObject(blocked.json).has("reconciliation"))
        val oldReceipt = MigrationReport.result("COMMITTED", "历史批次", batch = plan.batchId)
        assertFalse(JSONObject(oldReceipt.json).has("reconciliation"))
        assertEquals(oldReceipt.json, MigrationReport(oldReceipt.json).json)
    }

    @Test fun inputBeforeAnyReceiptOrPending() {
        val plan = syntheticPlan("commitBase")
        for (bytes in listOf("{\"format\":\"simple-ledger\",\"version\":9}".toByteArray(),
            byteArrayOf(0x50, 0x4b, 3, 4, 0), MigrationFixtures.zip("v1").readBytes())) {
            val store = SyntheticStore(plan).apply {
                report = MigrationReport.result("COMMITTED", "原批次", plan)
                inspect = {
                    val file = temporary.newFile()
                    file.writeBytes(bytes)
                    MigrationFixtures.inspect(file)
                }
            }
            val result = MigrationCommit(store, store, plan).applyImport(plan.planId, plan.decisionHash)
            assertEquals("BLOCKED", result.status)
            assertEquals(listOf("preview"), store.calls)
            assertFalse(store.paused)
            assertEquals(0, store.writes)
        }
    }

    @Test fun matchingDigestDoesNotMakeJsonAValidZipSnapshot() {
        val original = syntheticPlan("commitBase")
        val bytes = """{"format":"simple-ledger","version":9,"records":[]}""".toByteArray()
        val preview = ImportPreview(original.source.format, original.source.version, bytes.migrationHash(),
            original.source.sections, emptyList(), attachmentManifest = original.source.attachmentManifest,
            verified = original.source.manifest().toString())
        val plan = MigrationPlanner.planImport(preview, original.target, original.decisions)
        assertEquals(SourceKind.ZIP, plan.kind)
        MigrationInputCache(temporary.newFolder()).capture(bytes.inputStream(), SourceKind.ZIP).use { lease ->
            assertEquals(plan.sourceHash, lease.sha256)
            assertNull(VerifiedMigrationInput.verify(lease, plan, Long.MAX_VALUE, ::checkFixtureImage))
        }
    }

    @Test fun receiptStateMatrix() {
        val plan = syntheticPlan("commitBase")
        for (kind in listOf("pending", "bad", "committed", "absent")) {
            val store = SyntheticStore(plan)
            val receipt = MigrationReport.result("COMMITTED", "历史批次", batch = "a".repeat(64))
            when (kind) {
                "pending" -> { store.journal = "合成日志"; store.report = receipt }
                "bad" -> store.fault = "badReceipt"
                "committed" -> store.report = receipt
            }
            val report = MigrationCommit(store, store, plan).applyImport(plan.planId, plan.decisionHash)
            when (kind) {
                "pending" -> {
                    assertEquals("BLOCKED", report.status)
                    assertTrue(report.reason.contains("待恢复"))
                    assertEquals(listOf("preview", "pending"), store.calls)
                    assertEquals("合成日志", store.journal)
                }
                "bad" -> {
                    assertEquals("LOCKED", report.status)
                    assertTrue(report.reason.contains("回执校验失败"))
                    assertEquals(store.before, store.readRows())
                    assertEquals(store.oldFiles, store.readMedia())
                }
                "committed" -> {
                    assertEquals(receipt.json, report.json)
                    assertNotEquals(plan.batchId, report.batchId)
                }
                "absent" -> {
                    assertEquals(plan.batchId, report.batchId)
                    assertEquals("COMMITTED", report.status)
                }
            }
            if (kind != "absent") {
                assertEquals(0, store.writes)
                assertFalse(store.paused)
                assertFalse("target" in store.calls)
            }
            if (kind != "pending") {
                assertEquals(listOf("preview", "pending", "receipt:${plan.sourceHash}"), store.calls.take(3))
            }
        }
    }

    @Test fun temporaryReceiptReadFailureBlocksOnlyThisAttempt() {
        val plan = syntheticPlan("commitBase")
        val store = SyntheticStore(plan).apply { fault = "receiptReadFailure" }
        val engine = MigrationCommit(store, store, plan)
        assertEquals("BLOCKED", engine.applyImport(plan.planId, plan.decisionHash).status)
        assertFalse(store.paused)
        assertEquals(0, store.writes)
        assertFalse("target" in store.calls)
        store.fault = ""
        assertEquals("COMMITTED", engine.applyImport(plan.planId, plan.decisionHash).status)
    }

    @Test fun damagedReceiptClosesOrdinaryWritesAndRemainsVerifiableAcrossColdStarts() {
        val plan = syntheticPlan("commitBase")
        val store = SyntheticStore(plan).apply { fault = "badReceipt" }
        val directory = temporary.newFolder()
        val journal = MigrationJournal(directory, "ledger.db", syncDirectory = {})
        val gate = MigrationGate()
        val bad = lookupMigrationReceipt(plan.source, store) { false } as ReceiptLookup.BadReceipt
        assertTrue(gate.write { true })
        assertNull(journal.readReceiptLock())
        val result = persistBadMigrationReceipt(plan.sourceHash, bad, journal, gate::lock) {
            assertTrue(gate.locked)
            assertNotNull(journal.readReceiptLock())
            false
        }
        assertTrue(result.diagnosis().contains("采集暂停落盘失败"))
        assertEquals(false, result.capturePaused)
        assertEquals(true, result.evidenceSaved)
        assertFalse(gate.write { error("闭锁后普通写入") })
        val evidence = journal.readReceiptLock()
        val observations = List(2) {
            store.readLock = MigrationJournal(directory, "ledger.db", syncDirectory = {})::readReceiptLock
            val observed = mutableListOf<MigrationRecoveryObservation>()
            assertEquals("LOCKED", MigrationCommit(store, store, null).recoverObserved(observed::add)?.status)
            observed.single()
        }
        assertEquals(observations.first(), observations.last())
        assertEquals("verifyLockedReceipt", observations.first().step)
        assertEquals(plan.batchId, observations.first().batchId)
        assertEquals(false, observations.first().capturePaused)
        assertEquals(3, store.calls.count { it == "receipt:${plan.sourceHash}" })
        assertEquals(evidence, journal.readReceiptLock())
        assertNull(store.journal)
        assertNull(store.proof)
    }

    @Test fun historicalReplayPreservesExplicitlyResumedCapture() {
        val plan = syntheticPlan("commitBase")
        val store = SyntheticStore(plan)
        val engine = MigrationCommit(store, store, plan)
        val original = engine.applyImport(plan.planId, plan.decisionHash)
        assertEquals("COMMITTED", original.status)
        store.paused = false
        store.calls.clear()
        repeat(11) {
            assertEquals(original.json, engine.applyImport(plan.planId, plan.decisionHash).json)
        }
        assertFalse(store.paused)
        assertFalse("pause" in store.calls || "target" in store.calls)
        assertEquals(1, store.writes)
    }

    @Test fun badProofWithoutPendingSurvivesRepeatedStartupObservation() {
        val plan = syntheticPlan("commitBase")
        val store = SyntheticStore(plan).apply { proof = "invalid proof" }
        val observed = List(2) {
            val observations = mutableListOf<MigrationRecoveryObservation>()
            assertEquals("LOCKED", MigrationCommit(store, store, null).recoverObserved(observations::add)?.status)
            observations.single()
        }
        assertEquals(observed.first(), observed.last())
        assertEquals("decodeProof", observed.first().step)
        assertTrue(observed.first().reason.contains("终态证明"))
        assertFalse(observed.first().retryable)
        assertNull(store.journal)
        assertEquals("invalid proof", store.proof)
        assertEquals(store.before, store.readRows())
        assertEquals(store.oldFiles, store.readMedia())
    }

    @Test fun coldRecoveryPublishesObservationBeforeMaintenance() {
        val plan = syntheticPlan("commitBase")
        for ((phase, expected) in listOf("afterCommitBeforeReply" to "COMMITTED",
            "afterConfigSave" to "ROLLED_BACK", null to "LOCKED")) {
            val store = SyntheticStore(plan)
            if (phase == null) {
                store.proof = "invalid proof"
            } else {
                assertThrows(PowerLoss::class.java) {
                    MigrationCommit(store, store, plan) {
                        if (it == phase) throw PowerLoss()
                    }.applyImport(plan.planId, plan.decisionHash)
                }
            }
            val events = mutableListOf<String>()
            val engine = MigrationCommit(store, store, null)
            val open = {
                recoverMigrationBeforeMaintenance(
                    recover = { observe -> engine.recoverObserved(observe)?.status != "LOCKED" },
                    observe = { observation ->
                        assertEquals(expected, observation.status)
                        if (phase != null) assertEquals(plan.batchId, observation.batchId)
                        events.add("observed")
                    },
                    maintain = { events.add("maintenance") }
                )
            }
            if (phase == null) {
                assertThrows(IllegalStateException::class.java) { open() }
                assertEquals(listOf("observed"), events)
                assertEquals("invalid proof", store.proof)
            } else {
                open()
                assertEquals(listOf("observed", "maintenance"), events)
                assertNull(store.journal)
            }
        }
    }

    @Test fun approvalBindsHistoricalReceiptToSourceAndNewReceiptToBatch() {
        val plan = syntheticPlan("commitBase")
        val history = MigrationReport.result("COMMITTED", "历史批次", batch = "a".repeat(64))
        val historical = MigrationSubmission.Historical(history, plan.sourceHash)
        val approval = MigrationApproval(plan, null)
        assertEquals(historical, approval.applyVerified(plan.source) { historical })
        assertNull(approval.applyVerified(plan.source) { error("仅提交一次") })
        assertThrows(IllegalStateException::class.java) {
            MigrationApproval(plan, null).applyVerified(plan.source) {
                historical.copy(sourceHash = "0".repeat(64))
            }
        }
        assertThrows(IllegalStateException::class.java) {
            MigrationApproval(plan, null).applyVerified(plan.source) {
                MigrationSubmission.Historical(MigrationReport.result("COMMITTED", "伪造历史", batch = "not-a-batch"), plan.sourceHash)
            }
        }
        assertThrows(IllegalStateException::class.java) {
            MigrationApproval(plan, null).applyVerified(plan.source) { MigrationSubmission.Attempt(history) }
        }
        val fresh = MigrationSubmission.Attempt(MigrationReport.result("COMMITTED", "本次批次", plan))
        assertEquals(fresh, MigrationApproval(plan, null).applyVerified(plan.source) { fresh })
    }

    @Test fun leaseKeepsVerifiedBytesAcrossSelectionAndSubmit() {
        val plan = syntheticPlan("commitBase")
        var opens = 0
        fun open() = (if (opens++ == 0) MigrationFixtures.zip("candidate10") else MigrationFixtures.zip("v1")).inputStream()
        val dir = temporary.newFolder()
        val selected = open().use { leaseBackupPreview(it, dir, false, imageCheck = ::checkFixtureImage) }
            as LeasedBackupPreview.Zip
        selected.lease.use { lease ->
            assertEquals(plan.sourceHash, selected.source.sourceHash)
            val input = requireNotNull(VerifiedMigrationInput.verify(lease, plan, Long.MAX_VALUE, ::checkFixtureImage))
            val store = SyntheticStore(plan).apply { inspect = { error("不得替换已校验快照") } }
            val result = MigrationCommit.applyVerified(input, plan) {
                assertEquals(lease.file, it.file)
                assertEquals(selected.source.sourceHash, it.source.sourceHash)
                assertEquals(plan.sourceHash, it.file.readBytes().migrationHash())
                MigrationCommit(store, store, plan)
            }
            assertEquals(plan.batchId, result.report.batchId)
            assertEquals("COMMITTED", result.report.status)
            assertFalse("preview" in store.calls)
            assertEquals(1, opens)
        }
    }

    @Test fun closedGateAndKnownJsonNeverInvokeInputAtEitherLayer() {
        val zip = syntheticPlan("commitBase")
        val json = ImportPreview("simple-ledger", 9, zip.sourceHash, emptyMap(), emptyList(),
            verified = JSONObject().put("ledger", JSONObject()).toString())
        val jsonPlan = MigrationPlanner.planImport(json, zip.target, emptyList())
        assertEquals(SourceKind.LEGACY_JSON_READ_ONLY, jsonPlan.kind)
        for ((enabled, plan) in listOf(false to zip, false to jsonPlan, true to jsonPlan)) {
            var opens = 0
            fun openInput(): MigrationSubmission { opens++; error("拒写路径不得开流") }
            fun wiring() = withMigrationWriteEnabled(enabled, plan, ::openInput)
            assertEquals("BLOCKED", wiring().report.status)
            assertEquals("BLOCKED", withMigrationWriteEnabled(enabled, plan, ::wiring).report.status)
            assertEquals(0, opens)
        }
    }

    private fun checkFixtureImage(bytes: ByteArray) {
        requireNotNull(javax.imageio.ImageIO.read(bytes.inputStream()))
    }

    @Test fun cleanupResumesAfterStageGone() {
        for ((phase, terminal) in listOf("afterConfigSave" to "ROLLED_BACK", "afterCommitBeforeReply" to "COMMITTED")) {
            val plan = syntheticPlan("commitBase")
            val store = SyntheticStore(plan)
            fun start() = MigrationCommit(store, store, plan) {
                if (it == phase) throw PowerLoss()
            }
            assertThrows(PowerLoss::class.java) { start().applyImport(plan.planId, plan.decisionHash) }
            store.discardFault = { throw PowerLoss() }
            assertThrows(PowerLoss::class.java) { MigrationCommit(store, store, null).recover() }
            assertNotNull(store.journal)
            store.discardFault = null
            val restoreCalls = store.restoreCalls
            assertEquals(terminal, MigrationCommit(store, store, null).recover()?.status)
            assertEquals("已验证终态无需重新执行补偿", restoreCalls, store.restoreCalls)
            assertNull(store.journal)
            assertNull(MigrationCommit(store, store, null).recover())
        }
    }

    @Test fun cleanupResumesAfterPendingCleared() {
        val plan = syntheticPlan("commitBase")
        val store = SyntheticStore(plan)
        assertThrows(PowerLoss::class.java) {
            MigrationCommit(store, store, plan) {
                if (it == "afterPendingCleared") throw PowerLoss()
            }.applyImport(plan.planId, plan.decisionHash)
        }
        assertNull(store.journal)
        assertNotNull(store.report)
        assertNull(MigrationCommit(store, store, null).recover())
        assertEquals(store.report?.json, store.receipt(plan.sourceHash)?.json)
    }

    @Test fun terminalCleanupRejectsChangedStateAfterStageIsGone() {
        val plan = syntheticPlan("commitBase")
        val store = SyntheticStore(plan)
        assertThrows(PowerLoss::class.java) {
            MigrationCommit(store, store, plan) {
                if (it == "afterConfigSave") throw PowerLoss()
            }.applyImport(plan.planId, plan.decisionHash)
        }
        store.discardFault = { throw PowerLoss() }
        assertThrows(PowerLoss::class.java) { MigrationCommit(store, store, null).recover() }
        store.discardFault = null
        store.files["images/foreign.bin"] = byteArrayOf(1)
        assertEquals("LOCKED", MigrationCommit(store, store, null).recover()?.status)
        assertNotNull(store.journal)
        assertTrue(store.files.containsKey("images/foreign.bin"))
        assertEquals(1, store.restoreCalls)
    }

    @Test fun cleanupRechecksTerminalBeforeClearingPending() {
        for (phase in listOf("afterConfigSave", "afterCommitBeforeReply")) {
            val plan = syntheticPlan("commitBase")
            val store = SyntheticStore(plan)
            assertThrows(PowerLoss::class.java) {
                MigrationCommit(store, store, plan) {
                    if (it == phase) throw PowerLoss()
                }.applyImport(plan.planId, plan.decisionHash)
            }
            // 暂存已经删除，此时出现终态漂移。必须保全 pending 和证明。
            store.discardFault = { store.files["images/foreign.bin"] = byteArrayOf(1) }
            val observations = mutableListOf<MigrationRecoveryObservation>()
            assertEquals(phase, "LOCKED", MigrationCommit(store, store, null).recoverObserved(observations::add)?.status)
            assertEquals("LOCKED", observations.single().status)
            assertNotNull(store.journal)
            assertNotNull(store.proof)
        }
    }

    @Test fun badPublishedProofLocksAndPreservesPending() {
        val plan = syntheticPlan("commitBase")
        val store = SyntheticStore(plan)
        assertThrows(PowerLoss::class.java) {
            MigrationCommit(store, store, plan) {
                if (it == "afterRecoveryProofPublished") throw PowerLoss()
            }.applyImport(plan.planId, plan.decisionHash)
        }
        store.proof = requireNotNull(store.proof).replace("COMMITTED", "ROLLED_BACK")
        val proof = store.proof
        val pending = store.journal
        val media = store.readMedia()
        val observations = mutableListOf<MigrationRecoveryObservation>()
        assertEquals("LOCKED", MigrationCommit(store, store, null).recoverObserved(observations::add)?.status)
        assertEquals("LOCKED", observations.single().status)
        assertEquals(plan.batchId, observations.single().batchId)
        assertEquals("decodeProof", observations.single().step)
        assertTrue(observations.single().reason.contains("终态证明"))
        assertEquals(pending, store.journal)
        assertEquals(proof, store.proof)
        assertEquals(media, store.readMedia())
    }

    @Test fun pauseFailureLocksThenRecoveryReportsRealRollback() {
        val plan = syntheticPlan("commitBase")
        val store = SyntheticStore(plan).apply { pauseFailures = 2 }
        val engine = MigrationCommit(store, store, plan)
        assertEquals("LOCKED", engine.applyImport(plan.planId, plan.decisionHash).status)
        assertNotNull(store.journal)
        assertFalse(store.paused)
        store.pauseFailures = 1
        val observed = mutableListOf<MigrationRecoveryObservation>()
        assertEquals("LOCKED", engine.recoverObserved(observed::add)?.status)
        assertEquals("pauseCapture", observed.single().step)
        assertTrue(observed.single().retryable)
        assertEquals("ROLLED_BACK", engine.recoverObserved(observed::add)?.status)
        assertEquals(plan.batchId, observed.last().batchId)
        assertNull(engine.recoverObserved(observed::add))
        assertNull(observed.last().status)
        assertNull(store.journal)
    }

    private fun exercise(prefix: String) {
        val cases = MigrationFixtures.cases.rows("commit").filter { it.getJSONArray("events").getString(0).startsWith(prefix) }
        assertTrue(cases.isNotEmpty())
        for (case in cases) {
            val id = case.getString("id")
            val event = case.getJSONArray("events").getString(0)
            val state = case.getJSONObject("expect").getString("state")
            val plan = syntheticPlan(case.getString("plan"))
            assertTrue(id, plan.canApply)
            val store = SyntheticStore(plan)
            store.fault = event.substringAfter(':')
            fun start() = MigrationCommit(store, store, plan) { phase ->
                if (event == "crash:$phase" && store.fault.isNotEmpty()) throw PowerLoss()
                if (phase == "duringReconcile") store.inject()
            }
            fun apply() = start().applyImport(plan.planId, if (store.fault == "decisionHash") "changed" else plan.decisionHash)
            fun verifyBefore() {
                assertNull(id, store.report)
                assertNull(id, store.journal)
                assertEquals(id, store.before, store.readRows())
                assertEquals(id, store.oldFiles, store.readMedia())
            }
            when (prefix) {
                "crash:" -> {
                    assertThrows(id, PowerLoss::class.java) { apply() }
                    store.fault = ""
                    if (store.journal != null || store.proof != null) {
                        val pending = store.journal
                        val proof = store.proof
                        val report = store.report
                        val calls = store.calls.size
                        assertEquals(id, "BLOCKED", apply().status)
                        assertEquals(id, listOf("preview", "pending"), store.calls.drop(calls))
                        assertEquals(id, pending, store.journal)
                        assertEquals(id, proof, store.proof)
                        assertEquals(id, report, store.report)
                    }
                    if (state == "locked") {
                        store.journal = "invalid"
                        assertEquals(id, "LOCKED", start().recover()?.status)
                        assertEquals(id, "BLOCKED", apply().status)
                        assertEquals(id, "invalid", store.journal)
                        continue
                    }
                    repeat(2) {
                        val recovery = MigrationCommit(store, store, null).recover()
                        if (id != "postCommit") verifyBefore() else if (it == 0) assertEquals(store.report?.json, recovery?.json)
                    }
                    if (state == "before") continue
                }
                "change:", "inject:" -> {
                    val result = apply()
                    assertEquals(id, if (prefix == "change:") "BLOCKED" else "ROLLED_BACK", result.status)
                    assertTrue(result.reason.isNotEmpty())
                    if (prefix == "change:") {
                        assertEquals(0, store.writes)
                        assertFalse(store.paused)
                    }
                    repeat(2) { start().recover(); verifyBefore() }
                    continue
                }
            }
            if (id == "doubleClick") {
                val tasks = List(2) { FutureTask { apply() } }
                tasks.forEach { Thread(it).start() }
                val replies = tasks.map { it.get().json }
                assertEquals(replies.first(), replies.last())
            }
            val result = apply()
            assertEquals("$id ${result.reason}", "COMMITTED", result.status)
            val writes = store.writes
            assertEquals(id, result.json, apply().json)
            assertEquals(id, writes, store.writes)
            assertEquals(id, result.json, store.report?.json)
            assertEquals(id, plan.expected, store.readRows())
            assertTrue(store.paused)
            assertNull(store.journal)
            assertTrue(store.readMedia().entries.containsAll(store.oldFiles.entries))
            val expected = MigrationFixtures.cases.getJSONObject("states").getJSONObject(state)
            assertEquals(id, expected.getInt("mediaFiles"), store.files.size)
            assertEquals(id, expected.getInt("records"), store.readRows().keys.count { it.kind == "record" })
            val balances = expected.getJSONObject("balances")
            for (name in balances.keys()) {
                val account = JSONObject(store.readRows().getValue(MigrationKey("account", syntheticUid(name))))
                assertEquals(id, balances.integer(name), account.integer("amountCents"))
            }
            if (state == "after") {
                assertEquals(4, result.inserted.getInt("record"))
                assertEquals(7000, result.refunds.getInt("net"))
                assertEquals(-4000, result.transfers.getInt("to"))
                assertEquals(1, result.mediaChecks.getInt("added"))
                assertEquals(1, result.mediaChecks.getInt("reused"))
            }
        }
    }

    /** 追加登记与回执同事务：失败回滚后不留登记，同一来源可按原计划重试并只登记一次。 */
    @Test fun appendedHistoryRollsBackItsRegistrationAndRetriesCleanly() {
        val base = MigrationFixtures.preview("candidate10")
        val from = syntheticUid("refund")
        val to = "00000000-0000-0000-0000-000000000088"
        val root = base.manifest()
        val ledger = root.getJSONObject("ledger")
        val incoming = ledger.rows("records").single { it.getString("uid") == from }
        val local = JSONObject(incoming.toString()).apply { put("uid", to).remove("refund") }
        // 只保留被追加的来源账单及其历史，其余来源不产生账户增量与报销引用。
        ledger.put("records", JSONArray().put(incoming)).put("transfers", JSONArray())
        ledger.put("histories", JSONObject().put(from, ledger.getJSONObject("histories").getJSONArray(from)))
        ledger.put("reimbursement", JSONObject().put("version", 1).apply {
            for (section in listOf("expenses", "claims", "items", "attachments", "links", "repayments")) {
                put(section, JSONArray())
            }
        }).put("merchantChoices", JSONArray())
        val target = JSONObject().put("records", JSONArray().put(local))
            .put("accounts", ledger.getJSONArray("accounts"))
            .put("defaultAccountUid", ledger.get("defaultAccountUid"))
        val json = root.toString()
        val preview = ImportPreview(base.format, base.version, json.toByteArray().migrationHash(),
            base.sections, emptyList(), verified = json, attachmentManifest = base.attachmentManifest)
        val plan = MigrationPlanner.planImport(preview, TargetSnapshot(1, target),
            listOf(Resolution("record", from, "APPEND_HISTORY", to)))
        assertTrue(plan.blockers.toString(), plan.canApply)
        val key = MigrationKey("appendRegistration", from)
        assertEquals(appendRegistration(from, to), plan.expected[key])

        val store = SyntheticStore(plan)
        val failed = MigrationCommit(store, store, plan, checkpoint = {
            if (it == "duringReconcile") error("合成追加失败")
        }).applyImport(plan.planId, plan.decisionHash)
        assertEquals("ROLLED_BACK", failed.status)
        assertNull(store.report)
        assertEquals(store.before, store.readRows())
        assertEquals(store.oldFiles, store.readMedia())
        assertTrue(store.readRows().keys.none { it.kind == "appendRegistration" })

        val committed = MigrationCommit(store, store, plan).applyImport(plan.planId, plan.decisionHash)
        assertEquals("${committed.reason}", "COMMITTED", committed.status)
        assertEquals(1, store.readRows().keys.count { it.kind == "appendRegistration" })
        assertEquals(appendRegistration(from, to), store.readRows()[key])
        assertEquals(plan.expected, store.readRows())
    }
}
