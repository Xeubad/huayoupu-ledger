package net.ankio.ledger.data

import org.json.JSONArray
import org.json.JSONObject

// 由独占 Store 接线提供，所有回读都必须从持久层重新取得。
internal interface MigrationDatabase {
    fun pending(): String?
    fun prepare(snapshot: String)
    fun clearPending(batch: String)
    fun receipt(source: String): MigrationReport?
    fun transaction(block: () -> Unit)
    fun write(plan: ImportPlan)
    fun finish(plan: ImportPlan, report: MigrationReport)
}

internal interface MigrationResources {
    fun preview(): ImportPreview
    fun target(): TargetSnapshot
    fun hasSpace(plan: ImportPlan): Boolean
    fun pauseCapture()
    fun readRows(): Map<MigrationKey, String>
    fun databaseFingerprint(): String = readRows().filterKeys { it.kind != "config" }.checksum()
    // 全部受保护媒体的路径到实际字节 SHA-256，排除暂存目录。
    fun readMedia(): Map<String, String>
    fun configuration(): String
    fun stage(batch: String, item: MigrationMedia): ByteArray
    fun place(batch: String, item: MigrationMedia)
    fun configure(plan: ImportPlan)
    fun expectedConfiguration(plan: ImportPlan, before: String): String
    fun mediaBaseline(items: List<MigrationMedia>): String = "{}"
    // 仅恢复本批持久化配置前值和专属新增文件，必须支持重复调用。
    fun restore(snapshot: RecoverySnapshot)
    fun recoveryEvidence(snapshot: RecoverySnapshot, committed: Boolean): String
    fun verifyEvidence(snapshot: RecoverySnapshot, committed: Boolean, evidence: String)
    fun readReceiptLock(): String? = null
    fun readProof(): String?
    fun writeProof(proof: String)
    fun discardProof()
    fun inputAttempt(): String? = null
    fun discardInput(snapshot: RecoverySnapshot) = Unit
    fun reapInputs() = Unit
    fun discardStage(batch: String)
}

// 序号由本机分配，只比较同一商户的有效遗忘屏障和后续选择顺序。
internal fun Map<MigrationKey, String>.persistedRows(): Map<MigrationKey, String> {
    val rows = toMutableMap()
    for ((key, raw) in this) when (key.kind) {
        "categoryArchive" -> if (!JSONObject(raw).getBoolean("selfArchived")) rows.remove(key)
        "categoryOrder" -> if (JSONObject(raw).getJSONArray("names").length() == 0) rows.remove(key)
        "forgottenThrough", "merchantChoices" -> {
            val value = JSONObject(raw)
            val barrier = if (key.kind == "merchantChoices") get(MigrationKey("forgottenThrough", key.uid)) else null
            require(value.integer("at") > (barrier?.let { JSONObject(it).integer("at") } ?: 0L))
            rows[key] = canonicalJson(value.put("at", if (barrier == null) 1 else 2))
        }
    }
    return rows
}

private fun Map<MigrationKey, String>.checksum(): String {
    val ordered = entries.sortedWith(compareBy({ it.key.kind }, { it.key.uid }))
    val hash = java.security.MessageDigest.getInstance("SHA-256")
    for ((key, value) in ordered) {
        hash.update(canonicalJson(JSONArray(listOf(key.kind, key.uid, value))).toByteArray())
    }
    return hash.digest().migrationHex()
}

// 只为有已接受引用的附件安排落位；已存在的同摘要原件仍逐件校验。
private fun ImportPlan.requiredMedia(): List<MigrationMedia> {
    val paths = mutableSetOf<String>()
    // 追加历史只统计合并尾部，本地前缀截图沿用原 owner，不进媒体清单。
    val appended = entities.filter { it.kind == "record" && it.action == "APPEND_HISTORY" }
        .mapNotNull { it.targetUid }.toSet()
    val written = entities.filter { it.action == "INSERT" || it.action == "UPDATE" }
        .map { MigrationKey(it.kind, requireNotNull(it.targetUid)) }
    for (key in written) {
        val value = expected[key] ?: continue
        when (key.kind) {
            "merchantIcons" -> paths.add("images/${JSONArray("[$value]").getString(0)}.bin")
            "histories" -> {
                val events = JSONArray(value)
                val start = if (key.uid in appended) target.copyData().optJSONObject("histories")
                    ?.rows(key.uid).orEmpty().size else 0
                for (i in start until events.length()) {
                    events.getJSONObject(i).textOrNull("asset")?.let { paths.add("images/$it.bin") }
                }
            }
        }
    }
    // 同摘要原件可能只复用不落盘，但仍须逐件校验并计入媒体检查。
    for ((key, value) in expected) if (key.kind == "attachments") {
        paths.add("originals/${JSONObject(value).getString("sha256")}.bin")
    }
    return source.attachmentManifest.filter { it.path in paths }
}

