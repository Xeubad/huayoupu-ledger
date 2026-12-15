package net.ankio.ledger.data

import net.ankio.ledger.core.Direction
import org.json.JSONObject
import org.json.JSONArray

internal data class Resolution(val kind: String, val sourceUid: String, val action: String,
                               val targetUid: String? = null, val cents: Long? = null)
internal data class MigrationKey(val kind: String, val uid: String)
internal data class MigrationEntity(val kind: String, val sourceUid: String, val targetUid: String?,
                                    val contentHash: String, val action: String, val reason: String = "")
internal class TargetSnapshot(val rev: Long, data: JSONObject) {
    private val snapshot = canonicalJson(data)
    val hash = snapshot.toByteArray().migrationHash()
    fun copyData() = JSONObject(snapshot)
}
internal class ImportPlan(
    val source: ImportPreview, val target: TargetSnapshot, val decisions: List<Resolution>,
    val mode: String, val entities: List<MigrationEntity>, val accountPlans: List<MigrationBalance>,
    val blockers: List<String>, val decisionHash: String, val expected: Map<MigrationKey, String>
) {
    val sourceHash = source.sourceHash
    val targetRev = target.rev
    val targetHash = target.hash
    val batchId = "$sourceHash:$targetHash:$targetRev:$decisionHash".toByteArray().migrationHash()
    val planId = "migration-v1:$batchId".toByteArray().migrationHash()
    val canApply get() = blockers.isEmpty()
    val complete get() = mode == "EMPTY" && canApply && source.sections["accounts"] == "PRESENT" &&
        entities.none { it.action == "SKIP" }
}
// 只读快照以稳定键比较，避免将 SQLite 返回顺序当成内容改动。
private val merchantDigest = Regex("[a-f0-9]{64}")
private fun merchantIdentity(key: String): String =
    if (merchantDigest.matches(key)) key else requireNotNull(MerchantNames.key(key))

internal fun JSONObject.migrationRows(): Map<MigrationKey, String> = buildMap {
    fun row(kind: String, uid: String, value: Any) {
        require(put(MigrationKey(kind, uid), canonicalJson(value)) == null)
    }
    fun grouped(kind: String, group: String, name: String) = canonicalJson(JSONArray(listOf(kind, group, name)))
    for ((table, kind) in mapOf("records" to "record", "deletedRecords" to "deleted", "accounts" to "account",
        "transfers" to "transfer")) {
        rows(table).forEach { row(kind, it.getString("uid"), it) }
    }
    for (field in listOf("resultPopup", "monthlyBudgetCents", "defaultAccountUid")) {
        if (!isNull(field)) row("config", field, this@migrationRows.get(field))
    }
    for (field in listOf("histories", "merchantIcons", "channelDefaultAccounts")) {
        val obj = optJSONObject(field) ?: continue
        for (uid in obj.keys()) {
            if (field == "histories") {
                for (event in obj.rows(uid)) if (event.isNull("asset")) event.remove("asset")
            }
            row(field, uid, obj.get(uid))
        }
    }
    optJSONObject("customCategories")?.let { cats ->
        for (direction in listOf("expense", "income")) {
            val entries = cats.optJSONArray(direction) ?: continue
            for (index in 0 until entries.length()) {
                val value = entries.get(index)
                val cat = if (value is String) JSONObject().put("name", value).put("parent", JSONObject.NULL)
                    else JSONObject(value.toString())
                val identity = grouped(direction, cat.textOrNull("parent").orEmpty(), cat.getString("name"))
                row("category", identity, cat.put("direction", direction))
            }
        }
    }
    for ((kind, id) in mapOf("merchantProfiles" to "key", "merchantChoices" to "key", "forgottenThrough" to "key",
        "categoryOrder" to "parent", "categoryArchive" to "path", "categoryIcons" to "path", "categoryNames" to "path")) {
        for (item in rows(kind)) {
            if (id == "key") item.put("key", merchantIdentity(item.getString("key")))
            row(kind, grouped("scope", item.getString("direction"), item.textOrNull(id).orEmpty()), item)
        }
    }
    for (alias in rows("confirmedAliases")) {
        if (!alias.isNull("direction") && alias.has("brand")) {
            for (field in listOf("alias", "brand")) alias.put(field, merchantIdentity(alias.getString(field)))
        }
        row("confirmedAliases", grouped("alias", alias.textOrNull("direction").orEmpty(), alias.getString("alias")), alias)
    }
    optJSONObject("reimbursement")?.let { data ->
        for (kind in listOf("expenses", "claims", "items", "attachments", "links", "repayments")) {
            for (item in data.rows(kind)) {
                val uid = when (kind) {
                    "expenses", "items" -> item.getString("recordUid")
                    "links" -> item.getString("attachmentUid") + ":" + item.getString("recordUid")
                    else -> item.getString("uid")
                }
                row(kind, uid, item)
            }
        }
    }
}

