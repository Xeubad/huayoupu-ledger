package net.ankio.ledger.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import java.io.File
import java.io.OutputStream
import java.util.UUID
import java.util.WeakHashMap
import net.ankio.ledger.BuildConfig
import net.ankio.ledger.capture.ChannelSettings

internal fun pauseMigrationCapture(context: Context, checkpoint: (String) -> Unit): Boolean = try {
    checkpoint("beforeCapturePause")
    ChannelSettings(context).pauseAfterRestore().also { if (it) checkpoint("afterCapturePaused") }
} catch (_: Exception) {
    false
}

// 由隔离 QA 测试在打开 Store 或选件之前设置。
internal object MigrationQaCheckpoints {
    @Volatile var callback: ((String) -> Unit)? = null

    fun hit(point: String) {
        if (BuildConfig.DEBUG && BuildConfig.APPLICATION_ID == "asia.xeu.shizhang.deviceqa") callback?.invoke(point)
    }
}

internal fun persistBadMigrationReceipt(
    sourceHash: String, bad: ReceiptLookup.BadReceipt, journal: MigrationJournal,
    lock: () -> Unit, pause: () -> Boolean
): ReceiptLookup.BadReceipt {
    lock()
    val marker = MigrationReceiptLock(sourceHash, bad.batchId, bad.reason, null)
    val published = try {
        if (bad.evidenceSaved != true) journal.writeReceiptLock(marker)
        true
    } catch (_: Exception) {
        false
    }
    val paused = pause()
    if (published && bad.evidenceSaved != true) {
        // 若第二次发布失败，初始证据仍保留，冷启显示首次暂停结果未知。
        try { journal.writeReceiptLock(marker.copy(capturePaused = paused)) } catch (_: Exception) { }
    }
    return bad.copy(capturePaused = paused, evidenceSaved = published)
}

// 向导、Store 和 Web 共用此构建期门禁，只有显式启用的 QA Debug 可写入。
internal const val MIGRATION_WRITES_ENABLED = BuildConfig.LEDGER_MIGRATION_WRITES

internal fun migrationSubmissionEnabled(enabled: Boolean, plan: ImportPlan): Boolean =
    enabled && plan.kind == SourceKind.ZIP

internal fun migrationInputBlocked(plan: ImportPlan): MigrationSubmission.Attempt = MigrationSubmission.Attempt(
    MigrationReport.result("BLOCKED", "当前仅支持预览，或来源不是可迁移的 ZIP", plan))

internal inline fun withMigrationWriteEnabled(enabled: Boolean, plan: ImportPlan,
                                              submit: () -> MigrationSubmission): MigrationSubmission =
    if (migrationSubmissionEnabled(enabled, plan)) submit() else migrationInputBlocked(plan)

internal inline fun recoverMigrationBeforeMaintenance(
    recover: ((MigrationRecoveryObservation) -> Unit) -> Boolean,
    noinline observe: (MigrationRecoveryObservation) -> Unit,
    maintain: () -> Unit
) {
    check(recover(observe)) { "迁移恢复待复核，暂停写入" }
    maintain()
}

internal class MigrationWiring(private val context: Context, private val name: String) {
    private val path = context.getDatabasePath(name).absolutePath

    private val gate = MigrationGate.process

    private companion object {
        val handles = WeakHashMap<SQLiteDatabase, String>()
        val readOnlyAdapter = object : MigrationStoreAdapter {
            override fun recordValues(row: LedgerRecord): Nothing = error("只读回执连接")
            override fun writeRelated(db: SQLiteDatabase, plan: ImportPlan): Nothing = error("只读回执连接")
            override fun screenshotHash(recordId: Long, sequence: Int): Nothing = error("只读回执连接")
        }
    }

    fun <T> access(block: () -> T): T = synchronized(handles) {
        check(!gate.locked) { "迁移恢复待复核，暂停写入" }
        block()
    }

    fun lock(): Boolean {
        gate.lock()
        return pauseMigrationCapture(context, MigrationQaCheckpoints::hit)
    }

