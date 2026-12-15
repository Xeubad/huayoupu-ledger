package net.ankio.ledger.data

import net.ankio.ledger.core.Direction
import org.junit.Assert.*
import org.junit.Test

class MerchantAliasesTest {
    private val branch = requireNotNull(MerchantNames.key("合成茶坊东店"))
    private val brand = requireNotNull(MerchantNames.key("合成茶坊"))
    private val side = Direction.EXPENSE
    private val match = AliasMatch(branch, brand, side, 10, "合成茶坊", "餐饮")

    @Test fun branchesStayIndependent() {
        val input = DecisionInput(side, branch, setOf("交通", "餐饮", "购物"), local = "购物")
        fun pick(link: AliasMatch?) = decide(input.copy(brand = link?.preference(branch, side)))
        assertEquals("购物", pick(match.copy(confirmedSeq = 0)).path)
        assertEquals("餐饮", pick(match).path)
        assertEquals(ChoiceSource.BRAND, pick(match).source)
        val branchOverride = decide(input.copy(brand = match.preference(branch, side),
            manual = MerchantPreference(branch, side, "交通")))
        assertEquals("交通", branchOverride.path)
        assertEquals(ChoiceSource.USER, branchOverride.source)
        assertEquals("购物", pick(null).path)
        assertNull(match.preference(branch, Direction.INCOME))
        assertNull(match.preference(brand, side))
        assertNull(match.copy(brandName = "支付宝扣款").preference(branch, side))
        assertNull(match.copy(aliasKey = brand).preference(brand, side))
    }

    @Test fun rejectAliasChainsAndCycles() {
        assertTrue(canLink(branch, brand, branchIsBrand = false, brandIsAlias = false))
        assertFalse(canLink(branch, branch, false, false))
        assertFalse(canLink(branch, brand, false, true))
        assertFalse(canLink(brand, branch, true, false))
    }
}
