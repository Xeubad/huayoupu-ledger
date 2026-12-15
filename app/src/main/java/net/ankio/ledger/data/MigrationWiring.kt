package net.ankio.ledger.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import java.io.File
import java.io.OutputStream
import java.util.UUID
import java.util.WeakHashMap
import net.ankio.ledger.capture.ChannelSettings

// R11 实库故障演练通过前，向导和 Store 两端均不接受生产写入。
internal const val MIGRATION_WRITES_ENABLED = false

internal class MigrationWiring(private val context: Context, private val name: String) {
    private val path = context.getDatabasePath(name).absolutePath

    private val gate = MigrationGate.process

    private companion object {
        val handles = WeakHashMap<SQLiteDatabase, String>()
    }

    fun <T> access(block: () -> T): T = synchronized(handles) {
        check(!gate.locked) { "迁移恢复待复核，暂停写入" }
        block()
    }

    fun lock() {
        gate.lock()
        runCatching { ChannelSettings(context).pauseAfterRestore() }
    }

    private fun <T> exclusive(block: () -> T): T = try {
        gate.exclusive(block)
    } catch (failure: Throwable) {
        // 进程内封锁之外，异常退出前也要尽力将采集暂停状态落盘。
        lock()
        throw failure
    }

    fun recover(db: SQLiteDatabase): Boolean = access {
        handles[db] = path
        if (db.migrationQuery("SELECT singleton FROM migration_pending") { it.getInt(0) }.isEmpty()) return@access true
        if (!canRotate(db)) {
            lock()
            return@access false
        }
        exclusive {
            if (MigrationSnapshot(context, name, db).migrationEngine().recover()?.status == "LOCKED") lock()
            !gate.locked
        }
    }

    fun canRotate(db: SQLiteDatabase): Boolean = access {
        !db.inTransaction() && handles.none { (other, file) -> file == path && other !== db && other.isOpen }
    }

    fun submit(db: SQLiteDatabase, uri: Uri, plan: ImportPlan): MigrationReport = access {
        if (!MIGRATION_WRITES_ENABLED) return@access MigrationReport.result("BLOCKED", "当前仅支持预览", plan)
        exclusive {
            val snapshot = MigrationSnapshot(context, name, db)
            val report = try {
                requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                    ArchiveManifest.withArchive(input, context.cacheDir) { file ->
                        snapshot.migrationEngine(file, plan).applyImport(plan.planId, plan.decisionHash)
                    }
                }
            } catch (_: Exception) {
                snapshot.migrationEngine().recover() ?: MigrationReport.result("BLOCKED", "导入失败，请重新预览", plan)
            }
            // 命中已有回执时引擎会直接返回，仍需暂停本次重试前已启动的采集。
            if (report.status == "LOCKED" || report.status == "COMMITTED" && !ChannelSettings(context).pauseAfterRestore()) {
                lock()
                MigrationReport.result("LOCKED", "恢复或暂停采集待复核，暂停写入", plan)
            } else report
        }
    }

    fun export(db: SQLiteDatabase, output: OutputStream) = access {
        val stage = File(context.cacheDir, "migration-${UUID.randomUUID()}.zip")
        try {
            MigrationSnapshot(context, name, db).exportV10(stage, output)
        } finally {
            stage.delete()
        }
    }
}
