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

    // 支出侧照抄小青账 5.8 的十个一级分组与子分类（用户 2026-12-06 提供分类管理长截图）。
    // 「其他支出」是小青账里没有、但本应用需要保留的兜底分组：历史上写进旧分类的账目、
    // 以及识别不出具体类别时都会落到这里，删掉会让 CategoryResolver 没有退路。
    val expense: List<Group> = listOf(
        Group("餐饮", "utensils", listOf("三餐", "柴米油盐", "食材", "零食", "奶茶咖啡")),
        Group("购物", "bag-shopping", listOf("日常", "数码", "包包", "美妆")),
        Group("交通", "bus", listOf("公交地铁", "打车", "私家车", "共享单车", "飞机", "火车", "加油")),
        Group("住宿", "house", listOf("房租", "物业水电")),
        Group("日常", "truck", listOf("快递")),
        Group("人情", "gift", listOf("送礼", "发红包", "孝心", "请客", "亲密付")),
        Group("娱乐", "gamepad", listOf("休闲", "电影", "健身", "游戏", "演唱会")),
        Group("旅行", "plane", listOf("景点门票", "酒店", "团费", "伴手礼")),
        Group("医疗", "pills", listOf("药品", "治疗", "就诊", "住院")),
        Group("会员/通讯", "phone", listOf("视频会员", "购物会员", "话费", "宽带")),
        Group("其他支出", "ellipsis", emptyList()),
    )

    // 收入侧按小青账 5.8 的三组排列：职业收入 / 投资回报 / 其他收益，子类照抄其默认值。
    val income: List<Group> = listOf(
        Group("职业收入", "briefcase", listOf("薪资", "公积金", "奖金")),
        Group("投资回报", "chart-line", listOf("基金股票", "利息")),
        Group("其他收益", "ellipsis", emptyList()),
    )

    fun groups(direction: Direction): List<Group> =
        if (direction == Direction.EXPENSE) expense else income

    /**
     * 去掉被封存（禁用）的分类。一级被封存时整组不出现；二级按「父/子」路径单独封存。
     * 选择器只渲染这个结果，历史账单里的分类文本不受影响。
     */
    fun groups(direction: Direction, disabled: Set<String>): List<Group> =
        groups(direction).mapNotNull { group ->
            if (group.name in disabled) null
            else group.copy(children = group.children.filter { "${group.name}/$it" !in disabled })
        }

    /** 按自定义位次重排一级：位次表里有的按表排，其余保持内置顺序跟在后面。 */
    /** 二级按存下来的顺序排；没有记录的子分类保持内置顺序跟在后头。 */
    fun orderedChildren(children: List<String>, order: List<String>): List<String> {
        if (order.isEmpty()) return children
        val head = order.filter { it in children }
        return head + children.filterNot { it in order }
    }

    fun ordered(groups: List<Group>, order: List<String>): List<Group> {
        if (order.isEmpty()) return groups
        val byName = groups.associateBy { it.name }
        val head = order.mapNotNull { byName[it] }
        val tail = groups.filterNot { it.name in order }
        return head + tail
    }

    /**
     * 从候选里去掉被封存的分类：路径本身被封存，或它所属的一级被封存。
     * 识别器的候选集、AI 提示词里的合法分类、自动入账的默认类别都走这里。
     */
    fun usable(names: List<String>, direction: Direction, disabled: Set<String>): List<String> {
        if (disabled.isEmpty()) return names
        return names.filterNot { path ->
            path in disabled || parentOf(direction, path) in disabled
        }
    }

    /** 内置一级名可以包含斜杠（会员/通讯），子名本身不含斜杠。 */
    fun parentOf(direction: Direction, path: String): String? {
        if ('/' !in path || isTopLevel(direction, path)) return null
        return path.substringBeforeLast('/')
    }

    /** path 只接受「一级名」或「一级/二级」。 */
    fun exists(direction: Direction, path: String): Boolean {
        val groups = groups(direction)
        if (groups.any { it.name == path }) return true
        // 一级名本身可能带斜杠（会员/通讯），所以只能逐组拼二级路径比对，不能按最后一个斜杠切。
        return groups.any { group -> group.children.any { path == "${group.name}/$it" } }
    }

    fun topLevelNames(direction: Direction): List<String> = groups(direction).map { it.name }

    fun topLevelNames(direction: Direction, disabled: Set<String>): List<String> =
        groups(direction, disabled).map { it.name }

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

    private val slashRootsSql = Direction.entries.flatMap { direction ->
        topLevelNames(direction).filter { '/' in it }.map { name ->
            "(r.direction='${direction.name}' AND r.category='${name.replace("'", "''")}')"
        }
    }.joinToString(" OR ").ifEmpty { "0" }

    /** 与 parentOf 同口径。选中值命中自身及直属子项，含斜杠的独立一级优先。 */
    internal fun directMatchesSql(path: String = "?"): String =
        "(r.category=$path OR (substr(r.category,1,length($path)+1)=$path||'/' " +
            "AND instr(substr(r.category,length($path)+2),'/')=0 AND NOT ($slashRootsSql)))"

    internal fun directMatchArgs(path: String): List<String> = List(4) { path }

    /** 聚合里带斜杠的遗留路径归到其父项，除非该路径本身是独立的内置一级。 */
    internal fun statisticsGroupMatchesSql(): String =
        "(${directMatchesSql()} AND (r.category<>? OR instr(r.category,'/')=0 OR ($slashRootsSql)))"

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
        "居住" to "住宿",
        "娱乐" to "娱乐",
        "医疗" to "医疗",
        "医疗健康" to "医疗",
        "教育" to "其他支出",
        "服饰" to "购物/日常",
        "日用" to "购物/日常",
        "通讯" to "会员/通讯/话费",
        "人情" to "人情",
        "人情往来" to "人情",
        "其他" to "其他支出",
        "学习办公" to "其他支出",
        "宠物" to "其他支出",
        "母婴" to "其他支出",
        "保险保障" to "其他支出",
        "休闲娱乐" to "娱乐",
        "餐饮美食" to "餐饮",
        "交通出行" to "交通",
        "日用购物" to "购物/日常",
        "购物消费" to "购物",
        "日常用餐" to "餐饮/三餐",
        "烧烤" to "餐饮/三餐",
        "火锅" to "餐饮/三餐",
        "奶茶" to "餐饮/奶茶咖啡",
        "咖啡" to "餐饮/奶茶咖啡",
        "其他饮品" to "餐饮/奶茶咖啡",
        "甜品" to "餐饮/零食",
        "零食" to "餐饮/零食",
        "水果" to "餐饮/食材",
        "做饭食材" to "餐饮/食材",
        "服饰鞋包" to "购物/日常",
        "美妆护肤" to "购物/美妆",
        "数码产品" to "购物/数码",
        "家电家具" to "购物/日常",
        "生活用品" to "购物/日常",
        "个护服务" to "购物/美妆",
        "快递运费" to "日常/快递",
        "烟草" to "购物/日常",
        "公共交通" to "交通/公交地铁",
        "打车租车" to "交通/打车",
        "骑行" to "交通/共享单车",
        "加油充电" to "交通/加油",
        "停车过路" to "交通/私家车",
        "车辆保养" to "交通/私家车",
        "城际出行" to "交通/火车",
        "房租" to "住宿/房租",
        "物业费" to "住宿/物业水电",
        "水电燃气" to "住宿/物业水电",
        "话费网费" to "会员/通讯/话费",
        "装修" to "住宿/物业水电",
        "维修家政" to "住宿/物业水电",
        "运动健身" to "娱乐/健身",
        "电影演出" to "娱乐/电影",
        "游戏" to "娱乐/游戏",
        "影音会员" to "会员/通讯/视频会员",
        "旅游度假" to "旅行",
        "收藏爱好" to "娱乐/休闲",
        "看病治疗" to "医疗/治疗",
        "药品" to "医疗/药品",
        "牙科" to "医疗/就诊",
        "医美" to "医疗/治疗",
        "体检疫苗" to "医疗/就诊",
        "保健养生" to "医疗/药品",
        "康复陪护" to "医疗/住院",
    )

    private val incomeMigration = mapOf(
        "工资" to "职业收入/薪资",
        "薪资" to "职业收入/薪资",
        "奖金" to "职业收入/奖金",
        "公积金" to "职业收入/公积金",
        "礼物" to "其他收益",
        "理财收益" to "投资回报/基金股票",
        "利息" to "投资回报/利息",
        "兼职外快" to "职业收入/薪资",
        "报销入账" to "其他收益",
        "退款" to "其他收益",
        "其他收入" to "其他收益",
    )
}
