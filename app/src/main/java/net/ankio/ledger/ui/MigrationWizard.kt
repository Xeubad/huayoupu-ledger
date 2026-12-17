package net.ankio.ledger.ui

import android.net.Uri
import android.text.InputType
import android.widget.EditText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.ankio.ledger.data.*
import net.ankio.ledger.ledger
import net.ankio.ledger.core.Money
import org.json.JSONObject

internal class MigrationWizard(
    private val activity: MainActivity,
    private val readTarget: () -> TargetSnapshot?,
    private val submit: ((InputLease, ImportPlan) -> MigrationSubmission)? = null
) {
    companion object {
        private const val PAGE_SIZE = 8
    }

    private data class Review(
        val plan: ImportPlan,
        val incoming: Map<MigrationKey, String>,
        val local: Map<MigrationKey, String>,
        val accounts: List<JSONObject>,
        val sourceText: String,
        val targetText: String,
        val legacy: LegacyJsonPreview?
    ) {
        fun name(uid: String): String {
            val key = MigrationKey("account", uid)
            return (local[key] ?: incoming[key])?.let { JSONObject(it).getString("name") } ?: uid.take(12)
        }
    }

    private var current: MintDialog? = null
    private var work: Job? = null
    private var approval: MigrationApproval? = null
    private var selectedLease: InputLease? = null

    private fun releaseSelection() {
        val lease = selectedLease
        selectedLease = null
        lease?.close()
    }

    fun destroy() {
        activity.cancelWizardBackupRequests()
        approval?.cancel()
        approval = null
        work?.cancel()
        work = null
        releaseSelection()
        current?.dismiss()
        current = null
    }

    private fun page(title: String, closable: Boolean = true, body: MintDialog.() -> Unit): MintDialog {
        val sheet = MintDialog(activity, title, closable = closable)
        val old = current
        current = sheet
        old?.dismiss()
        sheet.dialog.setCancelable(closable)
        sheet.dialog.setOnDismissListener { if (current === sheet) destroy() }
        sheet.body()
        sheet.show()
        return sheet
    }

    private fun MintDialog.note(value: String) {
        content.addView(text(value).apply { setPadding(0, dp(8), 0, dp(6)) })
    }

    private fun MintDialog.cancelReview() {
        action("取消并丢弃预览") { destroy() }
    }

    private fun MintDialog.pages(size: Int, start: Int, navigate: (Int) -> Unit, row: (Int) -> Unit) {
        val end = minOf(start + PAGE_SIZE, size)
        if (size > PAGE_SIZE) label("第 ${start + 1}–$end 项，共 $size 项")
        for (index in start until end) row(index)
        if (start > 0) action("上一页") { navigate(start - PAGE_SIZE) }
        if (end < size) action("下一页") { navigate(end) }
    }

    private fun <T> load(title: String, committing: Boolean = false, read: () -> T, display: (T) -> Unit): Job {
        val progress = page(title, closable = !committing) {
            if (committing) note("正在复验原包、账本和决策。请等待对账结果。") else cancelReview()
        }
        return activity.uiScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { read() }
                if (current === progress && progress.dialog.isShowing) display(result)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (current !== progress || !progress.dialog.isShowing) return@launch
                if (committing) {
                    approval = null
                    page("未取得对账回执") {
                        note("迁移结果尚未确认，请保留原包，等待恢复核验。")
                    }
                } else guide("无法读取或核验备份和账本，请检查文件与可用空间后重选。")
            }
        }.also { work = it }
    }

    val isOpen get() = current != null
    val isCommitting get() = approval != null

    fun open(): Boolean {
        if (isOpen || activity.isFinishing || activity.isDestroyed) return false
        guide()
        return true
    }

    fun guide(error: String? = null) {
        releaseSelection()
        page("从旧版迁移") {
            if (error != null) label(error)
            note("在花有谱打开「账单与备份 → 完整备份」，将原 ZIP 保存到本机可选的位置。保留原应用和备份，先别卸载。")
            note("可选择完整 ZIP 或旧 JSON。旧 JSON 仅供核对，CSV、截图和裸数据库无法迁移。")
            if (submit == null) note("当前仅开放预览。")
            action("选择备份", true) { activity.pickWizardBackup() }
            action("查找本机备份") { activity.discoverWizardBackups() }
            action("授权共享子目录") { activity.pickWizardBackupDirectory() }
            action("取消") { destroy() }
        }
    }

    fun showCandidates(state: DiscoveryState, select: (Int) -> Unit, start: Int = 0, notice: String? = null) {
        page("本机备份候选") {
            if (notice != null) label(notice)
            note(if (state.oldAppVisible) "已发现花有谱。" else "未发现可访问的旧应用，可手动选择备份。")
            if (state.unavailableSources.isNotEmpty()) note("有来源不可访问，可重新授权或手动选择。")
            if (state.rows.isEmpty()) note("暂无可访问的候选。")
            pages(state.rows.size, start, { showCandidates(state, select, it, notice) }) { index ->
                val row = state.rows[index]
                val source = if (row.source == DiscoverySource.DOWNLOADS) "下载" else "已授权目录"
                val date = row.modifiedAt?.let { java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it)) }
                val metadata = listOfNotNull(source, row.size?.let { "$it 字节" }, date).joinToString(" · ")
                action(row.displayName) { select(index) }
                note(metadata)
            }
            action("刷新候选") { activity.discoverWizardBackups() }
            action("选择备份", true) { activity.pickWizardBackup() }
            action("授权共享子目录") { activity.pickWizardBackupDirectory() }
            action("返回导出指引") { activity.leaveWizardBackupCandidates(); guide() }
            cancelReview()
        }
    }

    fun checking(title: String) {
        releaseSelection()
        page(title) { cancelReview() }
    }

    fun showHistorical(report: MigrationReport) {
        releaseSelection()
        page("此备份已导入") {
            note(reportSummary(report, historical = true))
            action("选择其他备份") { guide() }
            action("完成", true) { destroy() }
        }
    }

    fun planPreview(source: ImportPreview): ImportPlan? {
        if (source.issues.isNotEmpty()) return null
        val target = try { readTarget() } catch (_: Exception) { null } ?: return null
        return MigrationPlanner.planImport(source, target, emptyList())
    }

    // 只读 Android QA 入口。正式选件入口另交付私有快照租约。
    @Suppress("UNUSED_PARAMETER")
    fun showPreview(uri: Uri, source: ImportPreview, plan: ImportPlan?) = showPreview(source, plan)

    fun showPreview(source: ImportPreview, plan: ImportPlan?, legacy: LegacyJsonPreview? = null, lease: InputLease? = null) {
        val summary = if (legacy == null) sourceSummary(source) else legacySummary(legacy)
        val review = plan?.let {
            val root = source.manifest()
            val incoming = root.getJSONObject("ledger").put("merchantIcons", root.getJSONObject("merchantIcons"))
            val local = it.target.copyData()
            Review(it, incoming.migrationRows(), local.migrationRows(), local.rows("accounts"),
                summary, targetSummary(local), legacy)
        }
        releaseSelection()
        overview(summary, review, legacy)
        selectedLease = lease
    }

    private fun legacySummary(legacy: LegacyJsonPreview) = buildString {
        val source = legacy.source
        appendLine("旧 JSON v${source.version} · 只读预览")
        appendLine(sourceSummary(source))
        if (legacy.notApplicable.isNotEmpty()) appendLine("版本不适用 · ${legacy.notApplicable.joinToString("、")}")
        if (legacy.missing.isNotEmpty()) appendLine("备份未提供 · ${legacy.missing.joinToString("、")}")
        appendLine("历史内嵌截图 ${legacy.screenshots.size} 张")
        appendLine("报销标记 ${legacy.reimbursementMarked} 笔 · 附件声明 ${legacy.reimbursementDeclarations} 份")
        append("缺原件 ${legacy.reimbursementDeclarations} 份 · 已核验原件 0 份")
    }

    private fun legacyBalances(rows: List<LegacyJsonBalance>, start: Int, back: () -> Unit) {
        page("来源余额与本地试算") {
            pages(rows.size, start, { legacyBalances(rows, it, back) }) { index ->
                val row = rows[index]
                label(row.label)
                note(buildString {
                    append(row.balanceCents?.let { "来源余额 ${yuan(it)}" } ?: "备份未提供余额")
                    row.projectedBalanceCents?.let { append(" · 试算期末 ${yuan(it)}") }
                    append(when {
                        row.status == "NOT_PROVIDED" -> ""
                        row.status == "VERIFIED" -> " · 试算与来源余额一致"
                        row.projectedBalanceCents != null -> " · 试算与来源余额有差额，尚未核实"
                        else -> " · 无法试算"
                    })
                })
            }
            action("返回", click = back)
            cancelReview()
        }
    }

    private fun legacyOriginals(legacy: LegacyJsonPreview, start: Int, back: () -> Unit) {
        page("报销附件缺原件明细") {
            pages(legacy.originals.size, start, { legacyOriginals(legacy, it, back) }) { index ->
                val original = legacy.originals[index]
                label("附件声明 ${original.ordinal} · 缺原件")
                note(if (original.affectedEntities.isEmpty()) "无账单关联" else
                    "影响 ${original.affectedEntities.size} 项关联资料，无法核对")
                val accounts = legacy.affectedAccounts(original)
                if (accounts.isNotEmpty()) note("受影响账户 · ${accounts.joinToString("、")}")
            }
            action("返回备份范围", click = back)
            cancelReview()
        }
    }

    private fun overview(summary: String, review: Review?, legacy: LegacyJsonPreview? = review?.legacy) {
        page(if (legacy == null) "核对备份范围" else "旧 JSON 只读预览") {
            label("来源备份")
            note(summary)
            val legacyRows = legacy?.balances(review?.plan).orEmpty()
            if (legacyRows.isNotEmpty()) action("查看来源余额与试算") {
                legacyBalances(legacyRows, 0) { overview(summary, review, legacy) }
            }
            if (legacy != null && legacy.originals.isNotEmpty()) action("查看缺原件明细") {
                legacyOriginals(legacy, 0) { overview(summary, review, legacy) }
            }
            if (review == null) {
                note("本地只读快照不可用，仅展示来源备份。")
            } else {
                label("本地账本 · ${migrationLabel(review.plan.mode)}")
                note(review.targetText)
                if (legacy == null && review.plan.source.sections["accounts"] != "PRESENT") note("缺少账户快照，无法证明资产完整。")
                action("核对冲突与余额", true) { resolve(review) }
            }
            action("重选备份") { guide() }
            cancelReview()
        }
    }

    private fun resolve(review: Review, notice: String? = null) {
        val plan = review.plan
        page(migrationLabel(plan.mode)) {
            if (notice != null) label(notice)
            note(if (review.legacy == null) "逐项核对来源与本地。调整决策后须重新确认受影响账户的余额。"
                else "仅展示来源与本地的试算结果。")
            val groups = plan.entities.groupBy { it.action }
            for (key in listOf("CONFLICT", "REVIEW", "BLOCKED", "MAP", APPEND_HISTORY, "UPDATE", "INSERT", "DUPLICATE", "SKIP")) {
                val items = groups[key] ?: continue
                action("${migrationLabel(key)} · ${items.size} 项") { entities(review, items, 0) }
            }
            val balances = plan.accountPlans
            if (review.legacy != null) {
                val rows = review.legacy.balances(plan)
                if (rows.isNotEmpty()) action("账户余额试算", true) { legacyBalances(rows, 0) { resolve(review) } }
            } else if (balances.isNotEmpty()) {
                action("账户余额 · 已核对 ${balances.count { it.confirmed }}/${balances.size}", true) { balances(review, 0) }
            }
            if (!plan.canApply) {
                label("待处理")
                note(plan.blockers.take(5).joinToString("\n"))
                if (plan.blockers.size > 5) note("共 ${plan.blockers.size} 项，请按上方分组核对。")
            } else if (review.legacy == null) action("复核迁移方案", true) { confirm(review) }
            action("返回备份范围") { overview(review.sourceText, review) }
            cancelReview()
        }
    }

    private fun entities(review: Review, items: List<MigrationEntity>, start: Int) {
        page(migrationLabel(items.first().action)) {
            pages(items.size, start, { entities(review, items, it) }) { index ->
                val item = items[index]
                val key = MigrationKey(item.kind, item.sourceUid)
                action("${migrationLabel(item.kind)} · ${migrationValue(key, review.incoming).take(100)}") {
                    detail(review, item) { entities(review, items, start) }
                }
            }
            action("返回方案") { resolve(review) }
        }
    }

    private fun detail(review: Review, item: MigrationEntity, back: () -> Unit) {
        val key = MigrationKey(item.kind, item.sourceUid)
        val localKey = MigrationKey(item.kind, item.targetUid ?: item.sourceUid)
        val deletedKey = MigrationKey("deleted", item.sourceUid)
        val candidates = review.plan.localDuplicateCandidates(item, review.local, review.incoming[key])
        val historyTargets = review.plan.historyAppendTargets(item, candidates, review.incoming)
        page("${migrationLabel(item.kind)} · ${migrationLabel(item.action)}") {
            if (item.reason.isNotBlank()) note(item.reason)
            if (review.legacy?.lacksOriginal(key) == true) note("缺少关联报销附件原件，无法核对此项。")
            label("来源")
            note(migrationValue(key, review.incoming))
            if (localKey in review.local) {
                label("本地")
                note(migrationValue(localKey, review.local))
            }
            if (item.kind == "record" && deletedKey in review.local) {
                label("本地已删除账单")
                note(migrationValue(deletedKey, review.local))
            }
            if (candidates.isNotEmpty()) {
                action("核对本地候选 · ${candidates.size} 项") {
                    duplicateCandidates(review, key, candidates, 0) { detail(review, item, back) }
                }
            } else if (item.action == "REVIEW") {
                note("疑似与本次备份中的另一笔交易重复，请返回清单核对。")
            }
            if (review.legacy != null) {
                action("返回清单", click = back)
                return@page
            }
            if (item.kind == "account") note("跳过账户将同时跳过关联流水和转账，并重算另一端的余额。")
            for (choice in item.options(hasHistoryTarget = historyTargets.isNotEmpty())) when (choice) {
                "MAP" -> action("映射到同类型本地账户") { mapAccount(review, key, 0) { detail(review, item, back) } }
                "INSERT" -> action("保留两笔，新增来源交易") { change(review, key, choice) }
                APPEND_HISTORY -> action(APPEND_HISTORY_CHOICE) {
                    selectHistoryTarget(review, key, historyTargets, 0) { detail(review, item, back) }
                }
                "UPDATE" -> {
                    val title = if (item.kind == "record") "核验并采用来源累计退款" else "用来源替换本地此项"
                    action(title) { change(review, key, choice) }
                }
                "SKIP" -> action(if (item.kind == "account") "跳过账户及关联组" else "保留本地，跳过来源") {
                    change(review, key, choice)
                }
            }
            if (review.plan.decisions.any { it.cents == null && it.kind == key.kind && it.sourceUid == key.uid }) {
                action("撤销选择，重新判断") { change(review, key, null) }
            }
            action("返回清单", click = back)
        }
    }

    private fun selectHistoryTarget(review: Review, source: MigrationKey, candidates: List<MigrationKey>,
                                    start: Int, back: () -> Unit) {
        page("选择保留的本地账单") {
            note("只在所选账单的历史末尾补入旧截图和识别记录。本地账单内容和余额保持原样。")
            label("来源")
            note(migrationValue(source, review.incoming))
            pages(candidates.size, start, { selectHistoryTarget(review, source, candidates, it, back) }) { index ->
                val key = candidates[index]
                note(migrationValue(key, review.local))
                val remark = JSONObject(review.local.getValue(key)).optString("note").trim()
                if (remark.isNotEmpty()) note("备注 · ${remark.take(80)}")
                action("补入这笔 · ${key.uid.takeLast(8)}") { change(review, source, APPEND_HISTORY, key.uid) }
            }
            action("返回交易明细", click = back)
            cancelReview()
        }
    }

    private fun duplicateCandidates(review: Review, source: MigrationKey, candidates: List<MigrationKey>,
                                    start: Int, back: () -> Unit) {
        page("核对本地候选") {
            label("来源")
            note(migrationValue(source, review.incoming))
            pages(candidates.size, start, { duplicateCandidates(review, source, candidates, it, back) }) { index ->
                val key = candidates[index]
                label(if (key.kind == "deleted") "本地已删除候选" else "本地候选")
                note(migrationValue(key, review.local))
            }
            action("返回交易明细", click = back)
        }
    }

    private fun mapAccount(review: Review, key: MigrationKey, start: Int, back: () -> Unit) {
        val type = JSONObject(review.incoming.getValue(key)).getString("type")
        val choices = review.accounts.filter { it.getString("type") == type }
        page("选择本地${migrationLabel(type)}账户") {
            note("来源 · ${migrationValue(key, review.incoming)}\n本地余额只计入本批实际净影响。")
            if (choices.isEmpty()) note("本地没有同类型账户。")
            pages(choices.size, start, { mapAccount(review, key, it, back) }) { index ->
                val row = choices[index]
                action("${row.getString("name")} · ${yuan(row.integer("amountCents"))}") {
                    change(review, key, "MAP", row.getString("uid"))
                }
            }
            action("返回", click = back)
        }
    }

    private fun change(review: Review, key: MigrationKey, choice: String?, target: String? = null) {
        load("正在重算关联与余额", read = { review.plan.choose(key, choice, target) }) { plan ->
            if (choice == APPEND_HISTORY && !plan.acceptsHistoryAppend(key, target)) {
                resolve(review, "当前方案无法补入旧截图与识别历史，可以改选新增或跳过。")
                return@load
            }
            val rejected = choice == "UPDATE" && plan.entities.any {
                it.kind == key.kind && it.sourceUid == key.uid && it.action == "CONFLICT"
            }
            resolve(review.copy(plan = plan), if (rejected) "无法安全更新，请核对后保留本地。" else null)
        }
    }

    private fun balances(review: Review, start: Int, readOnly: Boolean = false) {
        val plan = review.plan
        page("逐账户核对") {
            pages(plan.accountPlans.size, start, { balances(review, it, readOnly) }) { index ->
                val row = plan.accountPlans[index]
                val name = review.name(row.uid)
                label("$name · ${if (row.confirmed) "已核对" else "待核对"}")
                note(balanceText(row))
                if (readOnly || row.basis == "SKIP") return@pages
                val field = if (row.basis == "MANUAL") EditText(activity).apply {
                    hint = "手填期末余额（元）"
                    inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
                    setTextColor(MintDialog.INK)
                    content.addView(this)
                } else null
                if (!row.confirmed || field != null) action("确认 $name 的期末余额", true) {
                    val input = field?.text?.toString()
                    load("正在核对余额", read = { plan.confirmBalance(row, input) }) { next ->
                        if (next == null) resolve(review, "余额无效，请填写范围内的金额，最多两位小数。")
                        else balances(review.copy(plan = next), start)
                    }
                }
                val account = plan.entities.singleOrNull { it.kind == "account" && it.targetUid == row.uid }
                if (account != null) action("跳过 $name 及关联组") {
                    change(review, MigrationKey("account", account.sourceUid), "SKIP")
                }
            }
            action("返回方案", true) { if (readOnly) confirm(review) else resolve(review) }
            cancelReview()
        }
    }

    private fun confirm(review: Review) {
        if (review.legacy != null) return resolve(review)
        val plan = review.plan
        if (!plan.canApply) return resolve(review)
        page("复核迁移方案") {
            label(migrationLabel(plan.mode))
            note(plan.entities.groupingBy { it.action }.eachCount().map { "${migrationLabel(it.key)} ${it.value}" }.joinToString(" · "))
            if (plan.entities.any { it.kind == "record" && it.action == APPEND_HISTORY }) {
                note("选择补入历史的本地账单只会增加识别记录和截图，账单内容和余额保持原样。")
            }
            if (!plan.complete) note("这是合并或部分迁移，不能据此认定已完整恢复。")
            note("保留两笔可能造成重复入账。显式替换会改变本地配置或退款，手填余额将直接作为期末余额。请保留原应用和备份。")
            if (plan.accountPlans.isNotEmpty()) action("复查逐账户期末余额") { balances(review, 0, readOnly = true) }
            if (submit == null || selectedLease == null) note("当前仅预览，尚未开放写入。关闭后将丢弃本次方案。")
            else action("继续核对应用风险", true) { risk(review, submit) }
            action("返回调整") { resolve(review) }
            cancelReview()
        }
    }

    private fun risk(review: Review, commit: (InputLease, ImportPlan) -> MigrationSubmission) {
        check(review.legacy == null)
        page("确认应用到当前账本？") {
            note("应用会写入已核对的账单、余额、附件及所选设置，成功后暂停采集。失败时尝试回滚，恢复未完成会停止写入。")
            note("原包或账本有变化时须重新预览。应用开始后，请等待对账回执。")
            cancelReview()
            action("确认应用迁移方案", true) {
                if (current !== this || approval != null) return@action
                val lease = selectedLease ?: return@action
                val gate = MigrationApproval(review.plan)
                approval = gate
                selectedLease = null
                try {
                    val submission = load("正在应用迁移", committing = true, read = {
                        gate.applyVerified(review.plan.source) { commit(lease, it) }.also { result ->
                            if (result is MigrationSubmission.Attempt && result.report.status == "COMMITTED") {
                                activity.ledger.changed()
                            }
                        }
                    }) { result ->
                        approval = null
                        when (result) {
                            null -> guide("原包、账本或方案校验未通过，请重新预览。")
                            is MigrationSubmission.Historical -> showHistorical(result.report)
                            is MigrationSubmission.Attempt -> report(review, result)
                        }
                    }
                    // 即使 Activity 已销毁，也等待 IO 退出后再释放它在使用的快照。
                    submission.invokeOnCompletion { lease.close() }
                } catch (failure: Throwable) {
                    lease.close()
                    throw failure
                }
            }
        }
    }

    private fun report(review: Review, result: MigrationSubmission.Attempt) {
        val presentation = submissionPresentation(result)
        page(presentation.title) {
            note(presentation.summary)
            if (result.report.accountDiffs.length() > 0) action("查看账户差额") { reportRows(review, result, true, 0) }
            if (result.report.conflicts.length() > 0) action("查看冲突处理") { reportRows(review, result, false, 0) }
            if (presentation.canReselect) action("重新选择原 ZIP") { guide() }
            action("完成", true) { destroy() }
        }
    }

    private fun reportRows(review: Review, result: MigrationSubmission.Attempt, accounts: Boolean, start: Int) {
        val rows = if (accounts) result.report.accountDiffs else result.report.conflicts
        page(if (accounts) "账户差额" else "冲突处理") {
            pages(rows.length(), start, { reportRows(review, result, accounts, it) }) { index ->
                val row = rows.getJSONObject(index)
                val uid = row.getString("uid")
                val kind = row.getString("kind")
                if (accounts) {
                    label(review.name(uid))
                    note(balanceText(MigrationBalance(uid, kind, row.centsOrNull("beforeCents"), row.integer("deltaCents"),
                        row.centsOrNull("afterCents"), row.getString("basis"), true)))
                } else {
                    label("${migrationLabel(kind)} · ${migrationLabel(row.getString("action"))}")
                    note(migrationValue(MigrationKey(kind, uid), review.incoming) + "\n" + row.getString("reason"))
                }
            }
            action("返回报告") { report(review, result) }
        }
    }
}

