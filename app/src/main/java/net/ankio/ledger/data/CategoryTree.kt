package net.ankio.ledger.data

import net.ankio.ledger.core.Direction

data class CategoryNode(
    val key: Key,
    val parentKey: Key?,
    val label: String,
    val icon: String,
    val order: Int,
    val ownDisabled: Boolean,
    val effectiveDisabled: Boolean,
    val builtIn: Boolean,
    val children: List<CategoryNode> = emptyList()
)

// 与 Web childAliases 的匹配顺序一致，父级自选图标仅属于父级本身。
private val childIconRules = listOf(
    Regex("奶茶") to "mug-saucer",
    Regex("咖啡") to "mug-hot",
    Regex("火锅") to "fire-burner",
    Regex("烧烤") to "fire",
    Regex("甜品|蛋糕") to "ice-cream",
    Regex("零食") to "cookie-bite",
    Regex("水果") to "apple-whole",
    Regex("食材|买菜") to "carrot",
    Regex("饮品") to "bottle-water",
    Regex("用餐|吃饭") to "utensils",
    Regex("房租") to "house",
    Regex("物业") to "building",
    Regex("水电|燃气") to "bolt",
    Regex("话费|网费") to "phone",
    Regex("装修") to "paint-roller",
    Regex("维修") to "screwdriver-wrench",
    Regex("健身") to "dumbbell",
    Regex("电影|演出") to "film",
    Regex("游戏") to "gamepad",
    Regex("会员") to "play",
    Regex("旅游|度假") to "suitcase",
    Regex("看病|治疗") to "stethoscope",
    Regex("药品|药") to "pills",
    Regex("牙科") to "tooth",
    Regex("医美") to "spa",
    Regex("体检|疫苗") to "syringe",
    Regex("保健") to "heart-pulse",
    Regex("学费") to "graduation-cap",
    Regex("培训") to "chalkboard-user",
    Regex("课程") to "book-open",
    Regex("图书") to "book",
    Regex("文具") to "pen-ruler",
    Regex("软件") to "laptop",
    Regex("宠物食品") to "bone",
    Regex("宠物用品") to "basket-shopping",
    Regex("宠物医疗") to "briefcase-medical",
    Regex("宠物服务") to "scissors",
    Regex("婴幼儿食品") to "bottle-water",
    Regex("母婴用品") to "baby",
    Regex("母婴服务") to "hand-holding-heart",
    Regex("红包") to "envelope",
    Regex("送礼") to "gift",
    Regex("请客") to "utensils",
    Regex("公益|捐赠") to "hand-holding-heart",
    Regex("保险|险") to "shield-halved",
    Regex("停车|过路") to "square-parking",
    Regex("加油|充电") to "charging-station",
    Regex("保养") to "wrench",
    Regex("打车|租车") to "taxi",
    Regex("公共交通") to "bus",
    Regex("骑行") to "bicycle",
    Regex("城际") to "train",
    Regex("数码") to "mobile-screen",
    Regex("家电") to "plug",
    Regex("服饰") to "shirt",
    Regex("美妆|护肤") to "spa",
    Regex("快递|运费") to "truck-fast",
    Regex("烟草") to "smoking",
    Regex("个护") to "scissors",
    Regex("工资") to "wallet",
    Regex("奖金") to "award",
    Regex("津贴|补贴") to "hand-holding-dollar",
    Regex("加班") to "clock",
    Regex("兼职|副业") to "person-digging",
    Regex("稿酬|劳务") to "pen-nib",
    Regex("销售") to "store",
    Regex("服务收入") to "handshake",
    Regex("利息") to "piggy-bank",
    Regex("理财收益") to "chart-line",
    Regex("股息|分红") to "coins",
    Regex("礼金") to "envelope",
    Regex("赠与") to "gift",
    Regex("租金") to "house",
    Regex("出售") to "tag",
    Regex("意外") to "wand-magic-sparkles",
    Regex("报销") to "receipt",
)

