package net.ankio.ledger.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import net.ankio.ledger.R
import net.ankio.ledger.core.Direction

internal object CategoryIcons {
    data class Choice(val id: String, val label: String, val drawable: Int)

    // 只提供 WebView 与原生结果卡都能离线显示的图标；顺序按记账场景分组，方便查找。
    val choices = listOf(
        // 餐饮
        Choice("utensils", "餐具", R.drawable.category_utensils),
        Choice("mug-hot", "咖啡", R.drawable.category_mug_hot),
        Choice("burger", "快餐", R.drawable.category_burger),
        Choice("cake-candles", "甜品", R.drawable.category_cake_candles),
        Choice("apple-whole", "水果", R.drawable.category_apple_whole),
        Choice("carrot", "蔬菜", R.drawable.category_carrot),
        // 购物
        Choice("bag-shopping", "购物袋", R.drawable.category_bag_shopping),
        Choice("basket-shopping", "购物篮", R.drawable.category_basket_shopping),
        Choice("cart-shopping", "超市", R.drawable.category_cart_shopping),
        Choice("shirt", "衣服", R.drawable.category_shirt),
        // 交通与出行
        Choice("bus", "公交", R.drawable.category_bus),
        Choice("taxi", "打车", R.drawable.category_taxi),
        Choice("train-subway", "地铁", R.drawable.category_train_subway),
        Choice("plane", "旅行", R.drawable.category_plane),
        Choice("gas-pump", "加油", R.drawable.category_gas_pump),
        Choice("parking", "停车", R.drawable.category_parking),
        // 居住与日常账单
        Choice("house", "房屋", R.drawable.category_house),
        Choice("bolt", "电费", R.drawable.category_bolt),
        Choice("droplet", "水费", R.drawable.category_droplet),
        Choice("wifi", "网络", R.drawable.category_wifi),
        Choice("wrench", "维修", R.drawable.category_wrench),
        Choice("key", "钥匙", R.drawable.category_key),
        // 生活与娱乐
        Choice("gamepad", "游戏手柄", R.drawable.category_gamepad),
        Choice("headphones", "音乐", R.drawable.category_headphones),
        Choice("film", "电影", R.drawable.category_film),
        Choice("ticket", "门票", R.drawable.category_ticket),
        Choice("book", "书籍", R.drawable.category_book),
        Choice("pen", "文具", R.drawable.category_pen),
        Choice("dumbbell", "健身", R.drawable.category_dumbbell),
        Choice("scissors", "理发", R.drawable.category_scissors),
        Choice("baby", "育儿", R.drawable.category_baby),
        Choice("paw", "宠物", R.drawable.category_paw),
        // 健康与保障
        Choice("plus", "医疗十字", R.drawable.category_plus),
        Choice("pills", "药品", R.drawable.category_pills),
        Choice("heart-pulse", "健康", R.drawable.category_heart_pulse),
        Choice("shield-halved", "保险", R.drawable.category_shield_halved),
        // 通讯与礼物
        Choice("phone", "电话", R.drawable.category_phone),
        Choice("gift", "礼物", R.drawable.category_gift),
        // 工作与收入
        Choice("briefcase", "公文包", R.drawable.category_briefcase),
        Choice("laptop", "笔记本电脑", R.drawable.category_laptop),
        Choice("graduation-cap", "学士帽", R.drawable.category_graduation_cap),
        Choice("trophy", "奖杯", R.drawable.category_trophy),
        Choice("chart-line", "趋势图", R.drawable.category_chart_line),
        Choice("building-columns", "银行", R.drawable.category_building_columns),
        Choice("piggy-bank", "储蓄", R.drawable.category_piggy_bank),
        Choice("credit-card", "信用卡", R.drawable.category_credit_card),
        Choice("coins", "零钱", R.drawable.category_coins),
        Choice("truck", "快递", R.drawable.category_truck),
        // 其他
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
        if (CategoryCatalog.isTopLevel(direction, path)) return
        val parent = CategoryCatalog.parentOf(direction, path)
        if (parent != null && !CategoryCatalog.isTopLevel(direction, parent)) {
            CustomCategory(parent, direction).validate()
        }
        CustomCategory(path.removePrefix("${parent.orEmpty()}/"), direction, parent).validate()
    }
}
