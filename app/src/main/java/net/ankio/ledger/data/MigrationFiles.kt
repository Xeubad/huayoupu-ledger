package net.ankio.ledger.data

import android.system.Os
import net.ankio.ledger.capture.ChannelSettings
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipFile

// 仅供持有全局写锁的 Store 使用。恢复不依赖源 ZIP 或内存中的导入计划。
internal fun MigrationSnapshot.migrationEngine(archive: File? = null, plan: ImportPlan? = null,
                                       checkpoint: (String) -> Unit = {}): MigrationCommit {
    val resources = MigrationFiles(this, archive)
    return MigrationCommit(MigrationSql(db, MigrationRelated(resources)), resources, plan, checkpoint)
}

internal class MigrationFiles(private val snapshot: MigrationSnapshot, private val archive: File?) : MigrationResources {
    private val context = snapshot.context
    private val screenshots by lazy { ScreenshotStore.get(context) }
    private val sha = Regex("[a-f0-9]{64}")
    private val journal = File(context.filesDir, "migration-staging")
    private var media = emptyMap<String, MigrationMedia>()
    private var batchId: String? = null

    override fun preview(): ImportPreview = ArchiveManifest.inspectZip(requireNotNull(archive),
        context.filesDir.usableSpace, ArchiveManifest::checkImage)

    override fun target() = snapshot.read()
    override fun readRows() = target().copyData().migrationRows()
    override fun readMedia() = target().copyData().rows("attachmentManifest").associate {
        it.getString("path") to it.getString("sha256")
    }

    override fun hasSpace(plan: ImportPlan): Boolean {
        media = plan.source.attachmentManifest.associateBy { it.path }
        val required = media.values.sumOf { it.length } + requireNotNull(archive).length()
        batchId = plan.batchId
        if (directory(plan.batchId).exists()) return false
        val originals = readMedia()
        for (item in media.values) {
            if (item.path.startsWith("originals/") && item.path !in originals && File(snapshot.originals, item.sha256).exists()) return false
        }
        return context.filesDir.usableSpace > Math.addExact(Math.multiplyExact(required, 2L), 16L * 1024 * 1024)
    }

    override fun pauseCapture() = check(ChannelSettings(context).pauseAfterRestore())
    override fun configuration() = canonicalJson(snapshot.preferences().put("owners", JSONObject(snapshot.owners())))

    private fun directory(batch: String): File {
        require(batch.matches(sha))
        return File(journal, batch)
    }

    private fun save(file: File, bytes: ByteArray) {
        check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
        check(file.createNewFile())
        FileOutputStream(file).use { it.write(bytes); it.fd.sync() }
    }

    override fun stage(batch: String, item: MigrationMedia): ByteArray {
        check(batch == batchId && media[item.path] == item && item.sha256.matches(sha))
        return ZipFile(requireNotNull(archive)).use { zip ->
            val entry = requireNotNull(zip.getEntry(item.path))
            check(entry.size == item.length)
            ArchiveManifest.readEntry(zip, entry).also { bytes ->
                check(bytes.migrationHash() == item.sha256)
                save(File(directory(batch), item.path), bytes)
            }
        }
    }

    fun image(hash: String): ByteArray {
        val item = media.getValue("images/$hash.bin")
        return File(directory(checkNotNull(batchId)), item.path).readBytes().also { check(it.migrationHash() == hash) }
    }

    fun addScreenshot(id: Long, sequence: Int, hash: String, at: Long) = synchronized(screenshots) {
        val owner = migrationOwner(snapshot.name, id, sequence)
        check(screenshots.fingerprint(owner) == null)
        val bytes = image(hash)
        val file = File(context.filesDir, "screenshots/$hash.jpg")
        if (file.exists()) {
            check(file.length() == bytes.size.toLong() && file.readBytes().migrationHash() == hash)
            check(screenshots.readableDatabase.migrationQuery("SELECT 1 FROM refs WHERE hash=? LIMIT 1", hash) { it.getInt(0) }.isNotEmpty())
        }
        // 记录归属后再写跨库引用。即使复用同一哈希，也只释放本批新增的 owner。
        val intent = JSONObject().put("owner", owner).put("hash", hash).put("created", !file.exists())
        save(File(directory(checkNotNull(batchId)), "owners/$id-$sequence"), canonicalJson(intent).toByteArray())
        check(screenshots.put(owner, bytes, at, "HISTORY") == hash)
    }

    override fun place(batch: String, item: MigrationMedia) {
        if (!item.path.startsWith("originals/")) return
        check(batch == batchId && media[item.path] == item)
        check(snapshot.originals.isDirectory || snapshot.originals.mkdirs())
        // 私有目录同卷硬链接原子落位，已有原件绝不覆盖，回滚前可核对 inode。
        Os.link(File(directory(batch), item.path).path, File(snapshot.originals, item.sha256).path)
    }

    override fun configure(plan: ImportPlan) {
        for (entity in plan.entities) {
            if (entity.kind != "config" || entity.action !in setOf("INSERT", "UPDATE")) continue
            val raw = plan.expected.getValue(MigrationKey("config", entity.sourceUid))
            when (entity.sourceUid) {
                "monthlyBudgetCents" -> check(snapshot.budget.edit().putLong("expense_limit_cents", raw.toLong()).commit())
                "resultPopup" -> check(snapshot.popup.edit().putString("snapshot", raw).commit())
            }
        }
    }

    override fun restore(configuration: String, added: Map<String, String>) {
        val before = JSONObject(configuration)
        val pending = snapshot.db.migrationQuery("SELECT batch FROM migration_pending WHERE singleton=1") { it.getString(0) }.single()
        val dir = directory(pending)
        val refs = before.getJSONObject("owners")
        val intents = File(dir, "owners").listFiles().orEmpty().map { JSONObject(it.readText()) }
        synchronized(screenshots) {
            for (intent in intents) {
                val owner = intent.getString("owner")
                val hash = intent.getString("hash")
                check(owner.startsWith("ledger:${snapshot.name}:") && !refs.has(owner) && hash.matches(sha))
                screenshots.fingerprint(owner)?.let { check(it == hash); screenshots.release(owner) }
            }
            for (intent in intents.filter { it.getBoolean("created") }) {
                val hash = intent.getString("hash")
                val file = File(context.filesDir, "screenshots/$hash.jpg")
                if (!file.exists()) continue
                check(screenshots.readableDatabase.migrationQuery("SELECT 1 FROM refs WHERE hash=? LIMIT 1", hash) { it.getInt(0) }.isEmpty())
                check(file.readBytes().migrationHash() == hash && file.delete())
            }
        }
        for ((path, hash) in added) {
            if (!path.startsWith("originals/")) continue
            check(hash.matches(sha) && path == "originals/$hash.bin")
            val original = File(snapshot.originals, hash)
            if (!original.exists()) continue
            val staged = Os.stat(File(dir, path).path)
            val actual = Os.stat(original.path)
            check(staged.st_dev == actual.st_dev && staged.st_ino == actual.st_ino && original.delete())
        }
        val budget = snapshot.budget.edit()
        if (before.isNull("monthlyBudgetCents")) budget.remove("expense_limit_cents")
        else budget.putLong("expense_limit_cents", before.integer("monthlyBudgetCents"))
        check(budget.commit())
        check(snapshot.popup.edit().putString("snapshot", before.textOrNull("resultPopup")).commit())
    }

    override fun discardStage(batch: String) {
        val dir = directory(batch)
        if (dir.exists()) check(dir.deleteRecursively())
    }
}
