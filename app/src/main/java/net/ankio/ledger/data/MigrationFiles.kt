package net.ankio.ledger.data

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.system.Os
import android.system.OsConstants
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipFile

// 仅供持有全局写锁的 Store 使用。恢复不依赖源 ZIP 或内存中的导入计划。
internal fun MigrationSnapshot.migrationEngine(archive: File? = null, plan: ImportPlan? = null,
                                               checkpoint: (String) -> Unit = {}): MigrationCommit {
    val resources = MigrationFiles(this, archive, checkpoint)
    return MigrationCommit(MigrationSql(db, MigrationRelated(resources)).checkedReceipts(db), resources, plan, checkpoint)
}

internal fun MigrationDatabase.checkedReceipts(db: SQLiteDatabase): MigrationDatabase = object : MigrationDatabase by this {
    override fun receipt(source: String): MigrationReport? = db.migrationQuery(
        "SELECT batch,report,checksum FROM migration_receipts WHERE source_hash=?", source
    ) { cursor -> readCheckedMigrationReceipt(source, cursor.getString(0), cursor.getString(1), cursor.getString(2)) }.singleOrNull()
}

internal fun File.migrationFileHash(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().buffered().use { input ->
        val buffer = ByteArray(65536)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().migrationHex()
}

internal fun syncMigrationDirectory(directory: File) {
    val fd = Os.open(directory.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
    try {
        check(OsConstants.S_ISDIR(Os.fstat(fd).st_mode))
        Os.fsync(fd)
    } finally { Os.close(fd) }
}

private fun File.pathExists() = Files.exists(toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
private fun File.requireRegular() = check(isFile && !Files.isSymbolicLink(toPath()))

internal data class MigrationOwnerIntent(val owner: String, val hash: String, val created: Boolean, val at: Long = 0)
internal data class MigrationScreenshotRef(val at: Long, val state: String)
internal data class MigrationScreenshotState(val assetBytes: Long?, val refs: Map<String, MigrationScreenshotRef>,
                                             val fileBytes: Long?) {
    fun requireComplete() {
        if (refs.isEmpty()) check(assetBytes == null && fileBytes == null)
        else check(assetBytes != null && assetBytes == fileBytes && assetBytes in 1..5L * 1024 * 1024)
    }

    fun json() = JSONObject().put("assetBytes", assetBytes ?: JSONObject.NULL)
        .put("fileBytes", fileBytes ?: JSONObject.NULL).put("refs", JSONObject(refs.mapValues { (_, ref) ->
            JSONObject().put("at", ref.at).put("state", ref.state)
        }))

    companion object {
        fun decode(json: JSONObject): MigrationScreenshotState {
            check(json.namesSet() == setOf("assetBytes", "fileBytes", "refs"))
            val refs = json.getJSONObject("refs")
            return MigrationScreenshotState(json.takeUnless { it.isNull("assetBytes") }?.integer("assetBytes"),
                refs.namesSet().associateWith { owner ->
                    refs.getJSONObject(owner).let { MigrationScreenshotRef(it.integer("at"), it.getString("state")) }
                }, json.takeUnless { it.isNull("fileBytes") }?.integer("fileBytes"))
        }
    }
}

internal fun compensateMigrationScreenshot(
    previous: MigrationScreenshotState, owners: Set<String>, read: () -> MigrationScreenshotState,
    removeOwner: (String) -> Unit, removeFile: () -> Unit, removeAsset: () -> Unit,
    checkpoint: (String) -> Unit
) {
    previous.requireComplete()
    check(owners.none { it in previous.refs })
    fun verified(): MigrationScreenshotState = read().also { current ->
        check(current.refs - owners == previous.refs)
        if (previous.refs.isNotEmpty()) {
            check(current.fileBytes == previous.fileBytes && current.assetBytes == previous.assetBytes)
        } else {
            if (owners.isEmpty()) check(current == previous)
            if (current.refs.isNotEmpty()) check(current.assetBytes != null && current.assetBytes == current.fileBytes)
            if (current.fileBytes != null && current.assetBytes != null) check(current.fileBytes == current.assetBytes)
        }
    }
    for (owner in verified().refs.keys.intersect(owners).sorted()) {
        removeOwner(owner)
        checkpoint("afterScreenshotOwnerRemoved")
    }
    if (previous.refs.isEmpty()) {
        if (verified().fileBytes != null) {
            removeFile()
            checkpoint("afterScreenshotFileRemoved")
        }
        if (verified().assetBytes != null) {
            removeAsset()
            checkpoint("afterScreenshotAssetRemoved")
        }
    }
    check(read() == previous)
}

internal class MigrationJournal(private val root: File, private val ledgerName: String,
                                private val syncDirectory: (File) -> Unit = ::syncMigrationDirectory,
                                private val checkpoint: (String) -> Unit = {}) {
    private val intentName = Regex("([1-9][0-9]*)-([1-9][0-9]*)\\.intent")

    fun directory(batch: String): File {
        require(batch.matches(migrationDigestPattern))
        return File(root, batch)
    }

    fun ensureDirectory(dir: File) {
        if (!dir.pathExists()) {
            val parent = checkNotNull(dir.parentFile)
            if (!parent.isDirectory) ensureDirectory(parent)
            check(dir.mkdir())
            syncDirectory(parent)
        }
        check(dir.isDirectory && !Files.isSymbolicLink(dir.toPath()))
    }

    fun publishOwner(batch: String, id: Long, sequence: Int, intent: MigrationOwnerIntent) {
        require(id > 0 && sequence > 0 && intent.owner == migrationOwner(ledgerName, id, sequence))
        check(intent.hash.matches(migrationDigestPattern))
        val target = File(directory(batch), "owners/$id-$sequence.intent")
        val raw = migrationSeal(JSONObject().put("batch", batch).put("owner", intent.owner)
            .put("hash", intent.hash).put("created", intent.created).put("at", intent.at))
        publish(target, raw, owner = true) { file -> check(readOwner(batch, id, sequence, file) == intent) }
    }

    fun owners(batch: String): List<MigrationOwnerIntent> {
        val dir = File(directory(batch), "owners")
        if (!dir.pathExists()) return emptyList()
        check(dir.isDirectory && !Files.isSymbolicLink(dir.toPath()))
        return checkNotNull(dir.listFiles()).sortedBy { it.name }.mapNotNull { file ->
            if (file.name.endsWith(".tmp") && intentName.matches(file.name.removeSuffix(".tmp"))) return@mapNotNull null
            val match = checkNotNull(intentName.matchEntire(file.name))
            readOwner(batch, match.groupValues[1].toLong(), match.groupValues[2].toInt(), file)
        }
    }

    private fun readOwner(batch: String, id: Long, sequence: Int, file: File): MigrationOwnerIntent {
        file.requireRegular()
        check(file.length() in 1..4096)
        val json = migrationUnseal(file.readText())
        check(json.namesSet() == setOf("batch", "owner", "hash", "created", "at") && json.getString("batch") == batch)
        return MigrationOwnerIntent(json.getString("owner"), json.getString("hash"), json.getBoolean("created"),
            json.integer("at")).also {
            check(it.owner == migrationOwner(ledgerName, id, sequence) && it.hash.matches(migrationDigestPattern))
        }
    }

    private val receiptLock = File(root, "receipt-${ledgerName.toByteArray().migrationHash()}.lock")

    fun readReceiptLock(): String? = receiptLock.takeIf { it.pathExists() }?.let {
        if (!it.isFile || Files.isSymbolicLink(it.toPath()) || it.length() !in 1..4096) {
            throw DamagedMigrationReceipt(null, "回执闭锁证据文件类型或长度无效")
        }
        it.readText()
    }

    fun writeReceiptLock(marker: MigrationReceiptLock) {
        val initial = readReceiptLock()?.let(MigrationReceiptLock::decode)
        if (initial != null) {
            check(initial.capturePaused == null && marker.capturePaused != null &&
                initial == marker.copy(capturePaused = null))
        }
        publish(receiptLock, marker.encode(), replace = initial != null) { file ->
            check(MigrationReceiptLock.decode(file.readText()) == marker)
        }
    }

    private val proofFile = File(root, "recovery-${ledgerName.toByteArray().migrationHash()}.proof")
    fun readProof(): String? = proofFile.takeIf { it.pathExists() }?.let {
        it.requireRegular()
        check(it.length() in 1..8L * 1024 * 1024)
        it.readText()
    }
    fun writeProof(raw: String) = publish(proofFile, raw) { file ->
        check(migrationUnseal(file.readText()).getInt("version") == 1 && file.readText() == raw)
    }
    fun discardProof() {
        removeProofTemporary()
        remove(proofFile)
    }
    fun removeProofTemporary() = remove(File(proofFile.parentFile, "${proofFile.name}.tmp"))

    private fun publish(target: File, raw: String, owner: Boolean = false, replace: Boolean = false, verify: (File) -> Unit) {
        val dir = checkNotNull(target.parentFile)
        ensureDirectory(dir)
        val temporary = File(dir, "${target.name}.tmp")
        check(target.pathExists() == replace)
        if (!owner) remove(temporary)
        check(temporary.createNewFile())
        if (owner) checkpoint("afterOwnerIntentCreated")
        val bytes = raw.toByteArray()
        FileOutputStream(temporary).use { stream ->
            val split = bytes.size / 2
            stream.write(bytes, 0, split)
            if (owner) checkpoint("duringOwnerIntentWrite")
            stream.write(bytes, split, bytes.size - split)
            stream.fd.sync()
        }
        verify(temporary)
        if (owner) checkpoint("afterOwnerIntentSync")
        if (replace) Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        else Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        syncDirectory(dir)
        if (owner) checkpoint("afterOwnerIntentPublished")
    }

    private fun remove(file: File) {
        if (!file.pathExists()) return
        file.requireRegular()
        check(file.delete())
        syncDirectory(checkNotNull(file.parentFile))
    }

    fun discard(batch: String) {
        fun erase(path: File) {
            check(!Files.isSymbolicLink(path.toPath()))
            if (path.isDirectory) {
                checkNotNull(path.listFiles()).sortedBy { it.name }.forEach(::erase)
                check(path.delete())
                syncDirectory(checkNotNull(path.parentFile))
            } else remove(path)
            checkpoint("duringStageDiscard")
        }
        val dir = directory(batch)
        if (dir.pathExists()) erase(dir)
    }
}

internal class MigrationFiles(private val snapshot: MigrationSnapshot, private val archive: File?,
                              private val checkpoint: (String) -> Unit = {}) : MigrationResources {
    private val context = snapshot.context
    private val screenshots by lazy { ScreenshotStore.get(context) }
    private val journal = MigrationJournal(File(context.filesDir, "migration-staging"), snapshot.name, checkpoint = checkpoint)
    private val inputs = MigrationInputCache(context.cacheDir, checkpoint)
    private var media = emptyMap<String, MigrationMedia>()
    private var batchId: String? = null

    override fun preview(): ImportPreview = ArchiveManifest.inspectZip(requireNotNull(archive),
        context.filesDir.usableSpace, ArchiveManifest::checkImage)
    override fun target() = snapshot.read()
    override fun readRows() = target().copyData().migrationRows()
    override fun readMedia() = target().copyData().rows("attachmentManifest").associate {
        it.getString("path") to it.getString("sha256")
    }

    // 先核对 SQLite 前态。此时截图、原件和偏好可能还未完成补偿，不能走 Snapshot.read。
    override fun databaseFingerprint(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val tables = snapshot.db.migrationQuery("""SELECT name FROM sqlite_master WHERE type='table'
            AND name NOT GLOB 'sqlite_*' AND name NOT IN ('migration_pending','migration_receipts') ORDER BY name""") {
            it.getString(0)
        }
        for (table in tables) {
            digest.update(canonicalJson(JSONArray(listOf(table))).toByteArray())
            val quoted = "\"${table.replace("\"", "\"\"")}\""
            val rowHashes = snapshot.db.migrationQuery("SELECT * FROM $quoted") { cursor ->
                val row = JSONArray()
                for (i in 0 until cursor.columnCount) {
                    row.put(when (cursor.getType(i)) {
                        Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
                        Cursor.FIELD_TYPE_INTEGER -> JSONArray(listOf("integer", cursor.getLong(i)))
                        Cursor.FIELD_TYPE_FLOAT -> JSONArray(listOf("real", cursor.getDouble(i).toRawBits()))
                        Cursor.FIELD_TYPE_STRING -> JSONArray(listOf("text", cursor.getString(i)))
                        Cursor.FIELD_TYPE_BLOB -> JSONArray(listOf("blob", cursor.getBlob(i).migrationHash()))
                        else -> error("未知 SQLite 列类型")
                    })
                }
                canonicalJson(row).toByteArray().migrationHash()
            }
            rowHashes.sorted().forEach { digest.update(it.toByteArray()) }
        }
        return digest.digest().migrationHex()
    }

    override fun hasSpace(plan: ImportPlan): Boolean {
        media = plan.source.attachmentManifest.associateBy { it.path }
        val required = media.values.sumOf { it.length } + requireNotNull(archive).length()
        batchId = plan.batchId
        if (journal.directory(plan.batchId).pathExists()) return false
        val originals = readMedia()
        for (item in media.values) {
            if (item.path.startsWith("originals/") && item.path !in originals && File(snapshot.originals, item.sha256).pathExists()) return false
        }
        return context.filesDir.usableSpace > Math.addExact(Math.multiplyExact(required, 2L), 16L * 1024 * 1024)
    }

    override fun pauseCapture() = check(pauseMigrationCapture(context, checkpoint))
    override fun configuration() = canonicalJson(snapshot.preferences().put("owners", JSONObject(snapshot.owners())))
    override fun expectedConfiguration(plan: ImportPlan, before: String): String {
        val config = JSONObject(before)
        for ((name, raw) in preferenceChanges(plan)) {
            val value = if (name == "monthlyBudgetCents") raw.toLong() else raw
            config.put(name, value)
        }
        return canonicalJson(config)
    }

    override fun mediaBaseline(items: List<MigrationMedia>): String = synchronized(screenshots) {
        val before = JSONObject()
        for (item in items.filter { it.path.startsWith("images/") }) {
            val state = screenshots.migrationState(item.sha256)
            state.requireComplete()
            check(state.fileBytes == null || state.fileBytes == item.length)
            before.put(item.sha256, state.json())
        }
        canonicalJson(before)
    }

    override fun stage(batch: String, item: MigrationMedia): ByteArray {
        check(batch == batchId && media[item.path] == item && item.sha256.matches(migrationDigestPattern))
        return ZipFile(requireNotNull(archive)).use { zip ->
            val entry = requireNotNull(zip.getEntry(item.path))
            check(entry.size == item.length)
            ArchiveManifest.readEntry(zip, entry).also { bytes ->
                check(bytes.migrationHash() == item.sha256)
                val file = File(journal.directory(batch), item.path)
                val dir = checkNotNull(file.parentFile)
                journal.ensureDirectory(dir)
                check(file.createNewFile())
                FileOutputStream(file).use { it.write(bytes); it.fd.sync() }
                syncMigrationDirectory(dir)
            }
        }
    }

    fun image(hash: String): ByteArray {
        val item = media.getValue("images/$hash.bin")
        return File(journal.directory(checkNotNull(batchId)), item.path).readBytes().also { check(it.migrationHash() == hash) }
    }

    fun screenshotHash(id: Long, sequence: Int): String? =
        screenshots.fingerprint(migrationOwner(snapshot.name, id, sequence))

    fun addScreenshot(id: Long, sequence: Int, hash: String, at: Long) = synchronized(screenshots) {
        val batch = checkNotNull(batchId)
        val owner = migrationOwner(snapshot.name, id, sequence)
        check(screenshots.fingerprint(owner) == null)
        val state = screenshots.migrationState(hash)
        state.requireComplete()
        val bytes = image(hash)
        check(state.fileBytes == null || state.fileBytes == bytes.size.toLong())
        journal.publishOwner(batch, id, sequence, MigrationOwnerIntent(owner, hash, state.fileBytes == null, at))
        check(screenshots.putMigration(owner, bytes, at, batch, checkpoint) == hash)
    }

    override fun place(batch: String, item: MigrationMedia) {
        if (!item.path.startsWith("originals/")) return
        check(batch == batchId && media[item.path] == item)
        journal.ensureDirectory(snapshot.originals)
        // 私有目录同卷硬链接原子落位，已有原件绝不覆盖，回滚前核对 inode。
        checkpoint("beforeOriginalLink")
        Os.link(File(journal.directory(batch), item.path).path, File(snapshot.originals, item.sha256).path)
        syncMigrationDirectory(snapshot.originals)
        checkpoint("afterOriginalLink")
    }

    private fun preferenceChanges(plan: ImportPlan): Map<String, String> = plan.entities.filter {
        it.kind == "config" && it.sourceUid in setOf("monthlyBudgetCents", "resultPopup") && it.action in setOf("INSERT", "UPDATE")
    }.associate { it.sourceUid to plan.expected.getValue(MigrationKey("config", it.sourceUid)) }

    override fun configure(plan: ImportPlan) {
        val changes = preferenceChanges(plan)
        saveMigrationPreferences(
            changes["monthlyBudgetCents"]?.let { raw -> { snapshot.budget.edit().putLong("expense_limit_cents", raw.toLong()).commit() } },
            changes["resultPopup"]?.let { raw -> { snapshot.popup.edit().putString("snapshot", raw).commit() } },
            checkpoint
        )
    }

    private fun imageBaseline(saved: RecoverySnapshot): Map<String, MigrationScreenshotState> {
        val images = JSONObject(checkNotNull(saved.mediaBaseline))
        return images.namesSet().associateWith { hash ->
            check(hash.matches(migrationDigestPattern))
            MigrationScreenshotState.decode(images.getJSONObject(hash)).also { it.requireComplete() }
        }
    }

    private fun ownerIntents(saved: RecoverySnapshot, baseline: Map<String, MigrationScreenshotState>): List<MigrationOwnerIntent> {
        val before = JSONObject(saved.config).getJSONObject("owners")
        val intents = journal.owners(saved.batch)
        check(intents.map { it.owner }.toSet().size == intents.size)
        for ((hash, added) in intents.groupBy { it.hash }) {
            val previous = baseline.getValue(hash)
            check(added.none { before.has(it.owner) || it.owner in previous.refs })
            val created = added.count { it.created }
            check(created == if (previous.fileBytes == null) 1 else 0)
            check(added.all { intent -> screenshots.fingerprint(intent.owner).let { it == null || it == hash } })
            val refs = screenshots.migrationState(hash).refs
            check(added.all { intent -> refs[intent.owner].let { it == null || it == MigrationScreenshotRef(intent.at, "HISTORY") } })
        }
        return intents
    }

    private data class Original(val path: String, val hash: String, val file: File, val staged: File) {
        fun identity(file: File): JSONArray {
            file.requireRegular()
            check(file.length() in 1..512L * 1024 * 1024 && file.migrationFileHash() == hash)
            val stat = Os.stat(file.path)
            return JSONArray(listOf(stat.st_dev, stat.st_ino))
        }
    }

    private fun originals(saved: RecoverySnapshot): List<Original> = saved.added.mapNotNull { (path, hash) ->
        if (!path.startsWith("originals/")) return@mapNotNull null
        check(hash.matches(migrationDigestPattern) && path == "originals/$hash.bin")
        Original(path, hash, File(snapshot.originals, hash), File(journal.directory(saved.batch), path))
    }

    override fun restore(snapshot: RecoverySnapshot) {
        val before = JSONObject(snapshot.config)
        val baseline = imageBaseline(snapshot)
        // 先核验落位归属。仅凭目标字节相同不能把替换后的原件当成本批文件。
        val linked = originals(snapshot).filter { original ->
            original.file.pathExists().also { exists ->
                if (exists) check(original.identity(original.staged).toString() == original.identity(original.file).toString())
            }
        }
        synchronized(screenshots) {
            val intents = ownerIntents(snapshot, baseline).groupBy { it.hash }
            for ((hash, state) in baseline) {
                val owners = intents[hash].orEmpty().mapTo(mutableSetOf()) { it.owner }
                screenshots.rollbackMigrationImage(hash, state, owners, checkpoint)
            }
            screenshots.discardMigrationTemporary(snapshot.batch, baseline.keys)
            check(!screenshots.hasMigrationTemporary(snapshot.batch))
        }
        for (original in linked) {
            check(original.file.delete())
            syncMigrationDirectory(checkNotNull(original.file.parentFile))
            checkpoint("afterOriginalUnlinked")
        }
        val budget = this.snapshot.budget.edit()
        if (before.isNull("monthlyBudgetCents")) budget.remove("expense_limit_cents")
        else budget.putLong("expense_limit_cents", before.integer("monthlyBudgetCents"))
        check(budget.commit())
        checkpoint("afterBudgetRestored")
        val popup = this.snapshot.popup.edit()
        if (before.isNull("resultPopup")) popup.remove("snapshot")
        else popup.putString("snapshot", before.getString("resultPopup"))
        check(popup.commit())
        checkpoint("afterPopupRestored")
    }

    override fun recoveryEvidence(snapshot: RecoverySnapshot, committed: Boolean): String = synchronized(screenshots) {
        val baseline = imageBaseline(snapshot)
        val intents = ownerIntents(snapshot, baseline)
        val images = JSONObject()
        for ((hash, previous) in baseline) {
            val added = if (committed) intents.filter { it.hash == hash } else emptyList()
            val actual = screenshots.migrationState(hash)
            val expectedRefs = previous.refs + added.associate { it.owner to MigrationScreenshotRef(it.at, "HISTORY") }
            check(actual.refs == expectedRefs)
            if (added.isEmpty() || previous.assetBytes != null) check(actual.assetBytes == previous.assetBytes)
            actual.requireComplete()
            images.put(hash, actual.json())
        }
        val identities = JSONObject()
        for (original in originals(snapshot)) {
            if (committed) {
                val installed = original.identity(original.file)
                check(installed.toString() == original.identity(original.staged).toString())
                identities.put(original.path, installed)
            } else check(!original.file.pathExists())
        }
        canonicalJson(JSONObject().put("images", images).put("originals", identities)
            .put("owners", JSONObject(this.snapshot.owners())))
    }

    override fun verifyEvidence(snapshot: RecoverySnapshot, committed: Boolean, evidence: String) = synchronized(screenshots) {
        val checked = JSONObject(evidence)
        check(checked.namesSet() == setOf("images", "originals", "owners"))
        val expectedConfig = JSONObject(if (committed) checkNotNull(snapshot.configAfter) else snapshot.config)
        val beforeOwners = expectedConfig.getJSONObject("owners")
        expectedConfig.remove("owners")
        check(canonicalJson(this.snapshot.preferences()) == canonicalJson(expectedConfig))
        val finalOwners = checked.getJSONObject("owners")
        check(canonicalJson(JSONObject(this.snapshot.owners())) == canonicalJson(finalOwners))
        check(beforeOwners.namesSet().all { finalOwners.optString(it) == beforeOwners.getString(it) })
        if (!committed) check(canonicalJson(beforeOwners) == canonicalJson(finalOwners))
        val baseline = imageBaseline(snapshot)
        val images = checked.getJSONObject("images")
        check(images.namesSet() == baseline.keys && !screenshots.hasMigrationTemporary(snapshot.batch))
        for ((hash, before) in baseline) {
            val expected = MigrationScreenshotState.decode(images.getJSONObject(hash))
            check(expected.refs.entries.containsAll(before.refs.entries))
            check(committed || expected == before)
            expected.requireComplete()
            check(screenshots.migrationState(hash) == expected)
        }
        val identities = checked.getJSONObject("originals")
        val originals = originals(snapshot)
        check(identities.namesSet() == if (committed) originals.map { it.path }.toSet() else emptySet())
        for (original in originals) {
            if (committed) check(original.identity(original.file).toString() == identities.getJSONArray(original.path).toString())
            else check(!original.file.pathExists())
        }
    }

    override fun readReceiptLock() = journal.readReceiptLock()
    override fun readProof() = journal.readProof()
    override fun writeProof(proof: String) = journal.writeProof(proof)
    override fun discardProof() = journal.discardProof()
    override fun discardStage(batch: String) = journal.discard(batch)
    override fun inputAttempt(): String? = inputs.bind(requireNotNull(archive), checkNotNull(batchId))
    override fun discardInput(snapshot: RecoverySnapshot) {
        snapshot.inputAttempt?.let { inputs.finish(it, snapshot.batch) }
    }
    override fun reapInputs() {
        journal.removeProofTemporary()
        inputs.reap(emptySet())
    }
}

internal fun saveMigrationPreferences(budget: (() -> Boolean)?, popup: (() -> Boolean)?, checkpoint: (String) -> Unit) {
    if (budget != null) {
        checkpoint("beforeBudgetSave")
        check(budget())
        checkpoint("afterBudgetSaved")
    }
    if (popup != null) {
        checkpoint("beforePopupSave")
        check(popup())
        checkpoint("afterPopupSaved")
    }
}
