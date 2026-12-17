package net.ankio.ledger.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** Content-addressed private screenshots. Bills and tasks hold references, never a second image copy. */
class ScreenshotStore internal constructor(context: Context, namespace: String = "screenshots") :
    SQLiteOpenHelper(context, "$namespace.db", null, 1) {
    private val directory = File(context.filesDir, namespace).apply { check(isDirectory || mkdirs()) }
    private val preferences = context.getSharedPreferences("${namespace}_policy", Context.MODE_PRIVATE)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE assets (hash TEXT PRIMARY KEY NOT NULL, bytes INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE refs (owner TEXT PRIMARY KEY NOT NULL, hash TEXT NOT NULL, created_at INTEGER NOT NULL, state TEXT NOT NULL)")
        db.execSQL("CREATE INDEX refs_hash ON refs(hash)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    /** The file is durable before its reference or the caller's legacy BLOB is changed. */
    @Synchronized fun put(owner: String, image: ByteArray, createdAt: Long, state: String): String =
        checkNotNull(withScreenshotWrite { putImage(owner, image, createdAt, state, null) {} }) {
            "迁移中或恢复待复核，暂停写入截图"
        }

    @Synchronized internal fun putMigration(owner: String, image: ByteArray, createdAt: Long, batch: String,
                                            checkpoint: (String) -> Unit): String {
        check(fingerprint(owner) == null && batch.matches(migrationDigestPattern))
        return putImage(owner, image, createdAt, "HISTORY", batch, checkpoint)
    }

    private fun putImage(owner: String, image: ByteArray, createdAt: Long, state: String,
                         batch: String?, checkpoint: (String) -> Unit): String {
        require(image.isNotEmpty() && image.size <= 5 * 1024 * 1024)
        val hash = MessageDigest.getInstance("SHA-256").digest(image).joinToString("") { "%02x".format(it) }
        val target = file(hash)
        if (!target.exists() && batch != null) {
            val temporary = migrationTemporary(batch, hash)
            check(temporary.createNewFile())
            checkpoint("afterScreenshotTempCreated")
            FileOutputStream(temporary).use { stream ->
                val split = image.size / 2
                stream.write(image, 0, split)
                checkpoint("duringScreenshotWrite")
                stream.write(image, split, image.size - split)
                stream.fd.sync()
            }
            checkpoint("afterScreenshotSync")
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            syncMigrationDirectory(directory)
            checkpoint("afterScreenshotPublished")
        } else if (!target.exists()) {
            val temporary = File.createTempFile("capture-", ".tmp", directory)
            try {
                FileOutputStream(temporary).use { stream -> stream.write(image); stream.fd.sync() }
                check(temporary.renameTo(target)) { "无法保存账单截图" }
            } finally { temporary.delete() }
        }
        val db = writableDatabase
        val previous = fingerprint(owner)
        db.beginTransaction()
        try {
            val asset = db.insertWithOnConflict("assets", null, ContentValues().apply {
                put("hash", hash); put("bytes", image.size)
            }, SQLiteDatabase.CONFLICT_IGNORE)
            val ref = db.insertWithOnConflict("refs", null, ContentValues().apply {
                put("owner", owner); put("hash", hash); put("created_at", createdAt); put("state", state)
            }, SQLiteDatabase.CONFLICT_REPLACE)
            if (batch != null) {
                check(ref != -1L && (asset != -1L || migrationState(hash).assetBytes == image.size.toLong()))
                checkpoint("beforeScreenshotTransactionCommit")
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        if (batch != null) checkpoint("afterScreenshotTransactionCommit")
        if (previous != null && previous != hash) pruneUnreferenced(previous)
        return hash
    }

    @Synchronized internal fun migrationState(hash: String): MigrationScreenshotState {
        require(hash.matches(migrationDigestPattern))
        val db = readableDatabase
        val length = db.migrationQuery("SELECT bytes FROM assets WHERE hash=?", hash) { it.getLong(0) }.singleOrNull()
        val refs = db.migrationQuery("SELECT owner,created_at,state FROM refs WHERE hash=?", hash) {
            it.getString(0) to MigrationScreenshotRef(it.getLong(1), it.getString(2))
        }.toMap()
        val image = file(hash)
        return MigrationScreenshotState(length, refs, if (image.exists()) {
            check(image.isFile && image.length() in 1..5L * 1024 * 1024 && image.migrationFileHash() == hash)
            image.length()
        } else null)
    }

    @Synchronized internal fun rollbackMigrationImage(hash: String, previous: MigrationScreenshotState,
                                                       owners: Set<String>, checkpoint: (String) -> Unit) {
        val db = writableDatabase
        check(owners.all { fingerprint(it).let { actual -> actual == null || actual == hash } })
        compensateMigrationScreenshot(previous, owners, { migrationState(hash) },
            { owner -> check(db.delete("refs", "owner=? AND hash=?", arrayOf(owner, hash)) == 1) },
            { check(file(hash).delete()); syncMigrationDirectory(directory) },
            { check(db.delete("assets", "hash=? AND NOT EXISTS(SELECT 1 FROM refs WHERE hash=?)", arrayOf(hash, hash)) == 1) },
            checkpoint)
    }

    @Synchronized internal fun discardMigrationTemporary(batch: String, hashes: Set<String>) {
        for (hash in hashes) {
            val file = migrationTemporary(batch, hash)
            if (file.exists()) {
                check(file.isFile && file.delete())
                syncMigrationDirectory(directory)
            }
        }
    }

    internal fun hasMigrationTemporary(batch: String): Boolean {
        require(batch.matches(migrationDigestPattern))
        return checkNotNull(directory.list()).any { it.startsWith("migration-$batch-") }
    }

    private fun migrationTemporary(batch: String, hash: String): File {
        require(batch.matches(migrationDigestPattern) && hash.matches(migrationDigestPattern))
        return File(directory, "migration-$batch-$hash.jpg.tmp")
    }

    @Synchronized fun image(owner: String): ByteArray? {
        val hash = readableDatabase.rawQuery("SELECT hash FROM refs WHERE owner=?", arrayOf(owner)).use {
            if (it.moveToFirst()) it.getString(0) else return null
        }
        val image = file(hash)
        return if (image.isFile) image.readBytes() else null
    }
    @Synchronized fun contains(owner: String): Boolean = readableDatabase.rawQuery(
        "SELECT hash FROM refs WHERE owner=?", arrayOf(owner)).use { it.moveToFirst() && file(it.getString(0)).isFile }

    /** One reference query and one filesystem check per distinct asset for a UI snapshot. */
    @Synchronized fun availableOwners(): Set<String> = readableDatabase.rawQuery("SELECT owner,hash FROM refs",null).use { cursor ->
        val files=mutableMapOf<String,Boolean>()
        buildSet { while(cursor.moveToNext()) {
            val hash=cursor.getString(1)
            if(files.getOrPut(hash) { file(hash).isFile })add(cursor.getString(0))
        } }
    }

    /** Resolve only requested evidence slots; large ledgers need not stat every old image. */
    @Synchronized fun availableOwners(owners:Set<String>):Set<String> {
        val exists=mutableMapOf<String,Boolean>()
        return buildSet {
            owners.toList().chunked(500).forEach { batch->
                val placeholders=List(batch.size) { "?" }.joinToString(",")
                readableDatabase.rawQuery("SELECT owner,hash FROM refs WHERE owner IN ($placeholders)",batch.toTypedArray()).use { c->
                    while(c.moveToNext())if(exists.getOrPut(c.getString(1)) { file(c.getString(1)).isFile })add(c.getString(0))
                }
            }
        }
    }

    fun fingerprint(owner:String):String?=readableDatabase.rawQuery("SELECT hash FROM refs WHERE owner=?",arrayOf(owner)).use {
        if(it.moveToFirst())it.getString(0) else null
    }

    fun matches(owner:String,image:ByteArray):Boolean = fingerprint(owner)==
        MessageDigest.getInstance("SHA-256").digest(image).joinToString("") { "%02x".format(it) }

    @Synchronized fun state(owner: String, state: String) {
        withScreenshotWrite {
            if (state in DISCARD) releaseReference(owner)
            else writableDatabase.update("refs", ContentValues().apply { put("state", state) }, "owner=?", arrayOf(owner))
        }
    }

    @Synchronized fun release(owner: String) {
        withScreenshotWrite { releaseReference(owner) }
    }

    private fun releaseReference(owner: String) {
        val hash = fingerprint(owner) ?: return
        writableDatabase.delete("refs", "owner=?", arrayOf(owner))
        pruneUnreferenced(hash)
    }

    fun retentionDays(): Int = preferences.getInt("retention_days", 30)
    @Synchronized internal fun setRetentionDays(days: Int): JSONObject = checkNotNull(withScreenshotWrite {
        require(days in setOf(0, 7, 30, 90)) { "请选择有效的截图保留期限" }
        check(preferences.edit().putInt("retention_days", days).commit())
        pruneScreenshots(System.currentTimeMillis(), MAX_BYTES)
    }) { "迁移中或恢复待复核，暂停写入截图" }

    @Synchronized fun stats(): JSONObject {
        val assets = readableDatabase.rawQuery("SELECT COUNT(*),COALESCE(SUM(bytes),0) FROM assets", null).use {
            it.moveToFirst(); it.getLong(0) to it.getLong(1)
        }
        val protectedBytes = readableDatabase.rawQuery("SELECT COALESCE(SUM(bytes),0) FROM assets WHERE hash IN " +
            "(SELECT hash FROM refs WHERE state IN ('CAPTURING','QUEUED','RECOGNIZING','UNDO'))", null).use { it.moveToFirst(); it.getLong(0) }
        return JSONObject().put("count", assets.first).put("bytes", assets.second).put("protectedBytes", protectedBytes)
            .put("maxBytes", MAX_BYTES).put("retentionDays", retentionDays()).put("failedRetentionDays", 7)
    }

    /** Retention/capacity remove images only; callers' bill text, state and icon assets are untouched. */
    @Synchronized fun cleanup(now: Long = System.currentTimeMillis(), maxBytes: Long = MAX_BYTES): JSONObject =
        withScreenshotWrite { pruneScreenshots(now, maxBytes) } ?: JSONObject().put("status", "BLOCKED")

    private fun pruneScreenshots(now: Long, maxBytes: Long): JSONObject {
        require(maxBytes >= 0)
        val db = writableDatabase
        val days = retentionDays()
        val references = db.rawQuery("SELECT owner,created_at,state FROM refs", null).use { c ->
            buildList { while (c.moveToNext()) add(Triple(c.getString(0), c.getLong(1), c.getString(2))) }
        }
        for ((owner, createdAt, state) in references) {
            // Financial evidence has no age expiry; the capacity pass can still clear its image.
            if (state in PROTECTED || state == "HISTORY") continue
            val keepDays = if (state == "FAILED") 7 else days
            if (state in DISCARD || keepDays > 0 && createdAt < now - keepDays * DAY)
                db.delete("refs", "owner=?", arrayOf(owner))
        }
        pruneUnreferenced()
        var total = stats().getLong("bytes")
        // A shared image remains protected while even one queued/running task still uses it.
        val candidates = db.rawQuery("SELECT a.hash,a.bytes,MIN(r.created_at) AS oldest FROM assets a JOIN refs r ON a.hash=r.hash " +
            "WHERE NOT EXISTS(SELECT 1 FROM refs p WHERE p.hash=a.hash AND p.state IN ('CAPTURING','QUEUED','RECOGNIZING','UNDO')) " +
            "GROUP BY a.hash,a.bytes ORDER BY oldest ASC", null).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0) to c.getLong(1)) }
        }
        for ((hash, bytes) in candidates) {
            if (total <= maxBytes) break
            db.delete("refs", "hash=?", arrayOf(hash)); total -= bytes
        }
        pruneUnreferenced()
        // Crash leftovers are harmless and bounded by the same cleanup pass.
        val known = db.rawQuery("SELECT hash FROM assets", null).use { c -> buildSet { while(c.moveToNext())add(c.getString(0)) } }
        directory.listFiles()?.forEach { asset ->
            if (asset.name.endsWith(".tmp") || asset.name.endsWith(".jpg") && asset.name.removeSuffix(".jpg") !in known) asset.delete()
        }
        return stats()
    }

    private fun pruneUnreferenced(hash: String? = null) {
        val db = writableDatabase
        val unused = db.rawQuery("SELECT hash FROM assets WHERE " + (if (hash == null) "" else "hash=? AND ") +
            "NOT EXISTS(SELECT 1 FROM refs WHERE refs.hash=assets.hash)", hash?.let { arrayOf(it) })
            .use { c -> buildList { while(c.moveToNext()) add(c.getString(0)) } }
        unused.forEach { hash ->
            if (!file(hash).exists() || file(hash).delete()) db.delete("assets", "hash=?", arrayOf(hash))
        }
    }
    private fun file(hash: String) = File(directory, "$hash.jpg")

    companion object {
        const val MAX_BYTES = 500L * 1024 * 1024
        private const val DAY = 86_400_000L
        private val PROTECTED = setOf("CAPTURING", "QUEUED", "RECOGNIZING", "UNDO")
        private val DISCARD = setOf("NO_BILL", "DUPLICATE", "CANCELLED","SKIPPED")
        private val shared = mutableMapOf<File, ScreenshotStore>()
        fun get(context: Context): ScreenshotStore {
            val app = context.applicationContext
            val database = app.getDatabasePath("screenshots.db").canonicalFile
            return synchronized(shared) { shared.getOrPut(database) { ScreenshotStore(app) } }
        }
    }
}

// 采集队列和定时清理也会写截图库，需和进入迁移或闭锁串行化。
internal fun <T : Any> withScreenshotWrite(gate: MigrationGate = MigrationGate.process, block: () -> T): T? {
    var result: T? = null
    gate.write { result = block(); true }
    return result
}
