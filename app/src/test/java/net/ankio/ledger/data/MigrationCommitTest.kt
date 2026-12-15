package net.ankio.ledger.data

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
    override fun pending() = journal
    override fun prepare(snapshot: String) {
        check(journal == null)
        writes++
        journal = snapshot
    }
    override fun clearPending(batch: String) { journal = null }
    override fun receipt(source: String) = report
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
        rows = plan.expected.filterKeys { it.kind != "config" }
    }
    override fun finish(plan: ImportPlan, report: MigrationReport) {
        check(this.report == null)
        this.report = report
    }
    override fun preview() = if (fault == "sourceHash") MigrationFixtures.preview("v1") else initial.source
    override fun target() = when (fault) {
        "targetRev" -> TargetSnapshot(8, target)
        "targetHash" -> TargetSnapshot(7, target.put("monthlyBudgetCents", 1))
        else -> initial.target
    }
    override fun hasSpace(plan: ImportPlan) = fault != "freeBytes"
    override fun pauseCapture() { paused = true }
    override fun readRows(): Map<MigrationKey, String> = rows + config
    override fun readMedia() = files.mapValues { it.value.migrationHash() }
    override fun configuration() = canonicalJson(JSONObject(config.mapKeys { it.key.uid }))
    override fun stage(batch: String, item: MigrationMedia) = bytes.getValue(item.path).also { staged[item.path] = it }
    override fun place(batch: String, item: MigrationMedia) {
        check(item.path !in files)
        files[item.path] = staged.getValue(item.path)
    }
    override fun configure(plan: ImportPlan) { config = plan.expected.filterKeys { it.kind == "config" } }
    override fun restore(configuration: String, added: Map<String, String>) {
        val values = JSONObject(configuration)
        config = values.namesSet().associate { MigrationKey("config", it) to values.getString(it) }
        for (path in added.keys) {
            check(path !in oldFiles)
            files.remove(path)
        }
    }
    override fun discardStage(batch: String) { staged.clear() }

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
                    if (state == "locked") {
                        store.journal = "invalid"
                        assertEquals(id, "LOCKED", start().recover()?.status)
                        assertEquals(id, "LOCKED", apply().status)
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
}
