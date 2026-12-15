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
    // 全部受保护媒体的路径到实际字节 SHA-256，排除暂存目录。
    fun readMedia(): Map<String, String>
    fun configuration(): String
    fun stage(batch: String, item: MigrationMedia): ByteArray
    fun place(batch: String, item: MigrationMedia)
    fun configure(plan: ImportPlan)
    // 仅恢复本批持久化配置前值和专属新增文件，必须支持重复调用。
    fun restore(configuration: String, added: Map<String, String>)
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
    for ((key, value) in expected) when (key.kind) {
        "merchantIcons" -> paths.add("images/${JSONArray("[$value]").getString(0)}.bin")
        "histories" -> {
            val events = JSONArray(value)
            for (i in 0 until events.length()) events.getJSONObject(i).textOrNull("asset")?.let { paths.add("images/$it.bin") }
        }
        "attachments" -> paths.add("originals/${JSONObject(value).getString("sha256")}.bin")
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
    private fun paths(key: String) = data.getJSONObject(key).run { namesSet().associateWith { getString(it) } }
    val original = paths("original")
    val added = paths("added")
    fun encode(): String {
        val payload = canonicalJson(data)
        return JSONObject().put("payload", payload).put("sha256", payload.toByteArray().migrationHash()).toString()
    }
    companion object {
        fun decode(raw: String): RecoverySnapshot {
            val envelope = JSONObject(raw)
            val payload = envelope.getString("payload")
            check(payload.toByteArray().migrationHash() == envelope.getString("sha256"))
            return RecoverySnapshot(JSONObject(payload))
        }
    }
}

// 接入者还必须持有 Store 全局写锁，启动时在开放任何读写前调用 recover。
internal class MigrationCommit(
    private val db: MigrationDatabase, private val resources: MigrationResources,
    private val plan: ImportPlan?, private val checkpoint: (String) -> Unit = {}
) {
    private companion object { val lock = Any() }

    fun recover(): MigrationReport? = synchronized(lock) {
        try {
            val snapshot = RecoverySnapshot.decode(db.pending() ?: return@synchronized null)
            val receipt = db.receipt(snapshot.source)
            resources.pauseCapture()
            if (receipt == null) {
                // 回执丢失且库页已变化时保留外部原件，等待人工复核。
                check(resources.readRows().filterKeys { it.kind != "config" }.checksum() == snapshot.databaseBefore)
                resources.restore(snapshot.config, snapshot.added)
                check(resources.configuration() == snapshot.config)
                check(resources.readRows().checksum() == snapshot.before && resources.readMedia() == snapshot.original)
            } else {
                check(receipt.status == "COMMITTED" && receipt.batchId == snapshot.batch)
                check(resources.readRows().persistedRows().checksum() == snapshot.after && resources.readMedia() == snapshot.original + snapshot.added)
            }
            resources.discardStage(snapshot.batch)
            db.clearPending(snapshot.batch)
            receipt ?: MigrationReport.result("ROLLED_BACK", "本批已恢复到导入前状态", batch = snapshot.batch)
        } catch (_: Exception) {
            MigrationReport.result("LOCKED", "恢复日志或持久层复核失败，暂停写入")
        }
    }

    fun applyImport(planId: String, decisionHash: String): MigrationReport = synchronized(lock) {
        fun blocked() = MigrationReport.result("BLOCKED", "计划、来源、目标或剩余空间已变化，请重新预览", plan)
        val recovery = recover()
        if (recovery?.status == "LOCKED") return@synchronized recovery
        val request = plan ?: return@synchronized blocked()
        if (planId != request.planId || decisionHash != request.decisionHash || !request.canApply) return@synchronized blocked()
        val receipt = try { db.receipt(request.sourceHash) } catch (_: Exception) {
            return@synchronized MigrationReport.result("LOCKED", "回执校验失败，暂停写入", request)
        }
        if (receipt != null) return@synchronized receipt
        val current = try {
            val source = resources.preview()
            val target = resources.target()
            val checked = MigrationPlanner.planImport(source, target, request.decisions)
            require(checked.planId == planId && checked.canApply && checked.expected == request.expected)
            require(checked.accountPlans == request.accountPlans && checked.entities == request.entities)
            require(resources.hasSpace(checked))
            checked
        } catch (_: Exception) { return@synchronized blocked() }
        try {
            commit(current)
        } catch (_: Exception) {
            recover() ?: blocked()
        }
    }

    private fun commit(current: ImportPlan): MigrationReport {
        val before = current.target.copyData().migrationRows()
        check(resources.readRows() == before)
        val original = resources.readMedia()
        val items = current.requiredMedia()
        val required = items.associate { it.path to it.sha256 }
        check(required.all { (path, hash) -> path !in original || original[path] == hash })
        val added = required - original.keys
        val snapshot = RecoverySnapshot(JSONObject().put("batch", current.batchId).put("source", current.sourceHash)
            .put("before", before.checksum()).put("after", current.expected.persistedRows().checksum())
            .put("databaseBefore", before.filterKeys { it.kind != "config" }.checksum())
            .put("config", resources.configuration()).put("original", JSONObject(original)).put("added", JSONObject(added)))
        db.prepare(snapshot.encode())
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
            // 逐实体核对实际持久层，既捕获等额互换，也覆盖原有行、来源、配置和共享引用。
            check(resources.readRows().persistedRows() == current.expected.persistedRows() && resources.readMedia() == original + added)
            db.finish(current, MigrationReport.result("COMMITTED", "对账通过，采集已暂停", current, required, added.size))
            checkpoint("afterReceiptBeforeCommit")
        }
        checkpoint("afterCommitBeforeReply")
        return recover() ?: MigrationReport.result("LOCKED", "提交标记缺失，暂停写入", current)
    }
}