internal object MigrationPlanner {
    fun planImport(source: ImportPreview, target: TargetSnapshot, decisions: List<Resolution>): ImportPlan {
        val choices = decisions.toList()
        val digest = canonicalJson(JSONArray(choices.map {
            JSONArray(listOf(it.kind, it.sourceUid, it.action, it.targetUid, it.cents))
        })).toByteArray().migrationHash()
        val issues = source.issues.toMutableList()
        val snapshot = target.copyData()
        val empty = runCatching { snapshot.migrationRows().isEmpty() }.getOrDefault(false)
        val mode = if (empty) "EMPTY" else "MERGE"
        val entities = mutableListOf<MigrationEntity>()
        val balances = mutableListOf<MigrationBalance>()
        val expected = linkedMapOf<MigrationKey, String>()
        if (issues.isEmpty()) try {
            val root = source.manifest()
            val ledger = root.getJSONObject("ledger").put("merchantIcons", root.getJSONObject("merchantIcons"))
            expected.putAll(snapshot.migrationRows())
            Planning(ledger, snapshot, choices, entities, balances, issues, expected).resolve()
        } catch (_: Exception) {
            issues.add("实体、引用或金额校验失败，请重新预览")
        }
        return ImportPlan(source, target, choices, mode, entities, balances, issues.distinct(), digest, expected)
    }
}