// SQLite 自身保存库页前态。外部前值先独立持久化，成功回执与业务写入在同一事务提交。
internal class RecoverySnapshot(val data: JSONObject) {
    val batch = data.getString("batch")
    val source = data.getString("source")
    val before = data.getString("before")
    val databaseBefore = data.getString("databaseBefore")
    val after = data.getString("after")
    val config = data.getString("config")
    val configAfter = data.textOrNull("configAfter")
    val inputAttempt = data.textOrNull("inputAttempt")
    val mediaBaseline = data.textOrNull("mediaBaseline")
    private fun paths(key: String) = data.getJSONObject(key).run { namesSet().associateWith { getString(it) } }
    val original = paths("original")
    val added = paths("added")
    fun encode(): String {
        return migrationSeal(data)
    }
    companion object {
        fun decode(raw: String): RecoverySnapshot {
            return RecoverySnapshot(migrationUnseal(raw))
        }
    }
}

internal val migrationDigestPattern = Regex("[a-f0-9]{64}")

internal fun migrationSeal(data: JSONObject): String {
    val payload = canonicalJson(data)
    return JSONObject().put("payload", payload).put("sha256", payload.toByteArray().migrationHash()).toString()
}

internal fun migrationUnseal(raw: String): JSONObject {
    val envelope = JSONObject(raw)
    check(envelope.namesSet() == setOf("payload", "sha256"))
    val payload = envelope.getString("payload")
    check(payload.toByteArray().migrationHash() == envelope.getString("sha256"))
    return JSONObject(payload)
}

internal data class MigrationRecoveryObservation(
    val status: String?, val batchId: String?, val step: String, val reason: String, val retryable: Boolean,
    val capturePaused: Boolean? = null
)

internal enum class MigrationErrorCode {
    E_BAD_UTF8, E_BAD_ZIP, E_CSV, E_RAW_DB, E_BAD_IMAGE, E_REVOKED, E_TREE_REVOKED,
    E_LOCKED, E_BAD_RECEIPT, E_PENDING_RECEIPT, E_UNAVAILABLE, E_INVALID
}

internal class DamagedMigrationReceipt(val batchId: String?, val reason: String) : IllegalStateException(reason)

// 游标和连接异常留给查询调用方；仅成功读出的异常内容属于损坏证据。
internal fun readCheckedMigrationReceipt(source: String, batch: String?, json: String?, checksum: String?): MigrationReport {
    val batchId = batch?.takeIf(migrationDigestPattern::matches)
    if (batchId == null || json == null || (source + json).toByteArray().migrationHash() != checksum) {
        throw DamagedMigrationReceipt(batchId, "回执校验失败：字段或摘要损坏")
    }
    val report = try {
        MigrationReport(json)
    } catch (_: Exception) {
        throw DamagedMigrationReceipt(batchId, "回执校验失败：报告结构损坏")
    }
    if (report.status != "COMMITTED" || report.batchId != batchId) {
        throw DamagedMigrationReceipt(batchId, "回执校验失败：报告状态或批次不符")
    }
    return report
}

internal data class MigrationReceiptLock(
    val sourceHash: String, val batchId: String?, val reason: String, val capturePaused: Boolean?
) {
    init {
        require(sourceHash.matches(migrationDigestPattern) && (batchId == null || batchId.matches(migrationDigestPattern)))
    }

    fun encode() = migrationSeal(JSONObject().put("sourceHash", sourceHash).put("batchId", batchId ?: JSONObject.NULL)
        .put("reason", reason).put("capturePaused", capturePaused ?: JSONObject.NULL))

    companion object {
        fun decode(raw: String): MigrationReceiptLock {
            val payload = migrationUnseal(raw)
            check(payload.namesSet() == setOf("sourceHash", "batchId", "reason", "capturePaused"))
            return MigrationReceiptLock(payload.getString("sourceHash"), payload.textOrNull("batchId"),
                payload.getString("reason"), if (payload.isNull("capturePaused")) null else payload.getBoolean("capturePaused"))
        }
    }
}

