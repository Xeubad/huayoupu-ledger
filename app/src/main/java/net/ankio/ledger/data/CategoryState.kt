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
    fun isLocked(direction: Direction, path: String): Boolean =
        path == if (direction == Direction.EXPENSE) "其他支出" else "其他收益"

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
        db.execSQL("""CREATE TABLE IF NOT EXISTS $CHILD_ORDER_TABLE (
            direction TEXT NOT NULL CHECK(direction IN ('EXPENSE', 'INCOME')),
            parent TEXT NOT NULL,
            name TEXT NOT NULL,
            position INTEGER NOT NULL,
            PRIMARY KEY(direction, parent, name))""")
    }

    /** 某个一级分类下的二级顺序；没有记录时返回空表，前端按内置顺序渲染。 */
    fun childOrder(db: SQLiteDatabase, direction: Direction, parent: String): List<String> {
        return db.rawQuery(
            "SELECT name FROM $CHILD_ORDER_TABLE WHERE direction = ? AND parent = ? ORDER BY position ASC",
            arrayOf(direction.name, parent)).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
    }

    fun saveChildOrder(db: SQLiteDatabase, direction: Direction, parent: String, names: List<String>) {
        db.beginTransaction()
        try {
            db.delete(CHILD_ORDER_TABLE, "direction = ? AND parent = ?", arrayOf(direction.name, parent))
            names.forEachIndexed { index, name ->
                db.insertOrThrow(CHILD_ORDER_TABLE, null, android.content.ContentValues().apply {
                    put("direction", direction.name)
                    put("parent", parent)
                    put("name", name)
                    put("position", index)
                })
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun order(db: SQLiteDatabase, direction: Direction): List<String> {
        return db.rawQuery("SELECT path FROM $ORDER_TABLE WHERE direction = ? ORDER BY position ASC",
            arrayOf(direction.name)).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
    }

    fun resetOrder(db: SQLiteDatabase, direction: Direction) {
        db.beginTransaction()
        try {
            val args = arrayOf(direction.name)
            db.delete(ORDER_TABLE, "direction = ?", args)
            db.delete(CHILD_ORDER_TABLE, "direction = ?", args)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun saveOrder(db: SQLiteDatabase, direction: Direction, paths: List<String>) {
        db.beginTransaction()
        try {
            db.delete(ORDER_TABLE, "direction = ?", arrayOf(direction.name))
            paths.forEachIndexed { index, path ->
                db.insertOrThrow(ORDER_TABLE, null, android.content.ContentValues().apply {
                    put("direction", direction.name)
                    put("path", path)
                    put("position", index)
                })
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
        require(!isLocked(direction, path)) { "兜底分类不能封存" }
        db.replaceOrThrow(TABLE, null, android.content.ContentValues().apply {
            put("direction", direction.name)
            put("path", path)
        })
    }
}
