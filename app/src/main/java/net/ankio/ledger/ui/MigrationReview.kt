package net.ankio.ledger.ui

import net.ankio.ledger.core.Money
import net.ankio.ledger.data.*
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

internal fun ValidatedBackup.canMergeLegacyJson() = accounts.isEmpty() && transfers.isEmpty() &&
    defaultAccountUid == null && channelDefaultAccounts.isEmpty() &&
    records.none { it.accountUid != null || it.accountEffect != 0L }

internal class MigrationApproval(
    private val plan: ImportPlan,
    private val submit: ((ImportPlan) -> MigrationReport)?
) {
    private val active = AtomicBoolean(true)

    fun cancel() = active.set(false)

    fun applyChecked(source: ImportPreview, target: TargetSnapshot): MigrationReport? {
        if (submit == null || !plan.canApply || !active.get()) return null
        if (source.issues.isNotEmpty() || source.sourceHash != plan.sourceHash ||
            target.rev != plan.targetRev || target.hash != plan.targetHash) {
            cancel()
            return null
        }
        val checked = MigrationPlanner.planImport(source, target, plan.decisions)
        if (!active.compareAndSet(true, false) || !checked.canApply || checked.planId != plan.planId ||
            checked.expected != plan.expected || checked.accountPlans != plan.accountPlans) return null
        return submit(checked).also {
            check(it.status != "COMMITTED" || it.batchId == checked.batchId) { "迁移回执批次不匹配" }
        }
    }
}

internal fun ImportPlan.choose(key: MigrationKey, action: String?, targetUid: String? = null): ImportPlan {
    // 决策会改变账户映射、关联范围和转账两侧的快照资格，所有余额都要重新核对。
    val next = decisions.filterNot { it.cents != null || (it.kind == key.kind && it.sourceUid == key.uid) }.toMutableList()
    if (action != null) next.add(Resolution(key.kind, key.uid, action, targetUid))
    return MigrationPlanner.planImport(source, target, next)
}

internal fun ImportPlan.confirmBalance(balance: MigrationBalance, manual: String? = null): ImportPlan? {
    if (balance !in accountPlans) return null
    val cents = when (balance.basis) {
        "DELTA" -> balance.deltaCents
        "SNAPSHOT" -> balance.afterCents ?: return null
        "MANUAL" -> {
            val input = manual?.trim() ?: return null
            val amount = Money.parseCents(input.removePrefix("-")) ?: return null
            if (input.startsWith('-')) -amount else amount
        }
        else -> return null
    }
    val next = decisions.filterNot { it.cents != null && it.sourceUid == balance.uid } +
        Resolution("account", balance.uid, balance.basis, cents = cents)
    return MigrationPlanner.planImport(source, target, next)
}

internal fun MigrationEntity.options(): List<String> = buildList {
    if (kind == "account") add("MAP")
    if (action == "REVIEW" && kind in setOf("record", "transfer")) add("INSERT")
    if (action == "CONFLICT" && kind in setOf("record", "config", "channelDefaultAccounts", "merchantChoices",
            "merchantProfiles", "forgottenThrough", "confirmedAliases", "categoryOrder", "categoryArchive",
            "categoryIcons", "categoryNames")) add("UPDATE")
    add("SKIP")
}

private val labels = mapOf(
    "EMPTY" to "空账本迁移", "MERGE" to "智能合并", "ASSET" to "资产", "LIABILITY" to "负债",
    "INSERT" to "新增", "DUPLICATE" to "完全重复", "REVIEW" to "疑似重复", "CONFLICT" to "冲突",
    "BLOCKED" to "不可导入", "SKIP" to "跳过", "MAP" to "映射", "UPDATE" to "更新",
    "SNAPSHOT" to "采用来源快照，不叠加流水", "MANUAL" to "部分导入，手填期末余额", "DELTA" to "仅计入净影响",
    "POSTED" to "已入账", "PENDING" to "待核", "IGNORED" to "已忽略", "EXPENSE" to "支出",
    "INCOME" to "收入", "UNKNOWN" to "方向未知", "record" to "账单", "records" to "账单",
    "accounts" to "账户", "account" to "账户", "transfer" to "转账", "transfers" to "转账",
    "histories" to "识别历史", "merchantIcons" to "商户图标", "category" to "分类", "customCategories" to "自定义分类",
    "categoryNames" to "分类别名", "categoryIcons" to "分类图标", "categoryOrder" to "分类排序",
    "categoryArchive" to "分类封存", "monthlyBudgetCents" to "月预算", "merchantProfiles" to "商户档案",
    "merchantChoices" to "商户手选", "forgottenThrough" to "遗忘记录", "confirmedAliases" to "商户别名",
    "channels" to "采集渠道", "config" to "设置", "defaultAccountUid" to "默认账户",
    "channelDefaultAccounts" to "渠道账户", "resultPopup" to "弹窗模板", "attachmentManifest" to "附件清单",
    "reimbursement" to "报销", "expenses" to "报销支出", "claims" to "报销单", "items" to "报销明细",
    "attachments" to "附件", "links" to "附件关联", "repayments" to "报销回款", "currency" to "币种",
    "archive" to "压缩包", "version" to "版本", "space" to "可用空间", "sections" to "分区",
    "images" to "图片", "originals" to "原件", "wechat" to "微信", "alipay" to "支付宝",
    "SMALL" to "小", "STANDARD" to "标准", "LARGE" to "大"
)