    private fun <T> exclusive(block: () -> T): T = try {
        gate.exclusive(block)
    } catch (failure: Throwable) {
        // 进程内封锁之外，异常退出前也要尽力将采集暂停状态落盘。
        lock()
        throw failure
    }

    private fun journal() = MigrationJournal(File(context.filesDir, "migration-staging"), name)

    fun recover(db: SQLiteDatabase, observe: (MigrationRecoveryObservation) -> Unit = {}): Boolean = access {
        handles[db] = path
        val engine = MigrationSnapshot(context, name, db).migrationEngine(checkpoint = MigrationQaCheckpoints::hit)
        val needsExclusive = runCatching {
            db.migrationQuery("SELECT singleton FROM migration_pending") { it.getInt(0) }.isNotEmpty() ||
                journal().readProof() != null || journal().readReceiptLock() != null
        }.getOrDefault(true)
        fun runRecovery(): Boolean {
            engine.recoverObserved {
                if (it.status != "LOCKED") observe(it)
                else {
                    val paused = lock()
                    observe(it.copy(capturePaused = it.capturePaused ?: paused,
                        reason = if (paused) it.reason else "${it.reason}；本次采集暂停落盘失败"))
                }
            }
            return !gate.locked
        }
        if (!needsExclusive) return@access runRecovery()
        if (!canRotate(db)) {
            val paused = lock()
            observe(MigrationRecoveryObservation("LOCKED", null, "rotateHandle",
                if (paused) "账本使用中，迁移待恢复" else "账本使用中，且采集暂停落盘失败", true, paused))
            return@access false
        }
        exclusive(::runRecovery)
    }

    fun canRotate(db: SQLiteDatabase): Boolean = access {
        !db.inTransaction() && handles.none { (other, file) -> file == path && other !== db && other.isOpen }
    }

