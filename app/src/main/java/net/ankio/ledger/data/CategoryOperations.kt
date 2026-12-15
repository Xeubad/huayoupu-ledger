package net.ankio.ledger.data

import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import net.ankio.ledger.core.Direction
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** 实例由应用持有。目录和渠道写入都要先取得 store 的锁，再进入数据库事务。 */
internal class CategoryOperations(private val store: LedgerStore, private val channels: SharedPreferences) {
    companion object {
        private const val JOURNAL = "category_change_journal"
        private const val DEFAULT = "default_category:"

        fun create(db: SQLiteDatabase) {
            db.execSQL("""CREATE TABLE IF NOT EXISTS category_receipt(
                planId TEXT PRIMARY KEY NOT NULL,expectedRev INTEGER NOT NULL,rev INTEGER NOT NULL)""")
            db.execSQL("CREATE TABLE IF NOT EXISTS category_generation(id INTEGER PRIMARY KEY CHECK(id=1),rev INTEGER NOT NULL)")
        }

        fun bump(db: SQLiteDatabase): Long {
            check(db.inTransaction())
            db.execSQL("INSERT OR IGNORE INTO category_generation VALUES(1,0)")
            db.execSQL("UPDATE category_generation SET rev=rev+1 WHERE id=1")
            return revision(db)
        }

        private fun revision(db: SQLiteDatabase) = db.rawQuery("SELECT rev FROM category_generation WHERE id=1", null).use {
            if (it.moveToFirst()) it.getLong(0) else 0L
        }
    }

    private data class Pending(val request: CategoryTransfer, val rev: Long, val fingerprint: String)
    private val pending = linkedMapOf<String, Pending>()
    private class Stale : RuntimeException()

    private fun JSONObject.key(): Key = Key(Direction.valueOf(getString("direction")), getString("path"))
    private fun JSONObject.date(name: String) = if (isNull(name)) null else LocalDate.parse(getString(name))

    fun previewChange(json: String) = preview {
        val input = JSONObject(json)
        val kind = input.getString("kind")
        require(kind in setOf("RENAME", "DEMOTE", "REPARENT", "PROMOTE"))
        CategoryTransfer(kind, input.getJSONObject("sourceKey").key(),
            if (input.isNull("targetParent")) null else input.getJSONObject("targetParent").key(),
            if (kind == "RENAME") input.getString("newName") else null)
    }

    fun previewBills(json: String) = preview {
        val input = JSONObject(json)
        if (input.has("states")) {
            val states = input.getJSONArray("states")
            require(states.length() == 1 && states.getString(0) == "POSTED")
        }
        require(!input.has("includeChildren") || input.get("includeChildren") is Boolean)
        CategoryTransfer("BILLS", input.getJSONObject("fromKey").key(), input.getJSONObject("toKey").key(),
            includeChildren = input.optBoolean("includeChildren", false), from = input.date("fromDate"), through = input.date("throughDate"))
    }

    fun deleteBlockers(json: String) = preview { CategoryTransfer("DELETE", JSONObject(json).key()) }

    private fun preview(parse: () -> CategoryTransfer) = guarded { db, rev ->
        check(!channels.contains(JOURNAL))
        val request = parse()
        val plan = inspect(db, request)
        val id = if (plan.blockers.isEmpty()) UUID.randomUUID().toString() else ""
        if (id.isNotEmpty()) {
            if (pending.size >= 32) pending.remove(pending.keys.first())
            pending[id] = Pending(request, rev, plan.fingerprint)
        }
        response(rev, data = plan.json(id))
    }

    private fun inspect(db: SQLiteDatabase, request: CategoryTransfer): CategoryPlan {
        val tree = store.tree(request.source.direction, true)
        val defaults = channels.all.filterKeys { it.startsWith(DEFAULT) }.mapValues { it.value as String }
        return CategoryPlan(request, tree, defaults, ZoneId.systemDefault()).also { it.read(db) }
    }

