package net.ankio.ledger.ui

import android.content.Intent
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
import org.json.JSONObject

internal class MigrationWizard(
    private val activity: MainActivity,
    private val readTarget: () -> TargetSnapshot?,
    private val submit: ((Uri, ImportPlan) -> MigrationReport)? = null
) {
    companion object {
        const val REQUEST = 19
        private const val PAGE_SIZE = 8
    }

    private data class Review(
        val uri: Uri,
        val plan: ImportPlan,
        val incoming: Map<MigrationKey, String>,
        val local: Map<MigrationKey, String>,
        val accounts: List<JSONObject>,
        val sourceText: String,
        val targetText: String
    ) {
        fun name(uid: String): String {
            val key = MigrationKey("account", uid)
            return (local[key] ?: incoming[key])?.let { JSONObject(it).getString("name") } ?: uid.take(12)
        }
    }

    private var current: MintDialog? = null
    private var picking = false
    private var work: Job? = null
    private var approval: MigrationApproval? = null

    fun destroy() {
        picking = false
        approval?.cancel()
        approval = null
        work?.cancel()
        work = null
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

    private fun <T> load(title: String, committing: Boolean = false, read: () -> T, display: (T) -> Unit) {
        val progress = page(title, closable = !committing) {
            if (committing) note("正在复验原包、账本和决策。请等待对账结果。") else cancelReview()
        }
        work = activity.uiScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { read() }
                if (current === progress && progress.dialog.isShowing) display(result)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (current !== progress || !progress.dialog.isShowing) return@launch
                if (committing) {
                    page("未取得对账回执") {
                        note("迁移结果尚未确认，请保留原包，等待恢复核验。")
                    }
                } else guide("无法读取或核验备份和账本，请检查文件与可用空间后重选。")
            }
        }
    }

    fun open(uri: Uri? = null) {
        if (current != null || picking || activity.isFinishing || activity.isDestroyed) return
        if (uri == null) guide() else inspect(uri)
    }

    private fun guide(error: String? = null) {
        page("从旧版迁移") {
            if (error != null) label(error)
            note("在原应用的「账单与备份」中导出完整 ZIP，保存到本机可选择的位置。保留原应用和备份，先别卸载。")
            note("在拾账选择刚导出的原 ZIP。请勿解压。CSV、截图和裸数据库无法迁移。")
            if (submit == null) note("当前仅开放预览，账单和余额不会变动。")
            action("选择原 ZIP", true) {
                if (picking || current !== this) return@action
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
                }
                picking = true
                current = null
                dismiss()
                try {
                    activity.startActivityForResult(intent, REQUEST)
                } catch (_: Exception) {
                    picking = false
                    guide("无法打开文件选择器，请重试。")
                }
            }
            action("取消") { destroy() }
        }
    }

    fun selected(uri: Uri?) {
        if (!picking) return
        picking = false
        if (uri != null) open(uri)
    }

    private fun readSource(uri: Uri) = requireNotNull(activity.contentResolver.openInputStream(uri)).use {
        ArchiveManifest.inspect(it, activity.cacheDir)
    }

    private fun inspect(uri: Uri) {
        load("正在核验原 ZIP", read = {
            val source = readSource(uri)
            val summary = sourceSummary(source)
            val target = if (source.issues.isEmpty()) readTarget() else null
            val review = target?.let {
                val root = source.manifest()
                val incoming = root.getJSONObject("ledger").put("merchantIcons", root.getJSONObject("merchantIcons"))
                val local = it.copyData()
                Review(uri, MigrationPlanner.planImport(source, it, emptyList()), incoming.migrationRows(),
                    local.migrationRows(), local.rows("accounts"), summary, targetSummary(local))
            }
            summary to review
        }) { (summary, review) ->
            overview(summary, review)
        }
    }

    private fun overview(summary: String, review: Review?) {
        page("核对备份范围") {
            label("来源备份")
            note(summary)
            if (review == null) {
                note("来源校验未通过或本地只读快照不可用，无法核对余额和继续迁移。")
            } else {
                label("本地账本 · ${migrationLabel(review.plan.mode)}")
                note(review.targetText)
                if (review.plan.source.sections["accounts"] != "PRESENT") note("缺少账户快照，无法证明资产完整。")
                action("核对冲突与余额", true) { resolve(review) }
            }
            action("重选原 ZIP") { guide() }
            cancelReview()
        }
    }

    private fun resolve(review: Review, notice: String? = null) {
        val plan = review.plan
        page(migrationLabel(plan.mode)) {
            if (notice != null) label(notice)
            note("逐项核对来源与本地。调整任一决策后，请重新确认所有受影响账户的余额。")
            val groups = plan.entities.groupBy { it.action }
            for (key in listOf("CONFLICT", "REVIEW", "BLOCKED", "MAP", "UPDATE", "INSERT", "DUPLICATE", "SKIP")) {
                val items = groups[key] ?: continue
                action("${migrationLabel(key)} · ${items.size} 项") { entities(review, items, 0) }
            }
            val balances = plan.accountPlans
            if (balances.isNotEmpty()) {
                action("账户余额 · 已核对 ${balances.count { it.confirmed }}/${balances.size}", true) { balances(review, 0) }
            }
            if (!plan.canApply) {
                label("待处理")
                note(plan.blockers.take(5).joinToString("\n"))
                if (plan.blockers.size > 5) note("共 ${plan.blockers.size} 项，请按上方分组核对。")
            } else action("复核迁移方案", true) { confirm(review) }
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
        page("${migrationLabel(item.kind)} · ${migrationLabel(item.action)}") {
            if (item.reason.isNotBlank()) note(item.reason)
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
            if (item.kind == "account") note("跳过账户将同时跳过关联流水和转账，并重算另一端的余额。")
            for (choice in item.options()) when (choice) {
                "MAP" -> action("映射到同类型本地账户") { mapAccount(review, key, 0) { detail(review, item, back) } }
                "INSERT" -> action("保留两笔，新增来源交易") { change(review, key, choice) }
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
        val plan = review.plan
        if (!plan.canApply) return resolve(review)
        page("复核迁移方案") {
            label(migrationLabel(plan.mode))
            note(plan.entities.groupingBy { it.action }.eachCount().map { "${migrationLabel(it.key)} ${it.value}" }.joinToString(" · "))
            if (!plan.complete) note("这是合并或部分迁移，不能据此认定已完整恢复。")
            note("保留两笔可能造成重复入账。显式替换会改变本地配置或退款，手填余额将直接作为期末余额。请保留原应用和备份。")
            if (plan.accountPlans.isNotEmpty()) action("复查逐账户期末余额") { balances(review, 0, readOnly = true) }
            if (submit == null) note("当前仅预览，尚未开放写入。关闭后将丢弃本次方案。")
            else action("继续核对应用风险", true) { risk(review, submit) }
            action("返回调整") { resolve(review) }
            cancelReview()
        }
    }

    private fun risk(review: Review, commit: (Uri, ImportPlan) -> MigrationReport) {
        page("确认应用到当前账本？") {
            note("应用会写入已核对的账单、余额、附件及所选设置，成功后暂停采集。失败时尝试回滚，恢复未完成会停止写入。")
            note("原包或账本有变化时须重新预览。应用开始后，请等待对账回执。")
            cancelReview()
            action("确认应用迁移方案", true) {
                if (current !== this || approval != null) return@action
                val gate = MigrationApproval(review.plan) { commit(review.uri, it) }
                approval = gate
                load("正在应用迁移", committing = true, read = {
                    val source = readSource(review.uri)
                    readTarget()?.let { gate.applyChecked(source, it) }
                }) { result ->
                    approval = null
                    if (result == null) guide("原包、账本或方案校验未通过，请重新预览。")
                    else {
                        if (result.status == "COMMITTED") activity.ledger.changed()
                        report(review, result)
                    }
                }
            }
        }
    }

    private fun report(review: Review, result: MigrationReport) {
        page(reportTitle(result)) {
            note(reportSummary(result))
            if (result.accountDiffs.length() > 0) action("查看账户差额") { reportRows(review, result, true, 0) }
            if (result.conflicts.length() > 0) action("查看冲突处理") { reportRows(review, result, false, 0) }
            if (result.status in setOf("BLOCKED", "ROLLED_BACK")) action("重新选择原 ZIP") { guide() }
            action("完成", true) { destroy() }
        }
    }

    private fun reportRows(review: Review, result: MigrationReport, accounts: Boolean, start: Int) {
        val rows = if (accounts) result.accountDiffs else result.conflicts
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