internal data class SubmissionPresentation(val title: String, val summary: String, val canReselect: Boolean)

internal fun submissionPresentation(result: MigrationSubmission.Attempt): SubmissionPresentation {
    val report = result.report
    val code = when (result.receipt) {
        ReceiptLookup.Pending, is ReceiptLookup.BadReceipt, ReceiptLookup.Invalid, ReceiptLookup.Unavailable ->
            result.receipt.errorCode
        else -> result.errorCode?.takeIf { it == MigrationErrorCode.E_LOCKED }
    }
    if (code == null) {
        return SubmissionPresentation(reportTitle(report), reportSummary(report), report.status in setOf("BLOCKED", "ROLLED_BACK"))
    }
    val title = when (code) {
        MigrationErrorCode.E_PENDING_RECEIPT -> "迁移待恢复"
        MigrationErrorCode.E_BAD_RECEIPT -> "迁移回执无法核验"
        MigrationErrorCode.E_INVALID -> "备份未通过校验"
        MigrationErrorCode.E_UNAVAILABLE -> "暂时无法核验迁移回执"
        else -> reportTitle(report)
    }
    val summary = buildString {
        appendLine(code.backupNotice)
        if (report.batchId.isNotBlank()) appendLine("批次 ${report.batchId.take(12)}")
        append(report.reason)
    }.trimEnd()
    return SubmissionPresentation(title, summary, code in setOf(MigrationErrorCode.E_INVALID, MigrationErrorCode.E_UNAVAILABLE))
}