internal fun migrationLabel(key: String) = labels[key] ?: key
internal fun yuan(cents: Long) = "¥${Money.format(cents)}"
private const val exclusions = "不恢复凭据、权限、授权状态、回收站实体及恢复期限。旧库可能含已删除记录。"

private fun totalsText(counts: Map<String, MigrationTotal>, refunds: Map<String, Long>, transfers: Map<String, Long>) = buildString {
    append("账单 ${counts.values.sumOf { it.count }} 笔")
    for ((key, total) in counts) {
        append("\n${key.split('.').joinToString(" · ", transform = ::migrationLabel)} ${total.count} 笔 ${yuan(total.cents)}")
    }
    fun Map<String, Long>.amount(key: String) = yuan(getValue(key))
    if (refunds.isNotEmpty()) {
        append("\n退款 ${refunds["count"]} 笔 · 原额 ${refunds.amount("original")} · 累计 ${refunds.amount("refunded")} · 净额 ${refunds.amount("net")}")
    }
    if (transfers.isNotEmpty()) {
        append("\n转账 ${transfers["count"]} 笔 ${transfers.amount("amount")} · 转出端 ${transfers.amount("from")} · 转入端 ${transfers.amount("to")}")
    }
}

private fun assetText(accounts: List<JSONObject>, assets: Map<String, Long>) = listOf("ASSET", "LIABILITY").joinToString("\n") { kind ->
    "${migrationLabel(kind)} ${accounts.count { it.optString("type") == kind }} 个 · ${yuan(assets[kind] ?: 0L)}"
}

private fun mediaText(media: List<MigrationMedia>) = "已核验附件 ${media.size} 个 · ${media.sumOf { it.length }} 字节" +
    " · 引用缺失 0 · 重复内容 ${media.size - media.distinctBy { it.sha256 }.size} · 复用引用 ${media.sumOf { it.references - 1 }}"

internal fun sourceSummary(source: ImportPreview): String = buildString {
    val states = mapOf("PRESENT" to "已提供", "MISSING" to "旧包未提供", "CORRUPT" to "损坏", "UNSUPPORTED" to "不支持")
    if (source.issues.isEmpty()) {
        val data = source.manifest().getJSONObject("ledger")
        appendLine("${source.format} v${source.version} · 人民币")
        if (source.sections["accounts"] == "PRESENT") appendLine(assetText(data.rows("accounts"), source.assets))
        else appendLine("账户快照缺失，无法证明资产完整。")
        appendLine(totalsText(source.counts, source.refunds,
            source.transfers.takeIf { source.sections["transfers"] == "PRESENT" }.orEmpty()))
        if (source.duplicateRecords > 0) appendLine("包内重复账单 ${source.duplicateRecords} 笔")
        if (source.attachmentManifest.isNotEmpty() || source.sections["attachmentManifest"] == "PRESENT") {
            appendLine(mediaText(source.attachmentManifest))
        }
        if (source.sections["merchantChoices"] != "PRESENT") appendLine("旧包缺少手选来源，无法还原学习顺序。")
    } else appendLine(source.issues.joinToString("\n"))
    for ((state, label) in states) {
        val keys = source.sections.filterValues { it == state }.keys
        if (keys.isNotEmpty()) appendLine("\n$label · ${keys.joinToString("、", transform = ::migrationLabel)}")
    }
    append("\n$exclusions")
}