    private fun receipt(db: SQLiteDatabase, id: String): Pair<Long, Long>? = db.rawQuery(
        "SELECT expectedRev,rev FROM category_receipt WHERE planId=?", arrayOf(id)).use {
        if (it.moveToFirst()) it.getLong(0) to it.getLong(1) else null
    }

    fun applyChange(json: String) = synchronized(store) {
        try {
            recover()
            guarded { db, rev ->
                val input = JSONObject(json)
                val id = input.getString("planId")
                val expected = input.getString("expectedRev").toLong()
                receipt(db, id)?.let { (original, result) ->
                    if (expected != original) throw Stale()
                    return@guarded response(result)
                }
                val saved = pending[id] ?: throw Stale()
                if (expected != saved.rev || rev != expected) throw Stale()
                val plan = try {
                    inspect(db, saved.request)
                } catch (_: IllegalArgumentException) {
                    throw Stale()
                }
                if (saved.fingerprint != plan.fingerprint || plan.blockers.isNotEmpty()) throw Stale()
                plan.write(db)
                if (plan.channelChanges.isNotEmpty()) changeDefaults(id, plan.channelChanges)
                val result = bump(db)
                db.execSQL("INSERT INTO category_receipt VALUES(?,?,?)", arrayOf(id, expected, result))
                response(result)
            }
        } catch (_: Exception) {
            response(0L, "RECOVERY", "分类设置恢复失败，请重试")
        } finally {
            // endTransaction 返回后，以同事务回执决定回滚还是保留新值。失败时日志留待下次恢复。
            runCatching { recover() }
        }
    }

    private fun changeDefaults(id: String, changes: Map<String, String>) {
        val before = JSONObject()
        changes.keys.forEach { before.put(it, channels.getString(it, null)) }
        val journal = JSONObject().put("planId", id).put("before", before)
        check(channels.edit().putString(JOURNAL, journal.toString()).commit())
        val edit = channels.edit()
        changes.forEach { (key, value) -> edit.putString(key, value) }
        check(edit.commit())
    }

    /** 启动时在允许渠道和分类写入之前调用。先持久化前值，再清理日志。 */
    fun recover() = synchronized(store) {
        val raw = channels.getString(JOURNAL, null) ?: return@synchronized
        val journal = JSONObject(raw)
        val db = store.readableDatabase
        check(!db.inTransaction())
        if (receipt(db, journal.getString("planId")) == null) {
            val before = journal.getJSONObject("before")
            val edit = channels.edit()
            before.keys().forEach { key ->
                check(key.startsWith(DEFAULT))
                edit.putString(key, before.getString(key))
            }
            check(edit.commit())
        }
        check(channels.edit().remove(JOURNAL).commit())
    }

    internal fun removeUnreferenced(db: SQLiteDatabase, key: Key) {
        check(db.inTransaction())
        val plan = inspect(db, CategoryTransfer("DELETE", key))
        require(plan.blockers.isEmpty()) { "分类仍有引用或不可删除" }
        plan.write(db)
    }

    private fun guarded(block: (SQLiteDatabase, Long) -> String): String = synchronized(store) {
        var rev = 0L
        try {
            val db = store.writableDatabase
            check(!db.inTransaction())
            db.beginTransaction()
            try {
                rev = revision(db)
                block(db, rev).also { db.setTransactionSuccessful() }
            } finally {
                db.endTransaction()
            }
        } catch (_: Stale) {
            response(rev, "STALE", "分类或账单已更新，请重新预览")
        } catch (e: IllegalArgumentException) {
            response(rev, "INVALID", e.message?.takeIf { it.any { c -> c in '一'..'龥' } } ?: "分类操作无效")
        } catch (_: Exception) {
            response(rev, "FAILED", "分类操作失败，请重新预览")
        }
    }

    private fun response(rev: Long, code: String = "OK", error: String? = null, data: JSONObject = JSONObject()): String =
        JSONObject().put("ok", error == null).put("code", code).put("rev", rev.toString())
            .put("data", data).put("error", error).toString()
}
