package net.ankio.ledger.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import net.ankio.ledger.core.Direction

data class CategoryRename(val direction: Direction, val path: String, val name: String) {
    internal val restoresSlashTopLevel: Boolean
        get() = name == path && '/' in path && CategoryCatalog.isTopLevel(direction, path)

    // 手动恢复原名会删除别名。备份中的别名仍须通过完整校验。
    internal fun validateForEdit() {
        if (!restoresSlashTopLevel) validate()
    }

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
        if (rename.name == originalName(rename)) {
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

    private fun originalName(rename: CategoryRename): String {
        val parent = CategoryCatalog.parentOf(rename.direction, rename.path) ?: return rename.path
        return rename.path.removePrefix("$parent/")
    }

    fun labels(renames: List<CategoryRename>, direction: Direction, path: String): String {
        fun alias(key: String) = renames.firstOrNull { it.direction == direction && it.path == key }?.name
        val parent = CategoryCatalog.parentOf(direction, path) ?: return alias(path) ?: path
        val child = alias(path) ?: path.removePrefix("$parent/")
        return "${alias(parent) ?: parent}/$child"
    }

    // 内置一级路径始终保留，即使已改名或封存。新增时同时检查存储路径和显示路径。
    fun conflictingTopLevel(direction: Direction, parent: String, name: String, renames: List<CategoryRename>): String? {
        val path = "$parent/$name"
        if (CategoryCatalog.isTopLevel(direction, path)) return path
        val label = "${labels(renames, direction, parent)}/$name"
        return label.takeIf { CategoryCatalog.isTopLevel(direction, it) }
    }

    fun nameAvailable(rename: CategoryRename, renames: List<CategoryRename>, custom: List<CustomCategory>): Boolean =
        renameError(rename, renames, custom) == null

    fun renameError(rename: CategoryRename, renames: List<CategoryRename>, custom: List<CustomCategory>): String? {
        val direction = rename.direction
        val parent = CategoryCatalog.parentOf(direction, rename.path)
        val siblings = if (parent == null) CategoryCatalog.topLevelNames(direction)
            else CategoryCatalog.childNames(direction, parent)
        val aliasTaken = renames.any {
            it.direction == direction && it.path != rename.path && it.name == rename.name &&
                CategoryCatalog.parentOf(direction, it.path) == parent
        }
        val customTaken = custom.any { it.direction == direction && it.parent == parent && it.name == rename.name }
        if (aliasTaken || customTaken || (rename.name != originalName(rename) && rename.name in siblings)) {
            return "同级分类已使用这个名称"
        }
        if (rename.restoresSlashTopLevel && hasConflictingChild(direction, rename.path, renames, custom)) {
            return "已有子分类使用「${rename.path}」路径，暂时无法恢复原名，请保留当前名称或换个名称"
        }
        val conflict = if (parent != null) {
            conflictingTopLevel(direction, parent, rename.name, renames)
        } else {
            // 一级改名也会改变所有子级的显示路径，包括封存的子级。
            val children = CategoryCatalog.childNames(direction, rename.path).map { child ->
                renames.firstOrNull { it.direction == direction && it.path == "${rename.path}/$child" }?.name ?: child
            } + custom.filter { it.direction == direction && it.parent == rename.path }.map { it.name }
            children.map { "${rename.name}/$it" }.firstOrNull { CategoryCatalog.isTopLevel(direction, it) }
        }
        return conflict?.let { "改名后「$it」会与内置一级分类重名，请换个名称" }
    }

    // 历史数据可能已有同路径子分类，或其他分组及其子级改名后拼出了相同的显示路径。
    private fun hasConflictingChild(
        direction: Direction, path: String, renames: List<CategoryRename>, custom: List<CustomCategory>
    ): Boolean {
        if (custom.any {
            it.direction == direction && it.parent != null && it.parent != path &&
                conflictingTopLevel(direction, it.parent, it.name, renames) == path
        }) return true
        return CategoryCatalog.groups(direction).any { group ->
            group.name != path && group.children.any { child ->
                labels(renames, direction, "${group.name}/$child") == path
            }
        }
    }
}
