package net.ankio.ledger.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import net.ankio.ledger.R
import net.ankio.ledger.core.Direction

internal object CategoryIcons {
    data class Choice(val id: String, val label: String, val drawable: Int)

    // 只提供 WebView 与原生结果卡都能离线显示的图标。
    val choices = listOf(
        Choice("utensils", "餐具", R.drawable.category_utensils),
        Choice("bus", "公交", R.drawable.category_bus),
        Choice("bag-shopping", "购物袋", R.drawable.category_bag_shopping),
        Choice("basket-shopping", "购物篮", R.drawable.category_basket_shopping),
        Choice("house", "房屋", R.drawable.category_house),
        Choice("gamepad", "游戏手柄", R.drawable.category_gamepad),
        Choice("plus", "医疗十字", R.drawable.category_plus),
        Choice("graduation-cap", "学士帽", R.drawable.category_graduation_cap),
        Choice("shirt", "衣服", R.drawable.category_shirt),
        Choice("phone", "电话", R.drawable.category_phone),
        Choice("gift", "礼物", R.drawable.category_gift),
        Choice("briefcase", "公文包", R.drawable.category_briefcase),
        Choice("trophy", "奖杯", R.drawable.category_trophy),
        Choice("laptop", "笔记本电脑", R.drawable.category_laptop),
        Choice("chart-line", "趋势图", R.drawable.category_chart_line),
        Choice("file-invoice", "账单", R.drawable.category_file_invoice),
        Choice("rotate-left", "回转箭头", R.drawable.category_rotate_left),
        Choice("tag", "标签", R.drawable.category_tag),
        Choice("ellipsis", "省略号", R.drawable.category_ellipsis),
    ).associateBy { it.id }

    fun create(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS category_icons (
            direction TEXT NOT NULL, path TEXT NOT NULL, icon TEXT NOT NULL,
            PRIMARY KEY (direction, path))""")
    }

    fun read(db: SQLiteDatabase): List<CategoryIcon> = db.query(
        "category_icons", arrayOf("direction", "path", "icon"), null, null, null, null, "direction, path"
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(CategoryIcon(Direction.valueOf(cursor.getString(0)), cursor.getString(1), cursor.getString(2)))
        }
    }

    fun set(db: SQLiteDatabase, direction: Direction, path: String, icon: String?) {
        if (icon == null) {
            db.delete("category_icons", "direction=? AND path=?", arrayOf(direction.name, path))
        } else {
            db.replaceOrThrow("category_icons", null, ContentValues().apply {
                put("direction", direction.name); put("path", path); put("icon", icon)
            })
        }
    }
}

data class CategoryIcon(val direction: Direction, val path: String, val icon: String) {
    internal fun validate() {
        require(icon in CategoryIcons.choices) { "分类图标无效" }
        val parts = path.split('/')
        require(parts.size in 1..2) { "分类路径无效" }
        parts.forEach { CustomCategory(it, direction).validate() }
    }
}