internal sealed interface ReceiptLookup {
    val state: String
    val errorCode: MigrationErrorCode? get() = null

    data object Pending : ReceiptLookup {
        override val state = "PendingReceipt"
        override val errorCode = MigrationErrorCode.E_PENDING_RECEIPT
    }
    data object Invalid : ReceiptLookup {
        override val state = "Invalid"
        override val errorCode = MigrationErrorCode.E_INVALID
    }
    data object Unavailable : ReceiptLookup {
        override val state = "Unavailable"
        override val errorCode = MigrationErrorCode.E_UNAVAILABLE
    }
    data object Absent : ReceiptLookup { override val state = "Absent" }
    data class Committed(val report: MigrationReport) : ReceiptLookup { override val state = "HistoricalCommitted" }
    data class BadReceipt(val batchId: String?, val reason: String, val capturePaused: Boolean? = null,
                          val evidenceSaved: Boolean? = null) : ReceiptLookup {
        override val state = "BadReceipt"
        override val errorCode = MigrationErrorCode.E_BAD_RECEIPT

        fun diagnosis() = buildString {
            append(reason)
            if (capturePaused == false) append("；采集暂停落盘失败")
            if (evidenceSaved == false) append("；闭锁证据落盘失败")
        }
    }
}

internal sealed interface MigrationSubmission {
    val report: MigrationReport
    val state: String
    val errorCode: MigrationErrorCode?
    data class Historical(override val report: MigrationReport, val sourceHash: String) : MigrationSubmission {
        override val state = "HistoricalCommitted"
        override val errorCode = null
    }
    data class Attempt(override val report: MigrationReport, val receipt: ReceiptLookup? = null,
                       override val errorCode: MigrationErrorCode? = receipt?.errorCode ?: when (report.status) {
                           "LOCKED" -> MigrationErrorCode.E_LOCKED
                           "BLOCKED" -> MigrationErrorCode.E_INVALID
                           else -> null
                       }) : MigrationSubmission {
        override val state = receipt?.state ?: "Attempt"
    }
}

private fun MigrationDatabase.validateReceipt(source: String): MigrationReport? = receipt(source)?.also {
    if (it.status != "COMMITTED" || !it.batchId.matches(migrationDigestPattern)) {
        throw DamagedMigrationReceipt(it.batchId.takeIf(migrationDigestPattern::matches), "回执校验失败：报告状态或批次不符")
    }
}

internal fun lookupMigrationReceipt(source: ImportPreview, db: MigrationDatabase, hasProof: () -> Boolean): ReceiptLookup {
    if (source.issues.isNotEmpty() || source.kind != SourceKind.ZIP ||
        !source.sourceHash.matches(migrationDigestPattern)) return ReceiptLookup.Invalid
    return try {
        if (db.pending() != null || hasProof()) ReceiptLookup.Pending
        else db.validateReceipt(source.sourceHash)?.let(ReceiptLookup::Committed) ?: ReceiptLookup.Absent
    } catch (error: DamagedMigrationReceipt) {
        ReceiptLookup.BadReceipt(error.batchId, error.reason)
    } catch (_: Exception) {
        ReceiptLookup.Unavailable
    }
}

internal fun ReceiptLookup.stopSubmission(plan: ImportPlan, verifiedSha: String): MigrationSubmission? = when (this) {
    ReceiptLookup.Absent -> null
    ReceiptLookup.Pending -> MigrationSubmission.Attempt(MigrationReport.result("BLOCKED", "迁移待恢复，请重新启动后复核", plan), this)
    ReceiptLookup.Invalid -> MigrationSubmission.Attempt(MigrationReport.result("BLOCKED", "备份未通过校验，请重新预览", plan), this)
    ReceiptLookup.Unavailable -> MigrationSubmission.Attempt(MigrationReport.result("BLOCKED", "暂时无法读取回执，请稍后重试", plan), this)
    is ReceiptLookup.BadReceipt -> MigrationSubmission.Attempt(
        MigrationReport.result("LOCKED", "${diagnosis()}，暂停写入", batch = batchId.orEmpty()), this)
    is ReceiptLookup.Committed -> MigrationSubmission.Historical(report, verifiedSha)
}