internal fun targetSummary(data: JSONObject): String = buildString {
    val accounts = data.rows("accounts")
    val records = data.rows("records")
    val assets = accounts.groupBy { it.getString("type") }.mapValues { (_, rows) -> rows.sumOf { it.integer("amountCents") } }
    appendLine(assetText(accounts, assets))
    appendLine(totalsText(recordTotals(records), refundTotals(records), transferTotals(data.rows("transfers"))))
    if (data.has("attachmentManifest")) {
        val media = data.rows("attachmentManifest")
        appendLine("附件 ${media.size} 个 · ${media.sumOf { it.integer("length") }} 字节 · 重复内容 ${media.size - media.distinctBy { it.getString("sha256") }.size} · 缺失待核验")
    } else appendLine("本地附件统计未提供")
    append(listOf("customCategories", "monthlyBudgetCents", "merchantProfiles", "resultPopup").joinToString(" · ") {
        migrationLabel(it) + if (data.isNull(it)) "未设置" else "已提供"
    })
}

internal fun balanceText(balance: MigrationBalance): String = with(balance) {
    val before = beforeCents?.let(::yuan) ?: "未建户"
    val after = afterCents?.let(::yuan) ?: if (basis == "SKIP") "未建户" else "待填写"
    "${migrationLabel(kind)} · ${migrationLabel(basis)}\n本地 $before · 流水净影响 ${yuan(deltaCents)} · 期末 $after"
}

internal fun reportTitle(report: MigrationReport) = when (report.status) {
    "COMMITTED" -> "迁移成功 · 对账报告"
    "BLOCKED" -> "迁移已阻止"
    "ROLLED_BACK" -> "迁移失败 · 已回滚"
    else -> "已停止写入 · 等待恢复"
}

internal fun reportSummary(report: MigrationReport): String = with(report) {
    fun JSONObject.counts() = namesSet().joinToString("、") { "${migrationLabel(it)} ${getInt(it)}" }.ifEmpty { "无" }
    fun JSONObject.amounts() = namesSet().associateWith { getLong(it) }
    buildString {
        appendLine("${migrationLabel(mode)} · 批次 ${batchId.take(12)}")
        if (reason.isNotEmpty()) appendLine(reason)
        if (status == "COMMITTED") {
            appendLine("已保存对账回执，采集已暂停。请保留原应用和备份。")
            appendLine("新增 ${inserted.counts()}\n更新 ${JSONObject(json).getJSONObject("updated").counts()}\n跳过及重复 ${skipped.counts()}")
            val totals = recordTotals.namesSet().associateWith {
                val row = recordTotals.getJSONObject(it)
                MigrationTotal(row.getInt("count"), row.getLong("cents"))
            }
            appendLine("本批写入\n${totalsText(totals, refunds.amounts(), transfers.amounts())}")
            appendLine("附件核验 ${mediaChecks.getInt("verified")} · 新增 ${mediaChecks.getInt("added")} · 复用 ${mediaChecks.getInt("reused")}")
        } else if (status == "LOCKED") appendLine("请保留原包，等待恢复完成后再操作。")
        else appendLine("请检查原因，重新选择原 ZIP 预览。")
        appendLine("冲突及关联处理 ${conflicts.length()} 项")
        if (missing.length() > 0) appendLine("旧包未提供 · " + (0 until missing.length()).joinToString("、") { migrationLabel(missing.getString(it)) })
        append(exclusions)
    }
}

internal fun JSONObject.centsOrNull(key: String) = if (isNull(key)) null else integer(key)

internal const val CLOUD_MIGRATION_GUIDE = "请用 WebDAV 或 S3 客户端将原始 ZIP 保存到本机，无需解压。然后打开拾账「设置 → 账单与备份 → 从旧版迁移」，选择原 ZIP 进行预览。"

// 规划器目前只标记疑重，不返回命中的本地键。此处仅生成核对提示，决策和写入仍由规划器负责。
internal fun ImportPlan.localDuplicateCandidates(item: MigrationEntity, local: Map<MigrationKey, String>,
                                                 sourceRow: String?): List<MigrationKey> {
    if (sourceRow == null || item.kind !in setOf("record", "transfer") ||
        (item.action != "REVIEW" && item.reason != "疑似重复交易")) return emptyList()
    val incoming = JSONObject(sourceRow)
    val fields = if (item.kind == "record") listOf("merchant", "occurredAt", "direction", "amount")
        else listOf("fromUid", "toUid", "occurredAt", "amountCents")
    if (item.kind == "transfer") {
        for (field in listOf("fromUid", "toUid")) {
            val uid = incoming.getString(field)
            val mapped = entities.firstOrNull { it.kind == "account" && it.sourceUid == uid }?.targetUid ?: uid
            incoming.put(field, mapped)
        }
    }
    fun identities(row: JSONObject) = row.optJSONArray("identities")?.let { ids ->
        (0 until ids.length()).mapTo(hashSetOf()) { canonicalJson(ids.get(it)) }
    }.orEmpty()
    val identities = identities(incoming)
    val transactionId = incoming.textOrNull("transactionId")?.takeIf { it.isNotBlank() }
    return local.asSequence().filter { (key, _) ->
        key.uid != item.sourceUid && (key.kind == item.kind || (item.kind == "record" && key.kind == "deleted"))
    }.filter { (_, value) ->
        val row = JSONObject(value)
        fields.all { canonicalJson(incoming.opt(it) ?: JSONObject.NULL) == canonicalJson(row.opt(it) ?: JSONObject.NULL) } ||
            (transactionId != null && transactionId == row.textOrNull("transactionId")) ||
            (identities.isNotEmpty() && identities(row).any { it in identities })
    }.map { it.key }.toList()
}

