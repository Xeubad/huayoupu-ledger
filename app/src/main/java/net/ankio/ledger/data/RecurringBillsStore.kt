package net.ankio.ledger.data

import android.content.Context
import net.ankio.ledger.core.Capture
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.Money
import net.ankio.ledger.core.ParsedBill
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.core.Source
import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.WeekFields
import java.util.UUID

/** 周期账单 / 固定订阅规则。支持按周、按月、按年循环，自动计算到期提醒与每月固定支出估算。 */
data class RecurringBillRule(
    val id: String,
    val title: String,
    val direction: Direction,
    val amountCents: Long,
    val category: String,
    val accountUid: String = "",
    val cycle: String = CYCLE_MONTHLY,
    val dayOfMonth: Int = 1,
    val dayOfWeek: Int = 1,
    val monthOfYear: Int = 1,
    val note: String = "",
    val enabled: Boolean = true,
    val lastPostedPeriod: String = "",
) {
    fun currentPeriodKey(today: LocalDate): String = when (cycle) {
        CYCLE_WEEKLY -> {
            val wf = WeekFields.ISO
            "${today.get(wf.weekBasedYear())}-W${today.get(wf.weekOfWeekBasedYear()).toString().padStart(2, '0')}"
        }
        CYCLE_YEARLY -> today.year.toString()
        else -> today.format(MONTH_FORMAT)
    }

    fun isDue(today: LocalDate): Boolean {
        if (!enabled) return false
        val period = currentPeriodKey(today)
        if (lastPostedPeriod == period) return false
        return when (cycle) {
            CYCLE_WEEKLY -> today.dayOfWeek.value >= dayOfWeek.coerceIn(1, 7)
            CYCLE_YEARLY -> {
                val targetMonth = monthOfYear.coerceIn(1, 12)
                val maxDay = LocalDate.of(today.year, targetMonth, 1).lengthOfMonth()
                val target = LocalDate.of(today.year, targetMonth, dayOfMonth.coerceIn(1, maxDay))
                !today.isBefore(target)
            }
            else -> {
                val targetDay = dayOfMonth.coerceIn(1, today.lengthOfMonth())
                today.dayOfMonth >= targetDay
            }
        }
    }

    /** 换算为月均固定金额（分），用于统计固定订阅/开销占比。 */
    fun monthlyNormalizedCents(): Long {
        if (!enabled) return 0L
        return when (cycle) {
            CYCLE_WEEKLY -> amountCents * 52L / 12L
            CYCLE_YEARLY -> amountCents / 12L
            else -> amountCents
        }
    }

    fun toJson(today: LocalDate): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("direction", direction.name)
        .put("amountCents", amountCents)
        .put("category", category)
        .put("accountUid", accountUid)
        .put("cycle", cycle)
        .put("dayOfMonth", dayOfMonth)
        .put("dayOfWeek", dayOfWeek)
        .put("monthOfYear", monthOfYear)
        .put("note", note)
        .put("enabled", enabled)
        .put("lastPostedPeriod", lastPostedPeriod)
        .put("due", isDue(today))
        .put("monthlyCents", monthlyNormalizedCents())

    companion object {
        const val CYCLE_WEEKLY = "WEEKLY"
        const val CYCLE_MONTHLY = "MONTHLY"
        const val CYCLE_YEARLY = "YEARLY"
        private val MONTH_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM")

        fun fromJson(obj: JSONObject): RecurringBillRule? {
            val id = obj.optString("id").trim().ifEmpty { return null }
            val title = obj.optString("title").trim().ifEmpty { return null }
            val amount = obj.optLong("amountCents", 0L)
            if (amount !in 1..Money.MAX_CENTS) return null
            val direction = if (obj.optString("direction").equals("INCOME", ignoreCase = true)) Direction.INCOME else Direction.EXPENSE
            val cycle = when (obj.optString("cycle").uppercase()) {
                CYCLE_WEEKLY -> CYCLE_WEEKLY
                CYCLE_YEARLY -> CYCLE_YEARLY
                else -> CYCLE_MONTHLY
            }
            return RecurringBillRule(
                id = id,
                title = title.take(60),
                direction = direction,
                amountCents = amount,
                category = obj.optString("category").trim().ifEmpty { if (direction == Direction.INCOME) "其他收益" else "其他" },
                accountUid = obj.optString("accountUid").trim(),
                cycle = cycle,
                dayOfMonth = obj.optInt("dayOfMonth", 1).coerceIn(1, 31),
                dayOfWeek = obj.optInt("dayOfWeek", DayOfWeek.MONDAY.value).coerceIn(1, 7),
                monthOfYear = obj.optInt("monthOfYear", 1).coerceIn(1, 12),
                note = obj.optString("note").trim().take(200),
                enabled = obj.optBoolean("enabled", true),
                lastPostedPeriod = obj.optString("lastPostedPeriod").trim(),
            )
        }
    }
}

