package net.ankio.ledger.data

import net.ankio.ledger.core.Direction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CategoryCatalogTest {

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
    fun `fallback categories stay locked`() {
        assertTrue("其他支出" in net.ankio.ledger.data.CategoryState.lockedPaths)
        assertTrue("其他收益" in net.ankio.ledger.data.CategoryState.lockedPaths)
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
