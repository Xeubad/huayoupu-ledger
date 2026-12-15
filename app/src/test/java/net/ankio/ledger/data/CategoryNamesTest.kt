package net.ankio.ledger.data

import net.ankio.ledger.core.Direction.EXPENSE
import net.ankio.ledger.core.Direction.INCOME
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CategoryNamesTest {
    @Test fun onlyManualRestoreOfExactBuiltInTopLevelAcceptsSlash() {
        val restore = CategoryRename(EXPENSE, "会员/通讯", "会员/通讯")
        assertThrows(IllegalArgumentException::class.java) { restore.validate() }
        for (invalid in listOf(
            restore.copy(direction = INCOME), restore.copy(path = "餐饮"),
            restore.copy(name = "会员/通话"), restore.copy(name = "会员／通讯"), restore.copy(name = "会员/通讯 "),
            CategoryRename(EXPENSE, "会员/通讯/话费", "会员/通讯/话费"),
            CategoryRename(EXPENSE, "会员/通话", "会员/通话")
        )) {
            assertThrows(IllegalArgumentException::class.java) { invalid.validateForEdit() }
        }
        restore.validateForEdit()
    }

    @Test fun restoringSlashParentRejectsHistoricalStoredAndDisplayedChildPaths() {
        val restore = CategoryRename(EXPENSE, "会员/通讯", "会员/通讯")
        val alias = restore.copy(name = "通信服务")
        val member = CategoryRename(EXPENSE, "餐饮", "会员")
        val child = CategoryRename(EXPENSE, "餐饮/三餐", "通讯")
        val historical = CustomCategory("通讯", EXPENSE, "会员")
        val error = CategoryNames.renameError(restore, listOf(alias), listOf(historical))
        assertTrue(error.orEmpty().contains("会员/通讯"))
        assertTrue(error.orEmpty().contains("子分类"))
        assertFalse(CategoryNames.nameAvailable(restore, listOf(alias, member, child), emptyList()))
        assertFalse(CategoryNames.nameAvailable(restore, listOf(alias, member), listOf(historical.copy(parent = "餐饮"))))
        assertTrue(CategoryNames.nameAvailable(restore, listOf(alias), listOf(
            historical.copy(direction = INCOME), historical.copy(name = "通讯费"), historical.copy(parent = "会员/通讯")
        )))
    }

    @Test fun addingChildChecksStoredAndDisplayedPathsEvenAfterBuiltinRename() {
        val renamed = listOf(CategoryRename(EXPENSE, "会员/通讯", "通信服务"))
        assertEquals("会员/通讯", CategoryNames.conflictingTopLevel(EXPENSE, "会员", "通讯", renamed))
        val alias = CategoryRename(EXPENSE, "餐饮", "会员")
        assertEquals("会员/通讯", CategoryNames.conflictingTopLevel(EXPENSE, "餐饮", "通讯", renamed + alias))
        assertNull(CategoryNames.conflictingTopLevel(EXPENSE, "会员", "其他", renamed))
        assertNull(CategoryNames.conflictingTopLevel(EXPENSE, "会员/通讯", "话费", renamed))
        assertNull(CategoryNames.conflictingTopLevel(INCOME, "会员", "通讯", renamed))
        assertEquals("通信服务/话费", CategoryNames.labels(renamed, EXPENSE, "会员/通讯/话费"))
    }

    @Test fun renamingChildChecksTheDisplayedParent() {
        val parent = CategoryRename(EXPENSE, "餐饮", "会员")
        val child = CategoryRename(EXPENSE, "餐饮/三餐", "通讯")
        assertFalse(CategoryNames.nameAvailable(child, listOf(parent), emptyList()))
        assertTrue(CategoryNames.nameAvailable(child.copy(name = "其他"), listOf(parent), emptyList()))
        assertTrue(CategoryNames.nameAvailable(child, emptyList(), emptyList()))
    }

    @Test fun renamingParentChecksRenamedAndCustomChildrenInItsDirection() {
        val parent = CategoryRename(EXPENSE, "餐饮", "会员")
        val child = CategoryRename(EXPENSE, "餐饮/三餐", "通讯")
        val custom = CustomCategory("通讯", EXPENSE, "餐饮")
        assertFalse(CategoryNames.nameAvailable(parent, listOf(child), emptyList()))
        assertTrue(CategoryNames.renameError(parent, listOf(child), emptyList()).orEmpty().contains("会员/通讯"))
        assertFalse(CategoryNames.nameAvailable(parent, emptyList(), listOf(custom)))
        assertTrue(CategoryNames.nameAvailable(parent, emptyList(), listOf(custom.copy(parent = "购物"))))
        assertTrue(CategoryNames.nameAvailable(parent, emptyList(), listOf(custom.copy(direction = INCOME))))
        val income = CategoryRename(INCOME, "职业收入", "会员")
        val salary = CategoryRename(INCOME, "职业收入/薪资", "通讯")
        assertTrue(CategoryNames.nameAvailable(income, listOf(salary), emptyList()))
    }

    @Test fun slashNamedGroupIsATopLevelSibling() {
        val rename = CategoryRename(EXPENSE, "会员/通讯", "餐饮")
        assertFalse(CategoryNames.nameAvailable(rename, emptyList(), emptyList()))
        assertTrue(CategoryNames.nameAvailable(rename.copy(name = "通讯"), emptyList(), emptyList()))
    }
}
