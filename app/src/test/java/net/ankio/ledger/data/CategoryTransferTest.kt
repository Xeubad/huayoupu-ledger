package net.ankio.ledger.data

import net.ankio.ledger.core.Direction.EXPENSE
import net.ankio.ledger.core.Direction.INCOME
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class CategoryTransferTest {
    private val tree = CategoryTree(
        custom = listOf(CustomCategory("自建", EXPENSE), CustomCategory("早餐", EXPENSE, "自建"),
            CustomCategory("晚餐", EXPENSE, "自建"), CustomCategory("周末", EXPENSE, "自建"),
            CustomCategory("独立", EXPENSE), CustomCategory("会员", EXPENSE), CustomCategory("通讯", EXPENSE)),
        renames = listOf(CategoryRename(EXPENSE, "餐饮/三餐", "早餐")),
        disabled = setOf("自建/晚餐")
    ).tree(EXPENSE, true)

    private fun key(path: String) = Key(EXPENSE, path)

    @Test fun renameIncludesArchivedChildrenAndPreservesExactRootIdentity() {
        val plan = CategoryTransfer("RENAME", key("自建"), newName = "生活圈")
        assertEquals(mapOf("自建" to "生活圈", "自建/早餐" to "生活圈/早餐",
            "自建/晚餐" to "生活圈/晚餐", "自建/周末" to "生活圈/周末"), plan.mapping(tree))
        val move = CategoryTransfer("DEMOTE", key("独立"), key("会员/通讯"))
        assertEquals(mapOf("独立" to "会员/通讯/独立"), move.mapping(tree))
    }

    @Test fun rejectsAliasCollisionSlashCollisionNonLeafAndCrossDirection() {
        listOf(CategoryTransfer("REPARENT", key("自建/早餐"), key("餐饮")),
            CategoryTransfer("DEMOTE", key("通讯"), key("会员")),
            CategoryTransfer("DEMOTE", key("自建"), key("餐饮")),
            CategoryTransfer("REPARENT", key("自建/早餐"), Key(INCOME, "副业")),
            CategoryTransfer("PROMOTE", key("会员/通讯")),
            CategoryTransfer("BILLS", key("自建"), key("自建/晚餐"))).forEach {
            assertThrows(IllegalArgumentException::class.java) { it.mapping(tree) }
        }
    }

    @Test fun orderRequiresCompleteSetWithHiddenSlotLocked() {
        val siblings = tree.findCategory("自建")!!.children
        validateCategoryOrder(siblings, listOf("周末", "晚餐", "早餐"))
        for (invalid in listOf(listOf("早餐", "周末"), listOf("早餐", "周末", "晚餐"), listOf("早餐", "晚餐", "早餐"))) {
            assertThrows(IllegalArgumentException::class.java) { validateCategoryOrder(siblings, invalid) }
        }
    }

    @Test fun legacyAmbiguousPathCannotRedirectBuiltInReferences() {
        val legacy = CategoryTree(
            custom = listOf(CustomCategory("会员", EXPENSE), CustomCategory("通讯", EXPENSE, "会员")),
            order = listOf("会员")
        ).tree(EXPENSE, true)
        val ambiguous = key("会员/通讯")
        for (request in listOf(
            CategoryTransfer("RENAME", key("会员"), newName = "常用"),
            CategoryTransfer("DELETE", ambiguous),
            CategoryTransfer("BILLS", key("餐饮"), ambiguous)
        )) {
            assertThrows(IllegalArgumentException::class.java) { request.mapping(legacy) }
        }
        assertEquals(mapOf("餐饮" to "交通"), CategoryTransfer("BILLS", key("餐饮"), key("交通")).mapping(legacy))
    }

    @Test fun billsOnlyIncludeExplicitChildrenAndLocalCalendarDays() {
        val day = LocalDate.parse("2026-03-08")
        val zone = ZoneId.of("America/New_York")
        val plan = CategoryTransfer("BILLS", key("自建"), key("餐饮"), from = day, through = day)
        assertEquals(setOf("自建"), plan.mapping(tree).keys)
        assertEquals(setOf("自建", "自建/晚餐", "自建/周末"),
            plan.copy(target = key("自建/早餐"), includeChildren = true).mapping(tree).keys)
        val (start, end) = plan.bounds(zone)
        assertEquals(23 * 3600000L, end!! - start!!)
    }
}
