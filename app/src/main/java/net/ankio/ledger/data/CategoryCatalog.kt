package net.ankio.ledger.data

import net.ankio.ledger.core.Direction

/**
 * 内置两级分类树。一级按用途聚合，二级是同一用途下的细分。
 *
 * 数据仍存于 records.category 单列文本：只选一级时存“一级”，选了二级时存“一级/二级”。
 * 分类树只在这里维护一份，由 LedgerWebBridge 下发给前端。
 */
object CategoryCatalog {

    data class Group(val name: String, val icon: String, val children: List<String>)

    val expense: List<Group> = listOf(
        Group("餐饮", "utensils", listOf("日常用餐", "烧烤", "火锅", "奶茶", "咖啡", "其他饮品", "甜品", "零食", "水果", "做饭食材")),
        Group("购物", "bag-shopping", listOf("服饰鞋包", "美妆护肤", "数码产品", "家电家具", "生活用品", "个护服务", "快递运费", "烟草")),
        Group("交通", "bus", listOf("公共交通", "打车租车", "骑行", "加油充电", "停车过路", "车辆保养", "城际出行")),
        Group("居住", "house", listOf("房租", "物业费", "水电燃气", "话费网费", "装修", "维修家政")),
        Group("休闲娱乐", "gamepad", listOf("运动健身", "电影演出", "游戏", "影音会员", "旅游度假", "收藏爱好")),
        Group("医疗健康", "briefcase-medical", listOf("看病治疗", "药品", "牙科", "医美", "体检疫苗", "保健养生", "康复陪护")),
        Group("学习办公", "graduation-cap", listOf("学费", "职业培训", "兴趣课程", "图书", "文具耗材", "办公软件")),
        Group("宠物", "paw", listOf("宠物食品", "宠物用品", "宠物医疗", "宠物服务")),
        Group("母婴", "baby", listOf("婴幼儿食品", "母婴用品", "母婴服务")),
        Group("人情往来", "gift", listOf("红包礼金", "送礼", "请客", "孝敬长辈", "公益捐赠")),
        Group("保险保障", "shield-halved", listOf("医疗健康险", "意外险", "寿险", "车险", "财产险")),
        Group("其他支出", "ellipsis", emptyList()),
    )

    val income: List<Group> = listOf(
        Group("工作收入", "briefcase", listOf("工资", "奖金", "津贴补贴", "加班费", "副业兼职", "劳务稿酬")),
        Group("经营收入", "store", listOf("商品销售", "服务收入")),
        Group("投资收益", "chart-line", listOf("存款利息", "理财收益", "股息分红")),
        Group("人情收入", "envelope", listOf("红包", "礼金", "亲友赠与")),
        Group("其他收入", "ellipsis", listOf("租金收入", "闲置出售", "补助补贴", "意外所得", "退款", "报销到账")),
    )

    fun groups(direction: Direction): List<Group> =
        if (direction == Direction.EXPENSE) expense else income

    fun topLevelNames(direction: Direction): List<String> = groups(direction).map { it.name }

    /** 一级和二级的完整合法值：一级名，以及“一级/二级”。 */
    fun builtInNames(direction: Direction): List<String> =
        groups(direction).flatMap { group -> listOf(group.name) + group.children.map { "${group.name}/$it" } }

    fun isTopLevel(direction: Direction, name: String): Boolean =
        groups(direction).any { it.name == name }

    fun childNames(direction: Direction, parent: String): List<String> =
        groups(direction).firstOrNull { it.name == parent }?.children.orEmpty()

    /**
     * 筛选同时命中某个一级本身和它的全部二级。
     * 用 substr 而不是 LIKE，避免自定义分类里的 % 和 _ 被当成通配符；参数依次传三遍一级名。
     */
    fun matchesSql(column: String = "r.category", path: String = "?"): String =
        "($column = $path OR substr($column, 1, length($path) + 1) = $path || '/')"

    /** 旧库一次性迁移的目标值；null 表示不属于旧内置分类。 */
    fun migrationTarget(direction: Direction?, category: String): String? = when (direction) {
        Direction.EXPENSE -> expenseMigration[category]
        Direction.INCOME -> incomeMigration[category]
        null -> null
    }

    /** 写入前把识别器和旧导入产生的一级别名换成新树名称；未知值原样保留。 */
    fun normalizeLegacy(direction: Direction?, category: String): String =
        migrationTarget(direction, category) ?: category

    private val expenseMigration = mapOf(
        "餐饮" to "餐饮",
        "交通" to "交通",
        "购物" to "购物",
        "居住" to "居住",
        "娱乐" to "休闲娱乐",
        "医疗" to "医疗健康",
        "教育" to "学习办公",
        "服饰" to "购物/服饰鞋包",
        "日用" to "购物/生活用品",
        "通讯" to "居住/话费网费",
        "人情" to "人情往来",
        "其他" to "其他支出",
        // 识别器输出的一级别名。
        "餐饮美食" to "餐饮",
        "交通出行" to "交通",
        "日用购物" to "购物/生活用品",
        "购物消费" to "购物",
        "医疗健康" to "医疗健康",
    )

    private val incomeMigration = mapOf(
        "工资" to "工作收入/工资",
        "奖金" to "工作收入/奖金",
        "礼物" to "人情收入/礼金",
        "理财收益" to "投资收益/理财收益",
        "兼职外快" to "工作收入/副业兼职",
        "报销入账" to "其他收入/报销到账",
        "退款" to "其他收入/退款",
        "其他收入" to "其他收入",
    )
}
