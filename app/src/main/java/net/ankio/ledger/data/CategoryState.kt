package net.ankio.ledger.data

import android.database.sqlite.SQLiteDatabase
import net.ankio.ledger.core.Direction

/**
 * 分类的「封存」状态。key 是分类路径：一级用名字本身（餐饮），二级用「父/子」（餐饮/三餐）。
 *
 * 之所以单独一张表而不是给 custom_categories 加列：内置分类来自 CategoryCatalog，不落库；
 * 只有把「隐藏了哪些」单独记下来，才能同时覆盖内置与自定义，并且删掉自定义分类后不会留下孤儿行。
 */
object CategoryState {

    private const val TABLE = "category_disabled"
    private const val ORDER_TABLE = "category_order"
    private const val CHILD_ORDER_TABLE = "category_child_order"

    /** 兜底分类不允许封存：识别不出类别时统一落到这里，封了就没有落点。 */
    val lockedPaths = setOf("其他支出", "其他收益")

    fun create(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS $TABLE (
            direction TEXT NOT NULL CHECK(direction IN ('EXPENSE', 'INCOME')),
            path TEXT NOT NULL,
            PRIMARY KEY(direction, path))""")
        // 自定义排序：只记一级的位次，没记录的按 CategoryCatalog 的默认顺序排在后面。
        db.execSQL("""CREATE TABLE IF NOT EXISTS $ORDER_TABLE (
            direction TEXT NOT NULL CHECK(direction IN ('EXPENSE', 'INCOME')),
            path TEXT NOT NULL,
            position INTEGER NOT NULL,
            PRIMARY KEY(direction, path))""")
    }

    /** v21 已经建过库的旧安装不会重跑 onCreate，用之前ensure 一次（IF NOT EXISTS 是幂等的）。 */
    private fun ensureOrder(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS $ORDER_TABLE (
            direction TEXT NOT NULL CHECK(direction IN ('EXPENSE', 'INCOME')),
            path TEXT NOT NULL,
            position INTEGER NOT NULL,
            PRIMARY KEY(direction, path))""")
    }

    private fun ensureChildOrder(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS $CHILD_ORDER_TABLE (
            direction TEXT NOT NULL CHECK(direction IN ('EXPENSE', 'INCOME')),
            parent TEXT NOT NULL,
            name TEXT NOT NULL,
            position INTEGER NOT NULL,
            PRIMARY KEY(direction, parent, name))""")
    }

    /** 某个一级分类下的二级顺序；没有记录时返回空表，前端按内置顺序渲染。 */
    fun childOrder(db: SQLiteDatabase, direction: Direction, parent: String): List<String> {
        ensureChildOrder(db)
        return db.rawQuery(
            "SELECT name FROM $CHILD_ORDER_TABLE WHERE direction = ? AND parent = ? ORDER BY position ASC",
            arrayOf(direction.name, parent)).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
    }

    fun saveChildOrder(db: SQLiteDatabase, direction: Direction, parent: String, names: List<String>) {
        ensureChildOrder(db)
        db.beginTransaction()
        try {
            db.delete(CHILD_ORDER_TABLE, "direction = ? AND parent = ?", arrayOf(direction.name, parent))
            names.forEachIndexed { index, name ->
                db.insertWithOnConflict(CHILD_ORDER_TABLE, null, android.content.ContentValues().apply {
                    put("direction", direction.name)
                    put("parent", parent)
                    put("name", name)
                    put("position", index)
                }, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun order(db: SQLiteDatabase, direction: Direction): List<String> {
        ensureOrder(db)
        return db.rawQuery("SELECT path FROM $ORDER_TABLE WHERE direction = ? ORDER BY position ASC",
            arrayOf(direction.name)).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
    }

    fun saveOrder(db: SQLiteDatabase, direction: Direction, paths: List<String>) {
        ensureOrder(db)
        // 传空列表＝恢复默认顺序：把位次清空即可，前端按 CategoryCatalog 的顺序渲染。
        db.beginTransaction()
        try {
            db.delete(ORDER_TABLE, "direction = ?", arrayOf(direction.name))
            paths.forEachIndexed { index, path ->
                db.insertWithOnConflict(ORDER_TABLE, null, android.content.ContentValues().apply {
                    put("direction", direction.name)
                    put("path", path)
                    put("position", index)
                }, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun disabled(db: SQLiteDatabase, direction: Direction): Set<String> =
        db.rawQuery("SELECT path FROM $TABLE WHERE direction = ?", arrayOf(direction.name)).use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }

    fun set(db: SQLiteDatabase, direction: Direction, path: String, disabled: Boolean) {
        if (!disabled) {
            db.delete(TABLE, "direction = ? AND path = ?", arrayOf(direction.name, path))
            return
        }
        require(path !in lockedPaths) { "兜底分类不能封存" }
        db.insertWithOnConflict(TABLE, null, android.content.ContentValues().apply {
            put("direction", direction.name)
            put("path", path)
        }, SQLiteDatabase.CONFLICT_IGNORE)
    }
}