/** 验真的来源与供写入读取的私有快照只能一起传递。租约仍由选件方持有。 */
internal class VerifiedMigrationInput private constructor(private val lease: InputLease, val source: ImportPreview) {
    val file get() = lease.file
    companion object {
        fun verify(lease: InputLease, plan: ImportPlan, available: Long,
                   imageCheck: (ByteArray) -> Unit): VerifiedMigrationInput? {
            if (plan.kind != SourceKind.ZIP || lease.sha256 != plan.sourceHash) return null
            return verifySnapshot(lease, available, imageCheck)
        }

        fun verify(lease: InputLease, source: ImportPreview, available: Long,
                   imageCheck: (ByteArray) -> Unit): VerifiedMigrationInput? {
            if (source.kind != SourceKind.ZIP || source.issues.isNotEmpty() || lease.sha256 != source.sourceHash) return null
            return verifySnapshot(lease, available, imageCheck)
        }

        private fun verifySnapshot(lease: InputLease, available: Long,
                                   imageCheck: (ByteArray) -> Unit): VerifiedMigrationInput? {
            val source = try {
                ArchiveManifest.inspectZip(lease.file, available, imageCheck)
            } catch (_: Exception) { return null }
            if (source.issues.isNotEmpty() || source.sourceHash != lease.sha256 || source.kind != SourceKind.ZIP) return null
            return VerifiedMigrationInput(lease, source)
        }
    }

}

