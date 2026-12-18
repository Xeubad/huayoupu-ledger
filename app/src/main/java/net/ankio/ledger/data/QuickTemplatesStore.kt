package net.ankio.ledger.data

import android.content.Context
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.Money
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** 高频记账模板：一键套用金额、分类、方向与备注，1 秒完成日常高频记账。 */
class QuickTemplatesStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("quick_templates", Context.MODE_PRIVATE)

    @Synchronized
    fun list(): JSONArray {
        if (!prefs.getBoolean(KEY_SEEDED, false)) {
            val defaults = JSONArray()
                .put(templateObj("tpl-coffee", "日常咖啡", "EXPENSE", 1800L, "餐饮", "每日咖啡"))
                .put(templateObj("tpl-commute", "通勤地铁", "EXPENSE", 500L, "交通", "上下班通勤"))
                .put(templateObj("tpl-lunch", "工作午餐", "EXPENSE", 2500L, "餐饮", "午餐"))
            prefs.edit().putBoolean(KEY_SEEDED, true).putString(KEY_LIST, defaults.toString()).commit()
            return defaults
        }
        return runCatching { JSONArray(prefs.getString(KEY_LIST, "[]") ?: "[]") }.getOrDefault(JSONArray())
    }

    @Synchronized
    fun save(input: JSONObject): JSONObject {
        val name = input.optString("name").trim()
        require(name.isNotEmpty() && name.length <= 32) { "请填写模板名称" }
        val amountCents = input.optLong("amountCents", 0L)
        require(amountCents in 0..Money.MAX_CENTS) { "模板金额无效" }
        val direction = if (input.optString("direction").equals("INCOME", ignoreCase = true)) Direction.INCOME.name else Direction.EXPENSE.name
        val category = input.optString("category").trim().ifEmpty { if (direction == "INCOME") "其他收益" else "餐饮" }
        val note = input.optString("note").trim().take(120)
        val id = input.optString("id").trim().ifEmpty { UUID.randomUUID().toString() }
        val item = templateObj(id, name, direction, amountCents, category, note)

        val current = list()
        val updated = JSONArray()
        var replaced = false
        for (i in 0 until current.length()) {
            val row = current.optJSONObject(i) ?: continue
            if (row.optString("id") == id) {
                updated.put(item)
                replaced = true
            } else {
                updated.put(row)
            }
        }
        if (!replaced) updated.put(item)
        persist(updated)
        return item
    }

    @Synchronized
    fun delete(id: String): Boolean {
        val current = list()
        val updated = JSONArray()
        var removed = false
        for (i in 0 until current.length()) {
            val row = current.optJSONObject(i) ?: continue
            if (row.optString("id") == id) removed = true else updated.put(row)
        }
        if (removed) persist(updated)
        return removed
    }

    private fun persist(array: JSONArray) {
        check(MigrationGate.process.write { prefs.edit().putBoolean(KEY_SEEDED, true).putString(KEY_LIST, array.toString()).commit() }) {
            "模板保存失败"
        }
    }

    private fun templateObj(id: String, name: String, direction: String, amountCents: Long, category: String, note: String) =
        JSONObject()
            .put("id", id)
            .put("name", name)
            .put("direction", direction)
            .put("amountCents", amountCents)
            .put("category", category)
            .put("note", note)

    private companion object {
        const val KEY_SEEDED = "seeded_v1"
        const val KEY_LIST = "templates_json"
    }
}
