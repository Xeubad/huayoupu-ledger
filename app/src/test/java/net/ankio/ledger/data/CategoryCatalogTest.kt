package net.ankio.ledger.data

import net.ankio.ledger.core.Direction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CategoryCatalogTest {

    @Test fun slashAndArchive() {
        val d = Direction.EXPENSE
        val source = CategoryTree(
            custom = listOf(CustomCategory("会员", d), CustomCategory("年费", d, "会员"),
                CustomCategory("漫游", d, "会员/通讯"), CustomCategory("奖金", Direction.INCOME)),
            renames = listOf(CategoryRename(d, "会员/通讯", "通信"), CategoryRename(d, "会员/通讯/话费", "手机")),
            icons = listOf(CategoryIcon(d, "会员/通讯", "wifi"), CategoryIcon(d, "会员/通讯/话费", "phone")),
            disabled = setOf("会员", "会员/通讯/宽带"),
            order = listOf("旧项", "会员/通讯", "会员/通讯"),
            childOrders = mapOf("会员/通讯" to listOf("漫游", "话费"))
        )
        val nodes = source.tree(d, false)
        val group = nodes.first()
        assertNull(group.parentKey)
        assertEquals(Key(d, "会员/通讯"), group.key)
        assertEquals("通信", group.label)
        assertEquals(listOf("漫游", "手机", "视频会员", "购物会员"), group.children.map { it.label })
        assertEquals(listOf(0, 1, 2, 3), group.children.map { it.order })
        assertEquals(group.key, group.children[1].parentKey)
        assertEquals("会员/通讯/话费", group.children[1].key.path)
        assertEquals("phone", group.children[1].icon)
        assertEquals("wifi", group.icon)
        assertEquals("phone", group.children.first().icon)
        assertEquals("play", group.children[2].icon)
        assertFalse(group.children.first().builtIn)
        assertTrue(nodes.none { it.key.path in listOf("会员", "奖金") })
        val all = source.tree(d, true)
        val archived = all.single { it.key.path == "会员" }
        assertTrue(archived.ownDisabled)
        assertFalse(archived.children.single().ownDisabled)
        assertTrue(archived.children.single().effectiveDisabled)
        assertTrue(all.first().children.last().ownDisabled)
    }

    @Test fun childIconsUseFullPathThenChildRuleThenDefaultGroupIcon() {
        val d = Direction.EXPENSE
        val nodes = CategoryTree(icons = listOf(
            CategoryIcon(d, "交通", "gift"), CategoryIcon(d, "交通/加油", "gift")
        )).tree(d, true)
        assertEquals("gift", nodes.findCategory("交通")?.icon)
        assertEquals("taxi", nodes.findCategory("交通/打车")?.icon)
        assertEquals("bus", nodes.findCategory("交通/飞机")?.icon)
        assertEquals("gift", nodes.findCategory("交通/加油")?.icon)
        CategoryIcon(d, "会员/通讯/话费", "gift").validate()
    }

    @Test fun previewCoversEntireCatalogWithSyntheticChanges() {
        Direction.entries.forEach { direction ->
            val nodes = sampleCategories(direction)
            val options = nodes.flatMap { listOf(it) + it.children }
            assertEquals(CategoryCatalog.builtInNames(direction).toSet(),
                options.filter { it.builtIn }.map { it.key.path }.toSet())
            assertFalse(nodes.first().builtIn)
            assertTrue(options.any { it.builtIn && !it.key.path.endsWith(it.label) })
            assertTrue(options.none { it.effectiveDisabled || it.label == "封存示例" })
        }
    }

    @Test
    fun `archived custom parents hide their children without matching slash named groups`() {
        val names = listOf("会员", "会员/年费", "会员/通讯", "会员/通讯/话费", "会员卡", "会员卡/充值")
        assertEquals(
            listOf("会员/通讯", "会员/通讯/话费", "会员卡", "会员卡/充值"),
            CategoryCatalog.usable(names, Direction.EXPENSE, setOf("会员"))
        )
        assertEquals(
            listOf("会员", "会员/年费", "会员卡", "会员卡/充值"),
            CategoryCatalog.usable(names, Direction.EXPENSE, setOf("会员/通讯"))
        )
    }

    @Test
    fun `every built-in child resolves to its full parent and local name`() {
        for (direction in Direction.entries) {
            for (group in CategoryCatalog.groups(direction)) {
                assertNull(CategoryCatalog.parentOf(direction, group.name))
                for (child in group.children) {
                    val path = "${group.name}/$child"
                    val parent = CategoryCatalog.parentOf(direction, path)
                    assertEquals(group.name, parent)
                    assertEquals(child, path.removePrefix("$parent/"))
                }
            }
        }
    }

    @Test
    fun `built-in names expose every top level and child`() {
        Direction.entries.forEach { direction ->
            CategoryCatalog.groups(direction).forEach { group ->
                assertTrue(group.name in CategoryCatalog.builtInNames(direction))
                group.children.forEach { child ->
                    assertTrue("${group.name}/$child" in CategoryCatalog.builtInNames(direction))
                }
            }
        }
    }

    @Test
    fun `top level check rejects children`() {
        assertTrue(CategoryCatalog.isTopLevel(Direction.EXPENSE, "餐饮"))
        assertFalse(CategoryCatalog.isTopLevel(Direction.EXPENSE, "餐饮/咖啡"))
        assertFalse(CategoryCatalog.isTopLevel(Direction.EXPENSE, "工资"))
        assertTrue(CategoryCatalog.isTopLevel(Direction.INCOME, "职业收入"))
        assertFalse(CategoryCatalog.isTopLevel(Direction.INCOME, "薪资"))
    }

    @Test
    fun `legacy values migrate to the new tree`() {
        assertEquals("购物/日常", CategoryCatalog.migrationTarget(Direction.EXPENSE, "服饰"))
        assertEquals("购物/日常", CategoryCatalog.migrationTarget(Direction.EXPENSE, "日用"))
        assertEquals("会员/通讯/话费", CategoryCatalog.migrationTarget(Direction.EXPENSE, "通讯"))
        assertEquals("娱乐", CategoryCatalog.migrationTarget(Direction.EXPENSE, "娱乐"))
        assertEquals("其他支出", CategoryCatalog.migrationTarget(Direction.EXPENSE, "其他"))
        assertEquals("职业收入/薪资", CategoryCatalog.migrationTarget(Direction.INCOME, "兼职外快"))
        assertEquals("职业收入/薪资", CategoryCatalog.migrationTarget(Direction.INCOME, "工资"))
        assertEquals("其他收益", CategoryCatalog.migrationTarget(Direction.INCOME, "礼物"))
        assertEquals("其他收益", CategoryCatalog.migrationTarget(Direction.INCOME, "报销入账"))
    }

    @Test
    fun `unknown or already-new values stay untouched`() {
        assertNull(CategoryCatalog.migrationTarget(Direction.EXPENSE, "餐饮/咖啡"))
        assertNull(CategoryCatalog.migrationTarget(Direction.EXPENSE, "自定义分类"))
        assertEquals("餐饮/咖啡", CategoryCatalog.normalizeLegacy(Direction.EXPENSE, "餐饮/咖啡"))
        assertEquals("自定义分类", CategoryCatalog.normalizeLegacy(Direction.EXPENSE, "自定义分类"))
    }

    @Test
    fun `recognizer aliases normalize to top levels`() {
        assertEquals("餐饮", CategoryCatalog.normalizeLegacy(Direction.EXPENSE, "餐饮美食"))
        assertEquals("交通", CategoryCatalog.normalizeLegacy(Direction.EXPENSE, "交通出行"))
        assertEquals("购物/日常", CategoryCatalog.normalizeLegacy(Direction.EXPENSE, "日用购物"))
        assertEquals("购物", CategoryCatalog.normalizeLegacy(Direction.EXPENSE, "购物消费"))
        assertEquals("其他支出", CategoryCatalog.normalizeLegacy(Direction.EXPENSE, "其他"))
    }

    @Test
    fun `migration respects direction`() {
        assertNull(CategoryCatalog.migrationTarget(Direction.EXPENSE, "工资"))
        assertNull(CategoryCatalog.migrationTarget(Direction.INCOME, "服饰"))
        assertNull(CategoryCatalog.migrationTarget(null, "工资"))
    }

    @Test
    fun `matches sql keeps three placeholders`() {
        val sql = CategoryCatalog.matchesSql()
        assertEquals(3, Regex("\\?").findAll(sql).count())
    }

    @Test
    fun `disabled groups drop the whole group or just one child`() {
        val expense = CategoryCatalog.groups(Direction.EXPENSE, setOf("餐饮", "购物/数码"))
        assertTrue(expense.none { it.name == "餐饮" })
        assertEquals(listOf("日常", "包包", "美妆"), expense.first { it.name == "购物" }.children)
        // 封存一级时，它的二级不会以“孤儿”形式留下。
        assertEquals(CategoryCatalog.groups(Direction.EXPENSE).size - 1, expense.size)

        val income = CategoryCatalog.groups(Direction.INCOME, setOf("投资回报/利息"))
        assertEquals(listOf("基金股票"), income.first { it.name == "投资回报" }.children)
    }

    @Test
    fun `category paths resolve for top level and children`() {
        assertTrue(CategoryCatalog.exists(Direction.EXPENSE, "餐饮"))
        assertTrue(CategoryCatalog.exists(Direction.EXPENSE, "会员/通讯/话费"))
        assertFalse(CategoryCatalog.exists(Direction.EXPENSE, "餐饮/螺蛳粉"))
        assertFalse(CategoryCatalog.exists(Direction.INCOME, "餐饮"))
    }

    @Test
    fun `only the fallback in its own direction stays locked`() {
        assertTrue(CategoryState.isLocked(Direction.EXPENSE, "其他支出"))
        assertTrue(CategoryState.isLocked(Direction.INCOME, "其他收益"))
        assertFalse(CategoryState.isLocked(Direction.EXPENSE, "其他收益"))
        assertFalse(CategoryState.isLocked(Direction.INCOME, "其他支出"))
    }

    @Test
    fun `disabled categories leave recognizer candidates`() {
        val names = CategoryCatalog.builtInNames(Direction.EXPENSE)
        val usable = CategoryCatalog.usable(names, Direction.EXPENSE, setOf("旅行", "餐饮/零食"))
        assertTrue("旅行" !in usable)
        // 封存一级时，它的二级也不能作为候选留下。
        assertTrue(usable.none { it.startsWith("旅行/") })
        assertTrue("餐饮/零食" !in usable)
        assertTrue("餐饮/三餐" in usable)
        // 全部封存时兜底分类仍然合法，识别结果有地方落。
        val onlyFallback = CategoryCatalog.usable(names, Direction.EXPENSE, (names - "其他支出").toSet())
        assertEquals(listOf("其他支出"), onlyFallback)
    }

    @Test
    fun `resolver falls back when the remembered category is disabled`() {
        val candidates = CategoryCatalog.usable(
            CategoryCatalog.builtInNames(Direction.EXPENSE), Direction.EXPENSE, setOf("餐饮"),
        ).toSet()
        val decision = CategoryResolver.resolve(
            Direction.EXPENSE, memory = "餐饮/三餐", history = mapOf("餐饮" to 9), aiSuggestion = "餐饮",
            localCategory = "餐饮", validCategories = candidates,
        )
        assertEquals("其他支出", decision.category)
    }

    @Test
    fun `stored child order leads and unknown children keep built-in order`() {
        val builtIn = CategoryCatalog.groups(Direction.EXPENSE).first { it.name == "餐饮" }.children
        assertEquals(listOf("三餐", "柴米油盐", "食材", "零食", "奶茶咖啡"), builtIn)
        assertEquals(builtIn, CategoryCatalog.orderedChildren(builtIn, emptyList()))
        assertEquals(listOf("柴米油盐", "三餐"), CategoryCatalog.orderedChildren(listOf("三餐", "柴米油盐"), listOf("柴米油盐", "三餐")))
        // 存了已封存/改名的名字也不该丢内容：陌生项放后面，内置项照旧。
        assertEquals(listOf("零食", "三餐"), CategoryCatalog.orderedChildren(listOf("三餐", "零食"), listOf("零食", "已封存")))
    }
}