private fun defaultChildIcon(child: String, fallback: String): String =
    childIconRules.firstOrNull { it.first.containsMatchIn(child) }?.second ?: fallback

internal class CategoryTree(
    private val custom: List<CustomCategory> = emptyList(),
    private val renames: List<CategoryRename> = emptyList(),
    private val icons: List<CategoryIcon> = emptyList(),
    private val disabled: Set<String> = emptySet(),
    private val order: List<String> = emptyList(),
    private val childOrders: Map<String, List<String>> = emptyMap()
) {
    fun tree(direction: Direction, includeArchived: Boolean): List<CategoryNode> {
        val groups = CategoryCatalog.groups(direction).associateBy { it.name }
        val extra = custom.filter { it.direction == direction }.groupBy({ it.parent }, { it.name })
        val labels = renames.filter { it.direction == direction }.associate { it.path to it.name }
        val symbols = icons.filter { it.direction == direction }.associate { it.path to it.icon }
        val parents = (groups.keys + extra[null].orEmpty()).toList()
        return CategoryCatalog.orderedChildren(parents, order.distinct()).mapIndexedNotNull { index, name ->
            val archived = name in disabled
            if (archived && !includeArchived) return@mapIndexedNotNull null
            val key = Key(direction, name)
            val group = groups[name]
            val icon = symbols[name] ?: group?.icon ?: "tag"
            val builtIn = group?.children.orEmpty()
            val names = (builtIn + extra[name].orEmpty()).distinct()
            val children = CategoryCatalog.orderedChildren(names, childOrders[name].orEmpty().distinct())
                .mapIndexedNotNull child@{ position, child ->
                    val path = "$name/$child"
                    val ownDisabled = path in disabled
                    if (ownDisabled && !includeArchived) return@child null
                    CategoryNode(Key(direction, path), key, labels[path] ?: child,
                        symbols[path] ?: defaultChildIcon(child, group?.icon ?: "tag"),
                        position, ownDisabled, archived || ownDisabled, child in builtIn)
                }
            CategoryNode(key, null, labels[name] ?: name, icon, index, archived, archived, group != null, children)
        }
    }
}

internal fun List<CategoryNode>.findCategory(path: String): CategoryNode? {
    for (group in this) {
        if (group.key.path == path) return group
        group.children.firstOrNull { it.key.path == path }?.let { return it }
    }
    return null
}

internal fun List<CategoryNode>.findUniqueCategory(path: String): CategoryNode? =
    asSequence().flatMap { sequenceOf(it) + it.children.asSequence() }.filter { it.key.path == path }.singleOrNull()

internal fun List<CategoryNode>.ambiguousCategoryPaths(): Set<String> =
    flatMap { listOf(it) + it.children }.groupingBy { it.key.path }.eachCount().filterValues { it > 1 }.keys

internal fun List<CategoryNode>.displayLabel(node: CategoryNode): String {
    val parent = firstOrNull { it.key == node.parentKey } ?: return node.label
    return "${parent.label}/${node.label}"
}

/** 试播只使用内置目录和固定示例，封存示例不占用任何内置分类。 */
internal fun sampleCategories(direction: Direction): List<CategoryNode> {
    val expense = direction == Direction.EXPENSE
    val parent = if (expense) "兴趣爱好" else "副业"
    val child = if (expense) "手作材料" else "稿费"
    val alias = if (expense) CategoryRename(direction, "餐饮/三餐", "一日三餐")
        else CategoryRename(direction, "职业收入/薪资", "工资")
    return CategoryTree(
        custom = listOf(CustomCategory(parent, direction), CustomCategory(child, direction, parent),
            CustomCategory("封存示例", direction, parent)),
        renames = listOf(alias),
        icons = listOf(CategoryIcon(direction, parent, if (expense) "gift" else "briefcase")),
        disabled = setOf("$parent/封存示例"),
        order = listOf(parent),
        childOrders = if (expense) mapOf("餐饮" to listOf("奶茶咖啡")) else mapOf("职业收入" to listOf("奖金"))
    ).tree(direction, includeArchived = false)
}
