package net.ankio.ledger.data

import android.content.Context
import net.ankio.ledger.core.Money
import org.json.JSONObject

/** A recurring monthly expense limit plus optional per-category monthly limits and alert threshold. */
class MonthlyBudget(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("monthly_budget", Context.MODE_PRIVATE)

    fun cents(): Long = preferences.getLong("expense_limit_cents", 0L)

    fun set(cents: Long) {
        require(cents in 0..Money.MAX_CENTS) { "月限额无效" }
        check(MigrationGate.process.write { preferences.edit().putLong("expense_limit_cents", cents).commit() }) { "月限额保存失败，请重试" }
    }

    fun alertThreshold(): Int = preferences.getInt("alert_threshold_pct", 80).coerceIn(50, 100)

    fun setAlertThreshold(percent: Int) {
        val clamped = percent.coerceIn(50, 100)
        check(MigrationGate.process.write { preferences.edit().putInt("alert_threshold_pct", clamped).commit() }) { "预警阈值保存失败" }
    }

    fun categoryLimits(): Map<String, Long> {
        val raw = preferences.getString("category_limits_json", null) ?: return emptyMap()
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        return buildMap {
            for (key in obj.keys()) {
                val value = obj.optLong(key, 0L)
                if (key.isNotBlank() && value in 1..Money.MAX_CENTS) put(key, value)
            }
        }
    }

    @Synchronized
    fun setCategoryLimit(category: String, cents: Long) {
        val clean = category.trim()
        require(clean.isNotEmpty() && clean.length <= 64) { "分类名称无效" }
        require(cents in 0..Money.MAX_CENTS) { "分类限额无效" }
        val next = categoryLimits().toMutableMap()
        if (cents == 0L) next.remove(clean) else next[clean] = cents
        val encoded = JSONObject().apply { next.forEach { (k, v) -> put(k, v) } }.toString()
        check(MigrationGate.process.write { preferences.edit().putString("category_limits_json", encoded).commit() }) {
            "分类预算保存失败，请重试"
        }
    }

    fun snapshot(): JSONObject = JSONObject()
        .put("monthlyBudgetCents", cents())
        .put("alertThreshold", alertThreshold())
        .put("categories", JSONObject().apply { categoryLimits().forEach { (k, v) -> put(k, v) } })
}
