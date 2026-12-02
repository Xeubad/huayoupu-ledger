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
        assertTrue(CategoryCatalog.isTopLevel(Direction.INCOME, "工作收入"))
    }

    @Test
    fun `legacy values migrate to the new tree`() {
        assertEquals("购物/服饰鞋包", CategoryCatalog.migrationTarget(Direction.EXPENSE, "服饰"))
        assertEquals("购物/生活用品", CategoryCatalog.migrationTarget(Direction.EXPENSE, "日用"))
        assertEquals("居住/话费网费", CategoryCatalog.migrationTarget(Direction.EXPENSE, "通讯"))
        assertEquals("休闲娱乐", CategoryCatalog.migrationTarget(Direction.EXPENSE, "娱乐"))
        assertEquals("其他支出", CategoryCatalog.migrationTarget(Direction.EXPENSE, "其他"))
        assertEquals("工作收入/副业兼职", CategoryCatalog.migrationTarget(Direction.INCOME, "兼职外快"))
        assertEquals("工作收入/工资", CategoryCatalog.migrationTarget(Direction.INCOME, "工资"))
        assertEquals("人情收入/礼金", CategoryCatalog.migrationTarget(Direction.INCOME, "礼物"))
        assertEquals("其他收入/报销到账", CategoryCatalog.migrationTarget(Direction.INCOME, "报销入账"))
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
        assertEquals("购物/生活用品", CategoryCatalog.normalizeLegacy(Direction.EXPENSE, "日用购物"))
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
}
