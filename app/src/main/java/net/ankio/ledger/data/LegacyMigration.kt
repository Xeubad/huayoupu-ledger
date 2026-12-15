package net.ankio.ledger.data

import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.RecordState
import org.json.JSONArray
import org.json.JSONObject

internal object LegacyMigration {
    class NonEmpty : IllegalStateException("从旧版迁移需要空账本，当前账本已有数据")
    class Conflict : IllegalArgumentException("备份中同一账单标识对应不同内容，迁移已中止")
    class Mismatch : IllegalStateException("迁移对账失败，已回滚本次导入")

    data class Preview(val version: Int, val duplicates: Int, val missing: List<String>)

    // 比较原始字段，防止解码时的默认值和规范化掩盖冲突。对象键序无关，数组顺序有意义。
    private fun same(left: Any?, right: Any?): Boolean = when {
        left is JSONObject && right is JSONObject -> left.length() == right.length() &&
            left.keys().asSequence().all { right.has(it) && same(left.get(it), right.get(it)) }
        left is JSONArray && right is JSONArray -> left.length() == right.length() &&
            (0 until left.length()).all { same(left.get(it), right.get(it)) }
        else -> left == right
    }

    fun prepare(ledger: JSONObject): Preview {
        val version = LedgerBackup.validatedVersion(ledger)
        require(!ledger.has("histories") || ledger.optJSONObject("histories") != null) { "截图历史格式错误" }
        // 普通恢复按版本跳过后加的字段，迁移时不能因此静默丢失余额或关联。
        if (version == 1 && ledger.has("accounts")) {
            require(ledger.optJSONArray("accounts")?.length() == 0) { "备份版本与账户数据不符" }
        }
        if (version < 6) require(ledger.isNull("defaultAccountUid")) { "备份版本与默认账户不符" }
        if (version < 7 && ledger.has("channelDefaultAccounts")) {
            require(ledger.optJSONObject("channelDefaultAccounts")?.length() == 0) { "备份版本与渠道账户不符" }
        }
        if (version < 8 && ledger.has("transfers")) {
            require(ledger.optJSONArray("transfers")?.length() == 0) { "备份版本与转账记录不符" }
        }
        val records = ledger.getJSONArray("records")
        require(records.length() <= LedgerBackup.MAX_RECORDS) { "备份记录过多" }
        val unique = linkedMapOf<String, JSONObject>()
        for (index in 0 until records.length()) {
            val record = records.getJSONObject(index)
            if (version < 6) {
                require(record.isNull("accountUid") && (!record.has("accountEffect") || record.opt("accountEffect") == 0)) {
                    "备份版本与账单账户关联不符"
                }
            }
            val uid = requireNotNull(record.get("uid") as? String)
            val previous = unique[uid]
            if (previous == null) unique[uid] = record
            else if (!same(previous, record)) throw Conflict()
        }
        val duplicates = records.length() - unique.size
        if (duplicates > 0) ledger.put("records", JSONArray(unique.values))
        val missing = buildList {
            // 旧 ZIP 的 1 至 9 版均没有预算和分类排序，商户档案则是可选扩展。
            add("预算")
            add("分类排序")
            if (!ledger.has("merchantProfiles")) add("商户档案")
            if (version == 1) add("账户余额")
            if (version < 8) add("转账记录")
            if (!ledger.has("histories")) add("识别历史")
            if (!ledger.has("reimbursement")) add("报销资料")
        }
        return Preview(version, duplicates, missing)
    }

    fun validateReferences(backup: ValidatedBackup) {
        val metadata = backup.reimbursement ?: return
        val records = backup.records.associateBy { it.uid }
        val expenses = metadata.getJSONArray("expenses")
        for (index in 0 until expenses.length()) {
            val record = records[expenses.getJSONObject(index).getString("recordUid")]
            require(record?.state == RecordState.POSTED && record.bill.direction == Direction.EXPENSE) {
                "报销关联支出缺失或无效"
            }
        }
        val repayments = metadata.getJSONArray("repayments")
        for (index in 0 until repayments.length()) {
            val item = repayments.getJSONObject(index)
            require(item.isNull("sourceRecordUid") || item.getString("sourceRecordUid") in records) { "回款关联收入缺失" }
        }
    }

    // 分状态和收支方向核对笔数、净额及退款。逐笔再验一次，避免等额差错相抵。
    private fun totals(records: List<LedgerRecord>) = records.groupBy { it.state to it.bill.direction }.mapValues { (_, group) ->
        Triple(group.size, group.sumOf { it.bill.amountCents ?: 0L }, group.sumOf { it.bill.refund?.refundedCents ?: 0L })
    }

    fun reconcile(expected: ValidatedBackup, records: List<LedgerRecord>, accounts: List<LedgerAccount>,
                  transfers: List<AccountTransfer>) {
        if (records.size != expected.records.size || totals(records) != totals(expected.records)) throw Mismatch()
        val actual = records.associateBy { it.uid }
        for (record in expected.records) {
            val saved = actual[record.uid] ?: throw Mismatch()
            if (saved.state != record.state || saved.bill.direction != record.bill.direction ||
                saved.requiresDuplicateConfirmation != record.requiresDuplicateConfirmation ||
                saved.bill.amountCents != record.bill.amountCents || saved.bill.refund != record.bill.refund ||
                saved.accountUid != record.accountUid || saved.accountEffect != record.accountEffect) throw Mismatch()
        }
        if (transfers.size != expected.transfers.size || transfers.sumOf { it.amountCents } != expected.transfers.sumOf { it.amountCents } ||
            transfers.associateBy { it.uid } != expected.transfers.associateBy { it.uid }) throw Mismatch()
        val balances = accounts.associateBy { it.uid }
        if (accounts.size != expected.accounts.size) throw Mismatch()
        for (account in expected.accounts) {
            val saved = balances[account.uid] ?: throw Mismatch()
            if (saved.amountCents != account.amountCents || saved.type != account.type ||
                saved.includedInAssets != account.includedInAssets) throw Mismatch()
        }
    }
}