// 只呈现核对所需字段，避免带出原文、凭据或附件内容。
internal fun migrationValue(key: MigrationKey, rows: Map<MigrationKey, String>): String {
    val raw = rows[key] ?: return "未提供"
    fun name(uid: String) = rows[MigrationKey("account", uid)]?.let { JSONObject(it).optString("name") } ?: "未知账户"
    if (key.kind == "config" && key.uid == "monthlyBudgetCents") return "月预算 ${yuan(raw.toLong())}"
    if (key.kind == "channelDefaultAccounts" || key == MigrationKey("config", "defaultAccountUid")) {
        return "${migrationLabel(key.uid)} · ${name(org.json.JSONArray("[$raw]").getString(0))}"
    }
    if (key.kind == "histories") return "${org.json.JSONArray(raw).length()} 条历史 · ${key.uid.take(8)}"
    if (!raw.startsWith("{")) return "${migrationLabel(key.kind)} · ${key.uid.take(8)}"
    val row = JSONObject(raw)
    fun text(field: String) = row.opt(field) as? String
    fun money(field: String) = row.centsOrNull(field)?.let(::yuan)
    fun date(field: String) = if (row.isNull(field)) null else java.text.SimpleDateFormat(
        "yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date(row.optLong(field)))
    fun join(vararg values: String?) = values.filterNotNull().filter { it.isNotBlank() }.joinToString(" · ")
    val direction = migrationLabel(row.optString("direction").uppercase())
    return when (key.kind) {
        "account" -> join(row.optString("name"), migrationLabel(row.optString("type")), money("amountCents"), row.optString("kind"))
        "record", "deleted" -> {
            val refund = row.optJSONObject("refund")
            join(row.optString("merchant"), direction, money("amount"), migrationLabel(row.optString("state")),
                row.optString("category"), date("occurredAt"), text("accountUid")?.let(::name),
                refund?.let { "原额 ${yuan(it.integer("originalAmountCents"))}，累计退款 ${yuan(it.integer("refundedCents"))}" })
        }
        "transfer" -> join("${name(row.getString("fromUid"))} → ${name(row.getString("toUid"))}", money("amountCents"), date("occurredAt"))
        "config" -> if (key.uid == "resultPopup") buildString {
            append("弹窗模板 · 已选 ${row.getString("selected")}")
            for (slot in listOf("A", "B", "C")) {
                val style = row.getJSONObject(slot)
                append("\n$slot · ${migrationLabel(style.getString("size"))} · 宽 ${style.getInt("widthPercent")}%")
                append(" · 文字 ${style.getInt("textSp")}sp · 圆角 ${style.getInt("radiusDp")}dp · ${style.getInt("durationSeconds")} 秒")
            }
        } else migrationLabel(key.uid)
        "categoryOrder" -> join(direction, text("parent") ?: "一级分类", row.optJSONArray("names")?.let { names ->
            (0 until names.length()).joinToString("、") { names.getString(it) }
        })
        "categoryArchive" -> join(direction, row.optString("path"), if (row.optBoolean("selfArchived")) "封存" else "启用")
        "confirmedAliases" -> join(row.optString("alias"), row.optString("brand"))
        "category" -> join(direction, text("parent"), text("name"))
        "categoryNames" -> join(direction, text("path"), text("name"))
        "categoryIcons" -> join(direction, text("path"), text("icon"))
        "merchantProfiles" -> join(direction, text("name") ?: text("key"), text("category"), date("updatedAt"))
        "merchantChoices" -> join(direction, text("name") ?: text("key"), text("path"), text("mode"), date("at"))
        "forgottenThrough" -> join(direction, text("name") ?: text("key"), date("at"))
        "expenses", "claims", "items", "repayments" -> join(migrationLabel(key.kind), key.uid.take(8), money("amountCents"))
        else -> "${migrationLabel(key.kind)} · ${key.uid.take(8)}"
    }
}
