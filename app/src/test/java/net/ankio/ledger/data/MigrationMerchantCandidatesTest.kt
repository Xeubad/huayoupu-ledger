package net.ankio.ledger.data

import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.Direction.EXPENSE
import net.ankio.ledger.core.Direction.INCOME
import org.junit.Assert.*
import org.junit.Test

class MigrationMerchantCandidatesTest {
    private fun bill(id: Long, name: String, path: String = "餐饮", side: Direction = EXPENSE) =
        MigratedMerchantBill(id, name, side, path)

    private val usable = mapOf(EXPENSE to setOf("餐饮", "购物"), INCOME to setOf("其他收益"))

    @Test fun twoDistinctBillsPerDirectionAndConflictsKeepAllPaths() {
        val rows = listOf(bill(1, "合成早餐铺"), bill(2, "合成早餐铺"),
            bill(3, "合成早餐铺", "其他收益", INCOME), bill(4, "合成杂货铺", "购物"),
            bill(5, "合成杂货铺", "已封存合成分类"), bill(6, "合成票务行"), bill(6, "合成票务行"),
            bill(7, "合成米店"), bill(8, "合成米店", "\u3000"))
        val candidates = migrationMerchantCandidates(rows, emptySet(), usable).associateBy { it.name }
        assertEquals(setOf("合成早餐铺", "合成杂货铺"), candidates.keys)
        val breakfast = candidates.getValue("合成早餐铺")
        assertEquals(EXPENSE, breakfast.direction)
        assertEquals(listOf(MigratedMerchantCategory("餐饮", 2, true)), breakfast.categories)
        val grocery = candidates.getValue("合成杂货铺")
        assertEquals(2, grocery.count)
        assertEquals(setOf(MigratedMerchantCategory("购物", 1, true),
            MigratedMerchantCategory("已封存合成分类", 1, false)), grocery.categories.toSet())
    }

    @Test fun normalizedWholeChannelNamesAndWhitespaceAreExcludedButRealShopsSurvive() {
        val channelNames = listOf("支付宝", "支付宝扣款", "微信支付", "微信", "云闪付", "银行卡", "信用卡",
            "美团支付", "京东支付", "拼多多支付", "花呗", "余额宝")
        val excluded = channelNames.flatMap { listOf(it, "$it（１２３４）", "$it 付款成功", "$it-尾号 1234") } +
            listOf("", "\u3000", " 合成米店", "合成米店\t", "合成米店\u00a0", "支付宝 扣款", "云闪付-Ｖ２")
        val actual = listOf("合成支付宝便利店", "微信支付研究书店", "合成花呗咖啡", "云闪付合成便利店1234")
        val rows = (excluded + actual).flatMapIndexed { index, name ->
            listOf(bill(2L * index, name), bill(2L * index + 1, name))
        }
        assertEquals(actual.toSet(), migrationMerchantCandidates(rows, emptySet(), usable).map { it.name }.toSet())
    }

    @Test fun anyExistingDecisionSuppressesOnlyItsOwnMerchantAndDirection() {
        val name = "合成早餐铺"
        val key = requireNotNull(MerchantNames.key(name))
        val rows = listOf(bill(1, name), bill(2, name), bill(3, name, "其他收益", INCOME),
            bill(4, name, "其他收益", INCOME))
        val candidates = migrationMerchantCandidates(rows, setOf(key to EXPENSE), usable)
        assertEquals(listOf(INCOME), candidates.map { it.direction })
    }
}
