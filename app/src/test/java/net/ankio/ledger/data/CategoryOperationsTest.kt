package net.ankio.ledger.data

import net.ankio.ledger.core.Direction.EXPENSE
import net.ankio.ledger.core.Direction.INCOME
import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneOffset

class CategoryOperationsTest {
    private val custom = listOf(CustomCategory("自建", EXPENSE), CustomCategory("可移动", EXPENSE),
        CustomCategory("流量包", EXPENSE, "会员/通讯"), CustomCategory("隐藏", EXPENSE, "自建"))
    private val tree = CategoryTree(custom, disabled = setOf("自建/隐藏")).tree(EXPENSE, true)
    private val defaults = mapOf("default_category:demo" to "自建")
    private fun key(path: String) = Key(EXPENSE, path)
    private fun plan(change: CategoryTransfer) = CategoryPlan(change, tree, defaults, ZoneOffset.UTC)

    @Test fun channelChangesRequireRootRenameAndBlockDemotion() {
        val rename = CategoryTransfer("RENAME", key("自建"), newName = "生活圈")
        val result = plan(rename)
        assertEquals(mapOf("default_category:demo" to "生活圈"), result.channelChanges)
        val json = result.json("plan")
        assertEquals("生活圈", json.getJSONObject("targetKey").getString("path"))
        assertEquals("生活圈/隐藏", json.getJSONObject("mapping").getString("自建/隐藏"))
        assertEquals(1, json.getJSONObject("references").getInt("CHANNEL"))
        val demote = CategoryTransfer("DEMOTE", key("可移动"), key("会员/通讯"))
        val blocked = CategoryPlan(demote, tree, mapOf("default_category:demo" to "可移动"), ZoneOffset.UTC)
        assertEquals(1, blocked.blockers.values.single())
        assertTrue(blocked.channelChanges.isEmpty())
        val income = CategoryTree(listOf(CustomCategory("自建", INCOME))).tree(INCOME, true)
        assertTrue(CategoryPlan(rename.copy(source = Key(INCOME, "自建")), income, defaults, ZoneOffset.UTC).channelChanges.isEmpty())
    }

    @Test fun hiddenChildrenBlockDeletionAndReceiptFingerprintIsStable() {
        val request = CategoryTransfer("DELETE", key("自建"))
        val plan = plan(request)
        assertEquals(1, plan.blockers["子分类"])
        assertTrue(plan.json("").isNull("targetKey"))
        val hash = plan.fingerprint
        assertEquals(hash, plan.fingerprint)
        assertNotEquals(hash, CategoryPlan(request, tree, emptyMap(), ZoneOffset.UTC).fingerprint)
        assertNotEquals(hash, CategoryPlan(request, CategoryTree(custom).tree(EXPENSE, true), defaults, ZoneOffset.UTC).fingerprint)
    }

    @Test fun slashRootChildPromotesOrMovesWithoutLosingItsLocalName() {
        val source = key("会员/通讯/流量包")
        val promote = CategoryTransfer("PROMOTE", source)
        assertEquals("流量包", promote.mapping(tree)[source.path])
        assertEquals("自建/流量包", CategoryTransfer("REPARENT", source, key("自建")).mapping(tree)[source.path])
        assertThrows(IllegalArgumentException::class.java) {
            CategoryTransfer("REPARENT", source, key("餐饮/三餐")).mapping(tree)
        }
    }

    @Test fun billTotalsKeepSignedLongPrecisionAndRejectOverflow() {
        val total = BillTotal()
        total.add(EXPENSE, 9007199254740993L)
        total.add(EXPENSE, 19L)
        assertEquals(-9007199254741012L, total.amount)
        assertEquals(2, total.count)
        assertThrows(ArithmeticException::class.java) { total.add(EXPENSE, Long.MAX_VALUE) }
        assertEquals(2, total.count)
    }
}
