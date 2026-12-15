package net.ankio.ledger.data

import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.time.ZoneId
import java.util.UUID

internal data class StatisticsRevision(val token: String, val appRevision: Long)

/** 由 LedgerStore 在其锁内使用，观察连接既不执行写入，也不持有跨请求事务。 */
internal class StatisticsRevisionObserver : AutoCloseable {
    private var source: SQLiteDatabase? = null
    private var reader: SQLiteDatabase? = null
    private var observed: Observation? = null
    private var revision: StatisticsRevision? = null

    private data class Observation(val dataVersion: Long, val appRevision: Long, val zone: ZoneId)

    @Suppress("DEPRECATION") // 禁用空闲回收，data_version 只能在同一个物理连接上比较。
    fun read(db: SQLiteDatabase, appRevision: Long): StatisticsRevision {
        if (source !== db) close()
        val observer = reader ?: SQLiteDatabase.openDatabase(
            File(db.path),
            SQLiteDatabase.OpenParams.Builder()
                .setOpenFlags(SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
                // 显式指定非 WAL 池配置，禁用兼容 WAL 的多连接池。只读打开不会修改文件日志模式。
                .setJournalMode(SQLiteDatabase.JOURNAL_MODE_DELETE)
                .setIdleConnectionTimeout(Long.MAX_VALUE)
                .setErrorHandler { /* 统计探测失败时由调用方失效重试。 */ }
                .build(),
        ).also { reader = it; source = db }
        val dataVersion = observer.compileStatement("PRAGMA main.data_version").use { it.simpleQueryForLong() }
        val current = Observation(dataVersion, appRevision, ZoneId.systemDefault())
        if (current != observed) {
            observed = current
            revision = StatisticsRevision(UUID.randomUUID().toString().replace("-", ""), appRevision)
        }
        return checkNotNull(revision)
    }

    override fun close() {
        reader?.close()
        reader = null
        source = null
        observed = null
        revision = null
    }
}