private class Planning(
    private val source: JSONObject, private val target: JSONObject, decisions: List<Resolution>,
    private val entities: MutableList<MigrationEntity>, private val balances: MutableList<MigrationBalance>,
    private val issues: MutableList<String>, private val expected: MutableMap<MigrationKey, String>
) {
    private val incoming = source.migrationRows()
    private val previous = expected.toMap()
    private val choices = mutableMapOf<MigrationKey, Resolution>()
    private val confirmations = mutableMapOf<String, Resolution>()
    private val skipped = mutableSetOf<String>()
    private val skippedRecords = mutableSetOf<String>()
    private val historyAppends = mutableSetOf<String>()
    private val mappings = mutableMapOf<String, String>()
    private val localAccounts = target.rows("accounts").associateBy { it.getString("uid") }
    private val accounts = localAccounts.toMutableMap()
    private val changes = BalanceChanges(accounts)

    init {
        for (decision in decisions) {
            if (decision.kind == "account" && decision.action in setOf("MANUAL", "DELTA", "SNAPSHOT")) {
                require(decision.targetUid == null && decision.cents != null)
                confirmations[decision.sourceUid] = decision
            } else {
                confirmations.clear()
                require(decision.cents == null && (decision.action == "MAP") == (decision.targetUid != null))
                choices[MigrationKey(decision.kind, decision.sourceUid)] = decision
            }
        }
    }

    fun resolve() {
        normalizeStoredRows()
        resolveAccounts()
        resolveTransactions("record", "records")
        resolveTransactions("transfer", "transfers")
        for ((key, raw) in incoming) if (key.kind !in setOf("account", "record", "transfer")) resolveDetail(key, raw)
        for ((uid, mapped) in mappings) {
            val before = localAccounts[mapped]?.integer("amountCents")
            val balance = changes.resolve(mapped, before, uid in skipped, confirmations.remove(mapped))
            balances.add(balance)
            if (!balance.confirmed) issues.add("余额未确认或超出范围：$mapped")
            if (uid !in skipped && balance.afterCents != null) {
                expected[MigrationKey("account", mapped)] = canonicalJson(accounts.getValue(mapped).put("amountCents", balance.afterCents))
            }
        }
        // 没有显式默认值时，AccountPostings.defaultUid 回读首个实际插入的账户。
        if (localAccounts.isEmpty()) balances.firstOrNull { it.basis != "SKIP" }?.let {
            expected.putIfAbsent(MigrationKey("config", "defaultAccountUid"), canonicalJson(it.uid))
        }
        if (choices.isNotEmpty() || confirmations.isNotEmpty()) issues.add("存在过期或未知决策")
        validateReferences()
    }

    // incoming 保留来源摘要。仅在规划副本上按各版本解码规则补齐数据库回读字段。
    private fun normalizeStoredRows() {
        val backup = ArchiveManifest.decode(source).first
        source.put("records", MigrationRecordCodec.encode(backup.records))
        val byUid = backup.accounts.associateBy { it.uid }
        for (row in source.rows("accounts")) {
            row.put("includedInAssets", byUid.getValue(row.getString("uid")).includedInAssets)
        }
        val histories = source.optJSONObject("histories") ?: return
        for ((uid, entries) in backup.histories) {
            val original = histories.rows(uid)
            histories.put(uid, JSONArray(entries.mapIndexed { index, restored ->
                LedgerBackup.historyJson(restored.entry).put("asset", original[index].textOrNull("asset"))
            }))
        }
    }

    private fun emit(key: MigrationKey, action: String, reason: String = "", target: String = key.uid,
                     value: String = incoming.getValue(key)) {
        val unresolved = action in setOf("CONFLICT", "REVIEW", "BLOCKED")
        if (unresolved) issues.add("${key.kind}：$reason")
        if (action == "INSERT" || action == "UPDATE") expected[MigrationKey(key.kind, target)] = value
        entities.add(MigrationEntity(key.kind, key.uid, target.takeUnless { unresolved || action == "SKIP" },
            incoming.getValue(key).toByteArray().migrationHash(), action, reason))
    }

    private fun resolveAccounts() {
        val names = localAccounts.values.mapTo(mutableSetOf()) { LedgerAccount.nameKey(it.getString("name")) }
        val used = mutableSetOf<String>()
        for (row in source.rows("accounts")) {
            val uid = row.getString("uid")
            val key = MigrationKey("account", uid)
            val choice = choices.remove(key)
            val mapped = choice?.targetUid ?: uid
            val local = localAccounts[mapped]
            fun metadata(value: JSONObject) = canonicalJson(JSONObject(value.toString()).apply { remove("amountCents") })
            val action = when {
                choice?.action == "SKIP" -> "SKIP"
                choice?.action == "MAP" && local?.getString("type") == row.getString("type") -> "MAP"
                choice != null -> "BLOCKED"
                local != null && metadata(local) == metadata(row) -> "MAP"
                local != null || !names.add(LedgerAccount.nameKey(row.getString("name"))) -> "CONFLICT"
                else -> "INSERT"
            }
            if (action !in setOf("INSERT", "MAP")) skipped.add(uid)
            if (!used.add(mapped)) issues.add("多个来源账户映射到同一账户")
            mappings[uid] = mapped
            accounts.putIfAbsent(mapped, row)
            emit(key, action, if (uid in skipped) "账户身份、名称或类型冲突" else "", mapped)
        }
    }

    private fun signatures(row: JSONObject, kind: String): List<String> = buildList {
        val fields = if (kind == "record") listOf("merchant", "occurredAt", "direction", "amount")
            else listOf("fromUid", "toUid", "occurredAt", "amountCents")
        add(canonicalJson(JSONArray(fields.map { row.opt(it) })))
        row.textOrNull("transactionId")?.takeIf { it.isNotBlank() }?.let { add("id:$it") }
        row.optJSONArray("identities")?.let { ids ->
            for (i in 0 until ids.length()) add("identity:" + canonicalJson(ids.get(i)))
        }
    }

    private fun resolveTransactions(kind: String, table: String) {
        val deleted = if (kind == "record") target.rows("deletedRecords") else emptyList()
        val seen = (target.rows(table) + deleted).flatMapTo(hashSetOf()) { signatures(it, kind) }
        val accountFields = if (kind == "record") listOf("accountUid") else listOf("fromUid", "toUid")
        for (row in source.rows(table)) {
            val uid = row.getString("uid")
            val key = MigrationKey(kind, uid)
            val choice = choices.remove(key)
            val skipGroup = accountFields.any { row.textOrNull(it) in skipped }
            for (field in accountFields) row.textOrNull(field)?.let { row.put(field, mappings.getValue(it)) }
            val content = canonicalJson(row)
            val old = previous[key]
            val identities = signatures(row, kind)
            val similar = identities.any { it in seen }
            val deletedHere = kind == "record" && MigrationKey("deleted", uid) in previous
            val reason = when {
                deletedHere -> "本地已删除"
                old != null && old != content -> "同一标识内容不同"
                old == null && similar -> "疑似重复交易"
                else -> ""
            }
            val action = when {
                skipGroup || choice?.action == "SKIP" -> "SKIP"
                deletedHere -> "BLOCKED"
                old == content -> "DUPLICATE"
                old != null && kind == "record" && choice?.action == "UPDATE" && validRefund(JSONObject(old), row) -> "UPDATE"
                old != null -> "CONFLICT"
                choice != null && choice.action != "INSERT" -> "BLOCKED"
                similar && choice == null -> "REVIEW"
                else -> "INSERT"
            }
            if (kind == "record" && action in setOf("INSERT", "UPDATE") && !validHistory(row, old)) {
                emit(key, "BLOCKED", "退款历史已跳过或与原交易不一致")
                skippedRecords.add(uid)
                continue
            }
            if (action == "INSERT") seen.addAll(identities)
            emit(key, action, reason, value = content)
            if (kind == "record") {
                if (action == "SKIP") skippedRecords.add(uid)
                changes.record(row, action, old?.let(::JSONObject))
            } else changes.transfer(row, action)
        }
    }

    private fun validHistory(row: JSONObject, old: String?): Boolean {
        val uid = row.getString("uid")
        val events = source.optJSONObject("histories")?.rows(uid).orEmpty()
        val refund = row.optJSONObject("refund")
        val first = events.firstOrNull()
        if (first?.getString("kind") == "payment") {
            if (first.integer("refundedCents") != 0L || !first.isNull("refundId") || !first.isNull("refundAmountCents")) return false
            if (refund != null && first.integer("amountCents") != refund.integer("originalAmountCents")) return false
        }
        if (refund == null) return true
        val prefix = target.optJSONObject("histories")?.rows(uid).orEmpty()
        // 旧版无明细时只能延续无明细的累计口径，不能舍弃本地已记录的单笔退款 ID。
        if (events.isEmpty()) return prefix.isEmpty() && refund.getString("mode") == "cumulative"
        if (choices[MigrationKey("histories", uid)]?.action == "SKIP" ||
            events.last().integer("refundedCents") != refund.integer("refundedCents")) return false
        if (old == null) return prefix.isEmpty()
        val previousRefund = JSONObject(old).optJSONObject("refund")?.integer("refundedCents") ?: 0L
        if ((prefix.lastOrNull()?.integer("refundedCents") ?: 0L) != previousRefund || prefix.size >= events.size) return false
        // 来源已通过 LedgerBackup.validateHistory。逐事件核对原始前缀，含退款 ID、金额、截图及顺序。
        if (prefix.indices.any { canonicalJson(prefix[it]) != canonicalJson(events[it]) }) return false
        if (prefix.isNotEmpty()) historyAppends.add(uid)
        return true
    }

    private fun validRefund(old: JSONObject, next: JSONObject): Boolean {
        val refund = next.optJSONObject("refund") ?: return false
        val prior = old.optJSONObject("refund")
        val original = refund.integer("originalAmountCents")
        val paidBack = prior?.integer("refundedCents") ?: 0L
        if (old.getString("state") != "POSTED" || old.textOrNull("transactionId").isNullOrBlank() ||
            original - paidBack != old.integer("amount") || refund.integer("refundedCents") <= paidBack) return false
        if (prior != null && (prior.get("provider") != refund.get("provider") ||
                prior.integer("originalAmountCents") != original || refund.getString("mode") != "cumulative")) return false
        fun payment(row: JSONObject) = canonicalJson(JSONObject(row.toString()).apply {
            remove("refund")
            remove("amount")
            remove("accountEffect")
        })
        return payment(old) == payment(next)
    }

    private fun resolveDetail(key: MigrationKey, raw: String) {
        val old = previous[key]
        val decision = choices.remove(key)
        val item = if (raw.startsWith("{")) JSONObject(raw) else null
        val accountRef = key.kind == "channelDefaultAccounts" || key == MigrationKey("config", "defaultAccountUid")
        val account = if (accountRef) JSONArray("[$raw]").getString(0) else null
        if (key.kind == "confirmedAliases" && requireNotNull(item).isNull("direction")) {
            emit(key, "SKIP", "旧版别名缺少方向，已跳过")
            return
        }
        val dependent = when (key.kind) {
            "histories", "merchantIcons" -> key.uid
            "expenses", "items", "links", "merchantChoices" -> item?.textOrNull("recordUid")
            "repayments" -> item?.textOrNull("sourceRecordUid")
            else -> null
        }
        val value = when {
            account != null -> canonicalJson(mappings.getValue(account))
            key.kind == "histories" -> canonicalJson(source.getJSONObject("histories").getJSONArray(key.uid))
            key.kind == "merchantChoices" && dependent != null -> {
                val record = JSONObject(incoming.getValue(MigrationKey("record", dependent)))
                val merchant = record.getString("merchant")
                requireNotNull(item)
                require(MerchantNames.key(merchant) == item.getString("key") &&
                    record.getString("direction") == item.getString("direction") && record.getString("category") == item.getString("path"))
                item.remove("recordUid")
                canonicalJson(item.put("name", merchant).put("mode", "SET"))
            }
            key.kind == "forgottenThrough" -> {
                requireNotNull(item)
                val choice = expected[MigrationKey("merchantChoices", key.uid)]
                val name = choice?.let { JSONObject(it).getString("name") } ?: item.textOrNull("name").orEmpty()
                require(name.isEmpty() || MerchantNames.key(name) == item.getString("key"))
                canonicalJson(item.put("name", name))
            }
            else -> raw
        }
        val forgotten = MigrationKey("forgottenThrough", key.uid)
        // 序号仅在同一库内可比。本机遗忘记录优先于任何外部旧偏好。
        val cutoff = incoming[forgotten]?.let { JSONObject(it).integer("at") }
        val localChoice = MigrationKey("merchantChoices", key.uid) in previous
        val obsolete = when (key.kind) {
            "merchantChoices" -> forgotten in previous || (cutoff != null && requireNotNull(item).integer("at") <= cutoff)
            "merchantProfiles" -> forgotten in previous || cutoff != null || localChoice ||
                !requireNotNull(item).optString("source").equals("user", ignoreCase = true) || old != null && old != value
            "forgottenThrough" -> old != null || localChoice || cutoff == 0L
            else -> false
        }
        val action = when {
            decision?.action == "SKIP" || dependent in skippedRecords || account in skipped || obsolete -> "SKIP"
            key.kind == "histories" && value == "[]" -> "SKIP"
            key.kind == "histories" && key.uid in historyAppends -> "UPDATE"
            old == value -> "DUPLICATE"
            old != null && decision?.action == "UPDATE" && key.kind in setOf("config", "channelDefaultAccounts",
                "merchantChoices", "merchantProfiles", "forgottenThrough", "categoryOrder",
                "categoryArchive", "categoryIcons", "categoryNames") -> "UPDATE"
            old != null -> "CONFLICT"
            decision != null && decision.action != "INSERT" -> "BLOCKED"
            else -> "INSERT"
        }
        emit(key, action, if (old != null && old != value) "本地配置或关联冲突" else "", value = value)
    }

    private fun validateReferences() {
        validateDirectory()
        val hashes = hashSetOf<String>()
        val categories = hashSetOf<Pair<String, String>>()
        fun references(kind: String, field: String) = expected.filterKeys { it.kind == kind }.values
            .mapTo(hashSetOf()) { JSONObject(it).getString(field) }
        val linked = references("links", "attachmentUid")
        val claimed = references("items", "claimUid")
        for ((key, value) in expected) {
            fun exists(kind: String, uid: String) = MigrationKey(kind, uid) in expected
            when (key.kind) {
                "attachments" -> require(key.uid in linked && hashes.add(JSONObject(value).getString("sha256")))
                "claims" -> if (key.uid !in claimed) issues.add("报销单缺少有效明细")
                "category" -> {
                    val category = JSONObject(value)
                    require(categories.add(category.getString("direction") to category.getString("name")))
                }
                "expenses", "histories", "merchantIcons" -> require(exists("record", key.uid))
                "items" -> require(exists("expenses", key.uid) && exists("claims", JSONObject(value).getString("claimUid")))
                "links" -> {
                    val link = JSONObject(value)
                    require(exists("expenses", link.getString("recordUid")) && exists("attachments", link.getString("attachmentUid")))
                }
                "repayments" -> {
                    val repayment = JSONObject(value)
                    require(exists("claims", repayment.getString("claimUid")))
                    repayment.textOrNull("sourceRecordUid")?.let { require(exists("record", it)) }
                }
            }
        }
    }

    private fun validateDirectory() {
        val paths = mutableMapOf<Pair<Direction, String>, String?>()
        for (side in Direction.entries) for (group in CategoryCatalog.groups(side)) {
            paths[side to group.name] = null
            for (name in group.children) paths[side to "${group.name}/$name"] = group.name
        }
        val categories = expected.filterKeys { it.kind == "category" }.values.map(::JSONObject)
        for (item in categories.sortedBy { !it.isNull("parent") }) {
            val side = Direction.valueOf(item.getString("direction").uppercase())
            val parent = item.textOrNull("parent")
            val name = item.getString("name")
            val path = side to (parent?.let { "$it/$name" } ?: name)
            if (path in paths || parent != null && (side to parent !in paths || paths[side to parent] != null)) {
                issues.add("分类路径歧义或上级缺失")
            }
            paths[path] = parent
        }
        val aliases = mutableSetOf<Pair<Direction, String>>()
        val brands = mutableSetOf<Pair<Direction, String>>()
        for ((key, raw) in expected) {
            if (key.kind !in setOf("categoryOrder", "categoryNames", "categoryArchive", "categoryIcons",
                    "merchantChoices", "confirmedAliases")) continue
            val item = JSONObject(raw)
            val side = Direction.valueOf(item.getString("direction"))
            when (key.kind) {
                "confirmedAliases" -> {
                    aliases.add(side to item.getString("alias"))
                    brands.add(side to item.getString("brand"))
                }
                "categoryOrder" -> {
                    val parent = item.textOrNull("parent")
                    if (parent != null) require(side to parent in paths && paths[side to parent] == null)
                    val names = item.getJSONArray("names")
                    for (i in 0 until names.length()) {
                        val name = names.getString(i)
                        val path = side to (parent?.let { "$it/$name" } ?: name)
                        require(path in paths && paths[path] == parent)
                    }
                }
                else -> if (item.optString("mode") != "AUTO") require(side to item.getString("path") in paths)
            }
        }
        if (aliases.any { it in brands }) issues.add("商户别名存在循环或多级指向")
    }
}