class RecurringBillsStore(
    context: Context,
    private val todayProvider: () -> LocalDate = { LocalDate.now() },
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val prefs = context.applicationContext.getSharedPreferences("recurring_bills", Context.MODE_PRIVATE)

    @Synchronized
    fun rules(): List<RecurringBillRule> {
        val raw = prefs.getString(KEY_RULES, null) ?: return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                array.optJSONObject(i)?.let(RecurringBillRule::fromJson)?.let(::add)
            }
        }
    }

    @Synchronized
    fun save(input: JSONObject): RecurringBillRule {
        val current = rules().toMutableList()
        val id = input.optString("id").trim().ifEmpty { UUID.randomUUID().toString() }
        val existing = current.firstOrNull { it.id == id }
        val title = input.optString("title").trim()
        require(title.isNotEmpty() && title.length <= 60) { "请填写周期账单名称" }
        val amountCents = input.optLong("amountCents", 0L)
        require(amountCents in 1..Money.MAX_CENTS) { "请填写有效金额" }
        val direction = if (input.optString("direction").equals("INCOME", ignoreCase = true)) Direction.INCOME else Direction.EXPENSE
        val cycle = when (input.optString("cycle").uppercase()) {
            RecurringBillRule.CYCLE_WEEKLY -> RecurringBillRule.CYCLE_WEEKLY
            RecurringBillRule.CYCLE_YEARLY -> RecurringBillRule.CYCLE_YEARLY
            else -> RecurringBillRule.CYCLE_MONTHLY
        }
        val rule = RecurringBillRule(
            id = id,
            title = title,
            direction = direction,
            amountCents = amountCents,
            category = input.optString("category").trim().ifEmpty { if (direction == Direction.INCOME) "其他收益" else "其他" },
            accountUid = input.optString("accountUid").trim(),
            cycle = cycle,
            dayOfMonth = input.optInt("dayOfMonth", existing?.dayOfMonth ?: 1).coerceIn(1, 31),
            dayOfWeek = input.optInt("dayOfWeek", existing?.dayOfWeek ?: 1).coerceIn(1, 7),
            monthOfYear = input.optInt("monthOfYear", existing?.monthOfYear ?: 1).coerceIn(1, 12),
            note = input.optString("note").trim().take(200),
            enabled = input.optBoolean("enabled", existing?.enabled ?: true),
            lastPostedPeriod = existing?.lastPostedPeriod ?: "",
        )
        val idx = current.indexOfFirst { it.id == id }
        if (idx >= 0) current[idx] = rule else current.add(0, rule)
        persist(current)
        return rule
    }

    @Synchronized
    fun delete(id: String): Boolean {
        val current = rules().toMutableList()
        val removed = current.removeAll { it.id == id }
        if (removed) persist(current)
        return removed
    }

    @Synchronized
    fun postNow(id: String, store: LedgerStore): LedgerRecord {
        val current = rules().toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        require(idx >= 0) { "周期账单不存在" }
        val rule = current[idx]
        val today = todayProvider()
        val nowMs = clock()
        val record = LedgerRecord(
            capture = Capture(Source.MANUAL, "recurring:${rule.id}", rule.title, nowMs),
            bill = ParsedBill(
                amountCents = rule.amountCents,
                direction = rule.direction,
                merchant = rule.title,
                category = rule.category,
                occurredAt = nowMs,
                transactionId = null,
                reliable = true,
                reason = "",
            ),
            state = RecordState.POSTED,
            note = rule.note.ifBlank { "周期账单自动入账" },
            accountUid = rule.accountUid.ifBlank { null },
        )
        val saved = store.saveEdited(
            record = record,
            selectedAccountUid = rule.accountUid.ifBlank { null },
            accountSelectionSpecified = rule.accountUid.isNotBlank(),
        )
        current[idx] = rule.copy(lastPostedPeriod = rule.currentPeriodKey(today))
        persist(current)
        return saved
    }

    @Synchronized
    fun snapshot(): JSONObject {
        val today = todayProvider()
        val all = rules()
        val due = all.count { it.isDue(today) }
        val fixedExpense = all.filter { it.direction == Direction.EXPENSE }.sumOf { it.monthlyNormalizedCents() }
        val fixedIncome = all.filter { it.direction == Direction.INCOME }.sumOf { it.monthlyNormalizedCents() }
        return JSONObject()
            .put("dueCount", due)
            .put("monthlyFixedExpenseCents", fixedExpense)
            .put("monthlyFixedIncomeCents", fixedIncome)
            .put("rules", JSONArray().apply { all.forEach { put(it.toJson(today)) } })
    }

    private fun persist(list: List<RecurringBillRule>) {
        val today = todayProvider()
        val encoded = JSONArray().apply { list.forEach { put(it.toJson(today)) } }.toString()
        check(MigrationGate.process.write { prefs.edit().putString(KEY_RULES, encoded).commit() }) {
            "周期账单保存失败"
        }
    }

    private companion object {
        const val KEY_RULES = "rules_json"
    }
}