    fun lookupReceipt(source: ImportPreview): ReceiptLookup = synchronized(handles) {
        if (source.kind != SourceKind.ZIP || source.issues.isNotEmpty() ||
            !source.sourceHash.matches(migrationDigestPattern)) return@synchronized ReceiptLookup.Invalid
        try {
            val evidence = try { journal().readReceiptLock() } catch (error: DamagedMigrationReceipt) {
                return@synchronized ReceiptLookup.BadReceipt(error.batchId, error.reason, evidenceSaved = true)
            }
            if (evidence != null) {
                val marker = try { MigrationReceiptLock.decode(evidence) } catch (_: Exception) {
                    return@synchronized ReceiptLookup.BadReceipt(null, "回执闭锁证据损坏", evidenceSaved = true)
                }
                return@synchronized ReceiptLookup.BadReceipt(marker.batchId, marker.reason, marker.capturePaused, true)
            }
            val file = File(path)
            if (!file.exists()) {
                if (journal().readProof() != null) ReceiptLookup.Pending else ReceiptLookup.Absent
            } else SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                val tables = db.migrationQuery("SELECT name FROM sqlite_master WHERE type='table' AND name IN ('migration_pending','migration_receipts')") {
                    it.getString(0)
                }
                if (tables.isEmpty() && db.version == 27) {
                    if (journal().readProof() != null) ReceiptLookup.Pending else ReceiptLookup.Absent
                } else {
                    check(tables.size == 2)
                    val reader = MigrationSql(db, readOnlyAdapter).checkedReceipts(db)
                    lookupMigrationReceipt(source, reader) { journal().readProof() != null }
                }
            }
        } catch (_: Exception) {
            ReceiptLookup.Unavailable
        }
    }

    private fun enforceReceipt(receipt: ReceiptLookup, sourceHash: String): ReceiptLookup {
        if (receipt !is ReceiptLookup.BadReceipt) return receipt
        if (receipt.evidenceSaved == true && gate.locked) return receipt
        return persistBadMigrationReceipt(sourceHash, receipt, journal(), gate::lock) {
            pauseMigrationCapture(context, MigrationQaCheckpoints::hit)
        }
    }

    fun reviewReceipt(lease: InputLease, source: ImportPreview, onLocked: () -> Unit): ReceiptLookup = synchronized(handles) {
        val verified = VerifiedMigrationInput.verify(lease, source, context.filesDir.usableSpace, ArchiveManifest::checkImage)
            ?: return@synchronized ReceiptLookup.Invalid
        try {
            enforceReceipt(lookupReceipt(verified.source), verified.source.sourceHash)
        } finally {
            if (gate.locked) onLocked()
        }
    }

    fun submit(db: SQLiteDatabase, uri: Uri, plan: ImportPlan): MigrationReport =
        submit(uri, plan, { db }).report

    fun submit(uri: Uri, plan: ImportPlan, writable: () -> SQLiteDatabase?, onLocked: () -> Unit = {}): MigrationSubmission =
        withMigrationWriteEnabled(MIGRATION_WRITES_ENABLED, plan) {
            val lease = try {
                requireNotNull(context.contentResolver.openInputStream(uri)).use {
                    MigrationInputCache(context.cacheDir, MigrationQaCheckpoints::hit).capture(it, SourceKind.ZIP)
                }
            } catch (_: Exception) { return@withMigrationWriteEnabled invalidInput(plan) }
            lease.use { submit(it, plan, writable, onLocked) }
        }

    fun submit(lease: InputLease, plan: ImportPlan, writable: () -> SQLiteDatabase?,
               onLocked: () -> Unit = {}): MigrationSubmission = synchronized(handles) {
        if (!migrationSubmissionEnabled(MIGRATION_WRITES_ENABLED, plan)) return@synchronized migrationInputBlocked(plan)
        // 验真与实际消费共用租约，外层无法单独传入另一份预览。
        val input = VerifiedMigrationInput.verify(lease, plan, context.filesDir.usableSpace, ArchiveManifest::checkImage)
            ?: return@synchronized invalidInput(plan)
        submitVerified(input, plan, writable, onLocked)
    }

    private fun submitVerified(input: VerifiedMigrationInput, plan: ImportPlan, writable: () -> SQLiteDatabase?,
                               onLocked: () -> Unit): MigrationSubmission {
        try {
            val sha = input.source.sourceHash
            val receipt = enforceReceipt(lookupReceipt(input.source), sha)
            receipt.stopSubmission(plan, sha)?.let { return it }
            if (gate.locked) return MigrationSubmission.Attempt(
                MigrationReport.result("LOCKED", "迁移恢复待复核，暂停写入", plan))
            val db = writable() ?: return MigrationSubmission.Attempt(
                MigrationReport.result("BLOCKED", "账本使用中，请稍后重试", plan))
            if (!canRotate(db)) return MigrationSubmission.Attempt(
                MigrationReport.result("BLOCKED", "账本使用中，请稍后重试", plan))
            return exclusive {
                val result = MigrationCommit.applyVerified(input, plan) {
                    MigrationSnapshot(context, name, db).migrationEngine(it.file, plan, MigrationQaCheckpoints::hit)
                }
                val bad = (result as? MigrationSubmission.Attempt)?.receipt as? ReceiptLookup.BadReceipt
                if (bad != null) requireNotNull(enforceReceipt(bad, sha).stopSubmission(plan, sha))
                else if (result.report.status == "LOCKED" && !lock()) MigrationSubmission.Attempt(
                    MigrationReport.result("LOCKED", "${result.report.reason}；采集暂停落盘失败", batch = result.report.batchId))
                else result
            }
        } finally {
            if (gate.locked) onLocked()
        }
    }

    private fun invalidInput(plan: ImportPlan) = MigrationSubmission.Attempt(
        MigrationReport.result("BLOCKED", "原 ZIP 未通过校验或与方案不匹配，请重新预览", plan), ReceiptLookup.Invalid)

    fun export(db: SQLiteDatabase, output: OutputStream) = access {
        val stage = File(context.cacheDir, "migration-${UUID.randomUUID()}.zip")
        try {
            MigrationSnapshot(context, name, db).exportV10(stage, output)
        } finally {
            stage.delete()
        }
    }
}
