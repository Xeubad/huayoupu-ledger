package net.ankio.ledger.data

import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.Money
import org.json.JSONObject

internal data class MigrationBalance(val uid: String, val kind: String, val beforeCents: Long?,
                                     val deltaCents: Long, val afterCents: Long?, val basis: String,
                                     val confirmed: Boolean)

// 影响只按本批实际写入的流水累计。新账户另取快照或手填期末。
internal class BalanceChanges(private val accounts: Map<String, JSONObject>) {
    private val partial = mutableSetOf<String>()
    private val changes = mutableMapOf<String, Long>()
    private fun type(uid: String) = AccountType.valueOf(accounts.getValue(uid).getString("type"))
    private fun add(uid: String, amount: Long) {
        changes[uid] = Math.addExact(changes[uid] ?: 0L, amount)
    }

    fun record(row: JSONObject, action: String, previous: JSONObject?) {
        // 追加识别历史不改账单金额，账户不产生任何增量，也不需要期末确认。
        if (action == "APPEND_HISTORY") return
        val uid = row.textOrNull("accountUid") ?: return
        if (action != "INSERT") partial.add(uid)
        if (action !in setOf("INSERT", "UPDATE")) return
        fun effect(value: JSONObject): Long {
            require(value.textOrNull("accountUid") == uid)
            val amount = if (value.getString("state") == "POSTED") AccountPostings.effect(type(uid),
                value.integer("amount"), Direction.valueOf(value.getString("direction"))) else 0L
            require(amount == value.integer("accountEffect"))
            return amount
        }
        add(uid, effect(row) - (previous?.let(::effect) ?: 0L))
    }

    fun transfer(row: JSONObject, action: String) {
        val from = row.getString("fromUid")
        val to = row.getString("toUid")
        if (action != "INSERT") {
            partial.add(from)
            partial.add(to)
            return
        }
        require(from != to)
        val amount = row.integer("amountCents")
        val outgoing = AccountTransfers.effect(type(from), amount, true)
        val incoming = AccountTransfers.effect(type(to), amount, false)
        require(outgoing == row.integer("fromEffect") && incoming == row.integer("toEffect"))
        add(from, outgoing)
        add(to, incoming)
    }

    fun resolve(uid: String, before: Long?, skip: Boolean, confirmation: Resolution?): MigrationBalance {
        val account = accounts.getValue(uid)
        val kind = account.getString("type")
        if (skip) return MigrationBalance(uid, kind, before, 0, before, "SKIP", confirmation == null)
        val delta = changes[uid] ?: 0L
        val basis = when {
            before != null -> "DELTA"
            uid in partial -> "MANUAL"
            else -> "SNAPSHOT"
        }
        val after = when (basis) {
            "DELTA" -> Math.addExact(requireNotNull(before), delta)
            "MANUAL" -> confirmation?.cents
            else -> account.integer("amountCents")
        }
        val accepted = if (before != null && uid !in changes && confirmation == null) true else
            confirmation?.action == basis && confirmation.cents == (if (before == null) after else delta)
        return MigrationBalance(uid, kind, before, delta, after, basis,
            accepted && after != null && after in -Money.MAX_CENTS..Money.MAX_CENTS)
    }
}
