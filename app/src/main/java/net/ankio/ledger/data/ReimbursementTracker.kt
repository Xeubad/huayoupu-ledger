package net.ankio.ledger.data

import android.content.Context
import org.json.JSONObject

/** 报销核销状态记录：以账单稳定 uid 为键，支持待报销 -> 已报销闭环追踪与撤回，不改动 SQLite 表结构。 */
class ReimbursementTracker(
    context: Context,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val prefs = context.applicationContext.getSharedPreferences("reimbursement_settlements", Context.MODE_PRIVATE)

    @Synchronized
    fun settledMap(): JSONObject =
        runCatching { JSONObject(prefs.getString(KEY_SETTLED, "{}") ?: "{}") }.getOrDefault(JSONObject())

    @Synchronized
    fun settle(uids: List<String>, note: String = "", linkedIncomeUid: String = ""): Int {
        val cleanNote = note.trim().take(120)
        val cleanLink = linkedIncomeUid.trim().take(80)
        val map = settledMap()
        val now = clock()
        var count = 0
        for (rawUid in uids) {
            val uid = rawUid.trim()
            if (uid.isEmpty()) continue
            map.put(uid, JSONObject()
                .put("settledAt", now)
                .put("note", cleanNote)
                .put("linkedIncomeUid", cleanLink))
            count++
        }
        check(MigrationGate.process.write { prefs.edit().putString(KEY_SETTLED, map.toString()).commit() }) {
            "报销状态保存失败"
        }
        return count
    }

    @Synchronized
    fun unsettle(uids: List<String>): Int {
        val map = settledMap()
        var count = 0
        for (rawUid in uids) {
            val uid = rawUid.trim()
            if (uid.isNotEmpty() && map.has(uid)) {
                map.remove(uid)
                count++
            }
        }
        check(MigrationGate.process.write { prefs.edit().putString(KEY_SETTLED, map.toString()).commit() }) {
            "报销撤回失败"
        }
        return count
    }

    private companion object {
        const val KEY_SETTLED = "settled_json"
    }
}
