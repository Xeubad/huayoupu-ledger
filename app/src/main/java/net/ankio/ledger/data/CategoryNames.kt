package net.ankio.ledger.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import net.ankio.ledger.core.Direction

data class CategoryRename(val direction: Direction, val path: String, val name: String) {
    internal fun validate() {
        require(path in CategoryCatalog.builtInNames(direction)) { "内置分类不存在" }
        CustomCategory(name, direction).validate()
        require('／' !in name) { "分类名称不能包含斜杠" }
    }
}

/** 分类路径是账单、统计及自动记账配置共用的标识，显示名称单独保存。 */
internal object CategoryNames {
    fun create(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS category_names (
            direction TEXT NOT NULL, path TEXT NOT NULL, name TEXT NOT NULL,
            PRIMARY KEY (direction, path))""")
    }

    fun read(db: SQLiteDatabase): List<CategoryRename> = db.query(
        "category_names", arrayOf("direction", "path", "name"), null, null, null, null, null
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(CategoryRename(Direction.valueOf(cursor.getString(0)), cursor.getString(1), cursor.getString(2)))
        }
    }

    fun set(db: SQLiteDatabase, rename: CategoryRename) {
        if (rename.name == rename.path.substringAfterLast('/')) {
            db.delete("category_names", "direction=? AND path=?", arrayOf(rename.direction.name, rename.path))
            return
        }
        val values = ContentValues().apply {
            put("direction", rename.direction.name)
            put("path", rename.path)
            put("name", rename.name)
        }
        check(db.replaceOrThrow("category_names", null, values) != -1L)
    }

    fun labels(renames: List<CategoryRename>, direction: Direction, path: String): String {
        val parent = path.substringBefore('/')
        val top = renames.firstOrNull { it.direction == direction && it.path == parent }?.name ?: parent
        if (parent == path) return top
        val child = renames.firstOrNull { it.direction == direction && it.path == path }?.name ?: path.substringAfter('/')
        return "$top/$child"
    }

    fun nameAvailable(rename: CategoryRename, renames: List<CategoryRename>, custom: List<CustomCategory>): Boolean {
        val parent = rename.path.substringBeforeLast('/', "")
        val siblings = if (parent.isEmpty()) CategoryCatalog.topLevelNames(rename.direction)
            else CategoryCatalog.childNames(rename.direction, parent)
        val original = rename.path.substringAfterLast('/')
        return siblings.filter { it != original }.none { sibling ->
            val path = if (parent.isEmpty()) sibling else "$parent/$sibling"
            sibling == rename.name || renames.any { it.direction == rename.direction && it.path == path && it.name == rename.name }
        } && custom.none { it.direction == rename.direction && it.parent.orEmpty() == parent && it.name == rename.name }
    }
}