// 接入者还必须持有 Store 全局写锁，启动时在开放任何读写前调用 recover。
internal class MigrationCommit(
    private val db: MigrationDatabase, private val resources: MigrationResources,
    private val plan: ImportPlan?, private val checkpoint: (String) -> Unit = {}
) {
    companion object {
        private val lock = Any()

        fun applyVerified(input: VerifiedMigrationInput, plan: ImportPlan,
                          engine: (VerifiedMigrationInput) -> MigrationCommit): MigrationSubmission =
            engine(input).applySubmission(plan.planId, plan.decisionHash, input.source)
    }

    fun recover(): MigrationReport? = recoverObserved { }

    fun recoverObserved(observe: (MigrationRecoveryObservation) -> Unit): MigrationReport? = synchronized(lock) {
        var step = "noPending"
        var paused: Boolean? = null
        var batch: String? = null
        val result = recoverInternal(
            progress = { next -> step = next },
            identify = { batch = it },
            capture = { paused = it }
        )
        observe(MigrationRecoveryObservation(result?.status, batch, step, result?.reason.orEmpty(),
            result?.status == "LOCKED" && step in setOf("pauseCapture", "readLockedReceipt"), paused))
        result
    }

    private fun recoverInternal(
        progress: (String) -> Unit,
        identify: (String) -> Unit,
        capture: (Boolean?) -> Unit
    ): MigrationReport? {
        var batch = ""
        var step = "readJournal"
        fun at(next: String) { step = next; progress(next) }
        fun identifySnapshot(raw: String): RecoverySnapshot = RecoverySnapshot.decode(raw).also {
            check(it.batch.matches(migrationDigestPattern) && it.source.matches(migrationDigestPattern))
            batch = it.batch
            identify(batch)
        }
        try {
            at("readReceiptLock")
            resources.readReceiptLock()?.let { raw ->
                at("decodeReceiptLock")
                val marker = MigrationReceiptLock.decode(raw)
                marker.batchId?.let { batch = it; identify(it) }
                capture(marker.capturePaused)
                at("readLockedReceipt")
                val checked = try {
                    val receipt = db.validateReceipt(marker.sourceHash)
                    if (receipt == null) "原回执行缺失" else "原回执已变化，需人工复核"
                } catch (error: DamagedMigrationReceipt) {
                    error.batchId?.takeIf { batch.isEmpty() }?.let { batch = it; identify(it) }
                    error.reason
                }
                val pause = when (marker.capturePaused) {
                    true -> ""
                    false -> "；首次采集暂停落盘失败"
                    null -> "；首次采集暂停落盘结果未知"
                }
                at("verifyLockedReceipt")
                return MigrationReport.result("LOCKED", "${marker.reason}；复查：$checked$pause，暂停写入", batch = batch)
            }
            at("readJournal")
            val pending = db.pending()
            val pendingSnapshot = pending?.let {
                at("decodePending")
                identifySnapshot(it)
            }
            at("readProof")
            val proof = resources.readProof()?.let {
                at("decodeProof")
                migrationUnseal(it)
            }
            if (pending == null && proof == null) {
                at("reapInputs")
                resources.reapInputs()
                at("noPending")
                return null
            }
            at("decodeProof")
            val saved = pending ?: requireNotNull(proof).getString("pending")
            val snapshot = pendingSnapshot ?: identifySnapshot(saved)
            at("readReceipt")
            val receipt = db.validateReceipt(snapshot.source)
            val committed = receipt != null
            if (receipt != null) check(receipt.status == "COMMITTED" && receipt.batchId == batch)
            val status = if (committed) "COMMITTED" else "ROLLED_BACK"
            val receiptHash = receipt?.json?.toByteArray()?.migrationHash().orEmpty()
            at("verifyProof")
            if (proof != null) {
                check(proof.namesSet() == setOf("version", "pending", "status", "receipt", "evidence"))
                check(proof.get("version") == 1 && proof.getString("pending") == saved &&
                    proof.getString("status") == status && proof.getString("receipt") == receiptHash)
            }
            if (pending != null) {
                at("pauseCapture")
                capture(false)
                resources.pauseCapture()
                capture(true)
            }
            if (!committed && proof == null) {
                at("compensate")
                // 回执丢失且库页已变化时保留外部原件，等待人工复核。
                check(resources.databaseFingerprint() == snapshot.databaseBefore)
                resources.restore(snapshot)
            }
            fun verifyTerminal() {
                if (committed) {
                    check(resources.readRows().persistedRows().checksum() == snapshot.after &&
                        resources.readMedia() == snapshot.original + snapshot.added)
                } else {
                    check(resources.databaseFingerprint() == snapshot.databaseBefore && resources.configuration() == snapshot.config)
                    check(resources.readRows().checksum() == snapshot.before && resources.readMedia() == snapshot.original)
                }
            }
            at("verifyTerminal")
            verifyTerminal()
            val evidence = proof?.getString("evidence") ?: resources.recoveryEvidence(snapshot, committed)
            resources.verifyEvidence(snapshot, committed, evidence)
            if (proof == null) {
                at("publishProof")
                resources.writeProof(migrationSeal(JSONObject().put("version", 1).put("pending", saved)
                    .put("status", status).put("receipt", receiptHash).put("evidence", evidence)))
                checkpoint("afterRecoveryProofPublished")
            }
            at("discardStage")
            resources.discardStage(batch)
            resources.discardInput(snapshot)
            checkpoint("afterStageDiscarded")
            at("verifyAfterCleanup")
            verifyTerminal()
            resources.verifyEvidence(snapshot, committed, evidence)
            if (pending != null) {
                at("clearPending")
                db.clearPending(batch)
                checkpoint("afterPendingCleared")
            }
            at("discardProof")
            resources.discardProof()
            at("reapInputs")
            resources.reapInputs()
            at(if (pending == null) "noPending" else "complete")
            return if (pending == null) null else receipt ?: MigrationReport.result(
                "ROLLED_BACK", "本批已恢复到导入前状态", batch = batch)
        } catch (error: Exception) {
            val reason = when (step) {
                "readReceiptLock" -> "无法读取回执闭锁证据"
                "decodeReceiptLock" -> "回执闭锁证据损坏"
                "readLockedReceipt" -> "回执闭锁仍有效，暂时无法复查原回执"
                "readJournal" -> "无法读取待恢复日志"
                "decodePending" -> "待恢复日志损坏"
                "readProof" -> "无法读取终态证明"
                "decodeProof" -> "终态证明结构或摘要损坏"
                "verifyProof" -> "终态证明与批次、回执或状态不符"
                "readReceipt" -> (error as? DamagedMigrationReceipt)?.reason ?: "无法核验批次回执"
                "pauseCapture" -> "采集暂停落盘失败"
                "verifyTerminal", "verifyAfterCleanup" -> "账本、配置或媒体终态复核失败"
                "compensate" -> "导入前状态复核或补偿失败"
                else -> "恢复步骤 $step 未完成"
            }
            return MigrationReport.result("LOCKED", "$reason，暂停写入", batch = batch)
        }
    }

    fun applyImport(planId: String, decisionHash: String): MigrationReport = applySubmission(planId, decisionHash).report

    private fun applySubmission(planId: String, decisionHash: String, snapshot: ImportPreview? = null): MigrationSubmission = synchronized(lock) {
        val request = plan ?: return@synchronized blocked()
        if (request.kind != SourceKind.ZIP) return@synchronized blocked()
        val source = try {
            snapshot ?: resources.preview()
        } catch (_: Exception) { return@synchronized blocked() }
        if (source.issues.isNotEmpty() || source.kind != SourceKind.ZIP || source.sourceHash != request.sourceHash) {
            return@synchronized blocked()
        }
        // Wiring 先用只读连接查一次。进入排他后再确认没有新回执或待恢复日志。
        lookupMigrationReceipt(source, db) { resources.readProof() != null || resources.readReceiptLock() != null }
            .stopSubmission(request, source.sourceHash)?.let { return@synchronized it }
        if (planId != request.planId || decisionHash != request.decisionHash || !request.canApply) return@synchronized blocked()
        val current = try {
            val target = resources.target()
            val checked = MigrationPlanner.planImport(source, target, request.decisions)
            require(checked.planId == planId && checked.canApply && checked.expected == request.expected)
            require(checked.accountPlans == request.accountPlans && checked.entities == request.entities)
            require(resources.hasSpace(checked))
            checked
        } catch (_: Exception) { return@synchronized blocked() }
        val report = try {
            commit(current)
        } catch (_: Exception) {
            recover() ?: blocked().report
        }
        MigrationSubmission.Attempt(if (report.status == "COMMITTED" && report.batchId != current.batchId) {
            MigrationReport.result("LOCKED", "迁移回执批次不匹配，暂停写入", current)
        } else report)
    }

    private fun blocked() = MigrationSubmission.Attempt(
        MigrationReport.result("BLOCKED", "计划、来源、目标或剩余空间已变化，请重新预览", plan))

    private fun commit(current: ImportPlan): MigrationReport {
        val before = current.target.copyData().migrationRows()
        check(resources.readRows() == before)
        val original = resources.readMedia()
        val items = current.requiredMedia()
        val required = items.associate { it.path to it.sha256 }
        check(required.all { (path, hash) -> path !in original || original[path] == hash })
        val added = required - original.keys
        val configuration = resources.configuration()
        val baseline = resources.mediaBaseline(items)
        val snapshot = RecoverySnapshot(JSONObject().put("batch", current.batchId).put("source", current.sourceHash)
            .put("before", before.checksum()).put("after", current.expected.persistedRows().checksum())
            .put("databaseBefore", resources.databaseFingerprint())
            .put("config", configuration).put("configAfter", resources.expectedConfiguration(current, configuration))
            .put("inputAttempt", resources.inputAttempt() ?: JSONObject.NULL)
            .put("mediaBaseline", baseline)
            .put("original", JSONObject(original)).put("added", JSONObject(added)))
        db.prepare(snapshot.encode())
        checkpoint("afterPendingPrepared")
        resources.pauseCapture()
        for (item in items) {
            val bytes = resources.stage(current.batchId, item)
            check(bytes.size.toLong() == item.length && bytes.migrationHash() == item.sha256)
        }
        db.transaction {
            check(resources.readRows() == before && resources.readMedia() == original)
            db.write(current)
            checkpoint("afterRecordWrite")
            for (item in items) if (item.path in added) resources.place(current.batchId, item)
            checkpoint("afterMediaPlacement")
            resources.configure(current)
            checkpoint("afterConfigSave")
            checkpoint("duringReconcile")
            db.finish(current, MigrationReport.result("COMMITTED", "对账通过，采集已暂停", current, required, added.size))
            checkpoint("afterReceiptBeforeCommit")
            // 逐实体核对实际持久层，既捕获等额互换，也覆盖原有行、来源、配置、共享引用与追加登记。
            // 必须在回执与登记落库之后、事务提交之前完成，恢复证明才与回读一致。
            check(resources.readRows().persistedRows() == current.expected.persistedRows() && resources.readMedia() == original + added)
            checkpoint("afterReconcileBeforeCommit")
        }
        checkpoint("afterCommitBeforeReply")
        return recover() ?: MigrationReport.result("LOCKED", "提交标记缺失，暂停写入", current)
    }
}
