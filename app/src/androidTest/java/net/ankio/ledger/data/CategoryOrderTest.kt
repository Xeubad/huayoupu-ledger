package net.ankio.ledger.data

import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.ankio.ledger.core.Capture
import net.ankio.ledger.core.Direction.EXPENSE
import net.ankio.ledger.core.Direction.INCOME
import net.ankio.ledger.core.ParsedBill
import net.ankio.ledger.core.Source
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class CategoryOrderTest {
    private fun withStore(test: (LedgerStore) -> Unit) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "category-order-${UUID.randomUUID()}.db"
        try {
            LedgerStore(context, name).use(test)
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun restoringSlashParentRemovesOnlyItsAliasAndKeepsBillPaths() = withStore { store ->
        val path = "会员/通讯"
        val now = System.currentTimeMillis()
        val bill = ParsedBill(100, EXPENSE, "测试商户", path, now, null, true, "")
        val saved = store.ingest(Capture(Source.MANUAL, "manual", "测试", now), bill) as IngestResult.Saved
        store.editCategory(EXPENSE, path, "通信服务", "wifi")
        store.editCategory(EXPENSE, "$path/话费", "手机费", null)
        assertEquals("通信服务/手机费", store.categoryLabel(EXPENSE, "$path/话费"))

        store.editCategory(EXPENSE, path, path, "phone")
        assertEquals(listOf(CategoryRename(EXPENSE, "$path/话费", "手机费")), store.categoryRenames())
        assertEquals("$path/手机费", store.categoryLabel(EXPENSE, "$path/话费"))
        assertEquals(listOf(CategoryIcon(EXPENSE, path, "phone")), store.categoryIcons())
        assertEquals(path, store.get(saved.record.id)!!.bill.category)
    }

    @Test fun iconWriteFailureRollsBackAliasRemoval() = withStore { store ->
        val path = "会员/通讯"
        store.editCategory(EXPENSE, path, "通信服务", "wifi")
        store.writableDatabase.execSQL("""CREATE TRIGGER reject_icon BEFORE INSERT ON category_icons
            BEGIN SELECT RAISE(ABORT, 'reject icon'); END""")

        assertThrows(SQLiteException::class.java) { store.editCategory(EXPENSE, path, path, "phone") }
        assertEquals("通信服务", store.categoryLabel(EXPENSE, path))
        assertEquals(listOf(CategoryIcon(EXPENSE, path, "wifi")), store.categoryIcons())
    }

    @Test fun historicalSamePathBlocksRestoreAndPreservesAliasAndIcon() = withStore { store ->
        val path = "会员/通讯"
        store.editCategory(EXPENSE, path, "通信服务", "wifi")
        val historical = listOf(CustomCategory("会员", EXPENSE), CustomCategory("通讯", EXPENSE, "会员"))
        historical.forEach { category ->
            store.writableDatabase.execSQL("INSERT INTO custom_categories(name,direction,parent) VALUES (?,?,?)",
                arrayOf(category.name, category.direction.name, category.parent))
        }
        store.setCategoryDisabled(EXPENSE, "会员", true)

        val error = assertThrows(IllegalArgumentException::class.java) {
            store.editCategory(EXPENSE, path, path, "phone")
        }
        assertTrue(error.message.orEmpty().contains(path))
        assertTrue(error.message.orEmpty().contains("子分类"))
        assertEquals("通信服务", store.categoryLabel(EXPENSE, path))
        assertEquals(listOf(CategoryIcon(EXPENSE, path, "wifi")), store.categoryIcons())
        assertEquals(historical.toSet(), store.customCategories().toSet())
    }

    @Test fun addRejectsAmbiguousPathsBeforeWriting() = withStore { store ->
        val member = CustomCategory("会员", EXPENSE)
        assertTrue(store.addCategory(member))
        val collision = CustomCategory("通讯", EXPENSE, "会员")
        val error = assertThrows(IllegalArgumentException::class.java) { store.addCategory(collision) }
        assertTrue(error.message.orEmpty().contains("会员/通讯"))
        assertFalse(collision in store.customCategories())
        assertTrue(store.addCategory(collision.copy(name = "其他")))
        assertTrue("会员/通讯/话费" in store.categoryNames(EXPENSE))
        assertTrue(store.addCategory(member.copy(direction = INCOME)))
        assertTrue(store.addCategory(collision.copy(direction = INCOME)))
    }

    @Test fun renameAndAddCheckBothOrdersOfCreatingADisplayCollision() = withStore { store ->
        store.editCategory(EXPENSE, "餐饮", "会员", null)
        assertThrows(IllegalArgumentException::class.java) {
            store.addCategory(CustomCategory("通讯", EXPENSE, "餐饮"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.editCategory(EXPENSE, "餐饮/三餐", "通讯", null)
        }
        assertEquals("会员/三餐", store.categoryLabel(EXPENSE, "餐饮/三餐"))
        store.editCategory(EXPENSE, "餐饮", "餐饮", null)
        assertTrue(store.addCategory(CustomCategory("通讯", EXPENSE, "餐饮")))
        store.setCategoryDisabled(EXPENSE, "餐饮/通讯", true)
        assertThrows(IllegalArgumentException::class.java) {
            store.editCategory(EXPENSE, "餐饮", "会员", null)
        }
        assertTrue(store.categoryRenames().isEmpty())
    }

    @Test fun slashParentLocksArchivedChildSlotForDragAndMove() = withStore { store ->
        val parent = "会员/通讯"
        assertTrue(store.addCategory(CustomCategory("会员", EXPENSE)))
        assertTrue(store.addCategory(CustomCategory("年费", EXPENSE, "会员")))
        assertTrue(store.saveCategoryOrder(EXPENSE, "会员", listOf("年费")))
        assertTrue(store.addCategory(CustomCategory("流量", EXPENSE, parent)))
        store.setCategoryDisabled(EXPENSE, "$parent/宽带", true)
        val visible = listOf("话费", "购物会员", "视频会员", "流量")
        val complete = listOf("话费", "购物会员", "视频会员", "宽带", "流量")
        assertFalse(store.saveCategoryOrder(EXPENSE, parent, visible))
        assertTrue(store.saveCategoryOrder(EXPENSE, parent, complete))
        for (invalid in listOf(visible + "宽带", visible + "话费", visible.drop(1), visible.map { "通讯/$it" })) {
            assertFalse(store.saveCategoryOrder(EXPENSE, parent, invalid))
        }
        assertEquals(complete, store.childOrder(EXPENSE, parent))
        assertTrue(store.moveCategory(EXPENSE, "$parent/话费", 1))
        assertEquals(listOf("购物会员", "话费", "视频会员", "宽带", "流量"), store.childOrder(EXPENSE, parent))
        assertTrue(store.moveCategory(EXPENSE, parent, -1))
        assertTrue(parent in store.categoryOrder(EXPENSE))
    }

    @Test fun resetClearsAllOrdersOnlyForRequestedDirectionAndKeepsHistoryAndArchives() = withStore { store ->
        val parent = "宠物"
        assertTrue(store.addCategory(CustomCategory(parent, EXPENSE)))
        val children = listOf("罐头", "玩具")
        children.forEach { assertTrue(store.addCategory(CustomCategory(it, EXPENSE, parent))) }
        val now = System.currentTimeMillis()
        val bill = ParsedBill(100, EXPENSE, "测试商户", "宠物/玩具", now, null, true, "")
        val saved = store.ingest(Capture(Source.MANUAL, "manual", "测试", now), bill) as IngestResult.Saved
        assertTrue(store.saveCategoryOrder(EXPENSE, parent, children.reversed()))
        assertTrue(store.moveCategory(EXPENSE, "餐饮/三餐", 1))
        store.setCategoryDisabled(EXPENSE, parent, true)
        assertTrue(store.categoryNames(EXPENSE).none { it == parent || it.startsWith("$parent/") })
        assertFalse(store.saveCategoryOrder(EXPENSE, parent, children))
        val tops = store.topLevelCategoryNames(EXPENSE).reversed()
        assertFalse(store.saveCategoryOrder(EXPENSE, null, tops))
        assertTrue(store.saveCategoryOrder(EXPENSE, null, tops + parent))
        val income = store.topLevelCategoryNames(INCOME).reversed()
        val salary = listOf("奖金", "薪资", "公积金")
        assertTrue(store.saveCategoryOrder(INCOME, null, income))
        assertTrue(store.saveCategoryOrder(INCOME, "职业收入", salary))

        store.resetCategoryOrder(EXPENSE)
        assertTrue(store.categoryOrder(EXPENSE).isEmpty())
        assertTrue(store.childOrder(EXPENSE, parent).isEmpty())
        assertTrue(store.childOrder(EXPENSE, "餐饮").isEmpty())
        assertEquals(income, store.categoryOrder(INCOME))
        assertEquals(salary, store.childOrder(INCOME, "职业收入"))
        assertEquals(setOf(parent), store.disabledCategories()[EXPENSE])
        assertEquals("宠物/玩具", store.get(saved.record.id)!!.bill.category)
        store.setCategoryDisabled(EXPENSE, parent, false)
        assertTrue("宠物/玩具" in store.categoryNames(EXPENSE))
    }

    @Test fun failureClearingChildOrderRollsBackTopOrder() = withStore { store ->
        assertTrue(store.moveCategory(EXPENSE, "餐饮", 1))
        assertTrue(store.moveCategory(EXPENSE, "餐饮/三餐", 1))
        val tops = store.categoryOrder(EXPENSE)
        val children = store.childOrder(EXPENSE, "餐饮")
        store.writableDatabase.execSQL("""CREATE TRIGGER reject_reset BEFORE DELETE ON category_child_order
            BEGIN SELECT RAISE(ABORT, 'reject reset'); END""")
        assertThrows(SQLiteException::class.java) { store.resetCategoryOrder(EXPENSE) }
        assertEquals(tops, store.categoryOrder(EXPENSE))
        assertEquals(children, store.childOrder(EXPENSE, "餐饮"))
    }
}
