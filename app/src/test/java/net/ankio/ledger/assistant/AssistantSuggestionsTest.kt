package net.ankio.ledger.assistant

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AssistantSuggestionsTest {
    private fun groups(vararg entries: Pair<String, Long>) = entries.associate { (name, cents) ->
        name to JSONObject().put("amount", cents)
    }

    @Test fun ranksByAbsoluteChangeIncludingDisappearedAndNewMerchants() {
        val now = groups("常去店" to 20000L, "新增店" to 300L, "微信支付" to 9000L, "" to 18000L)
        val prior = groups("常去店" to 20001L, "上期店" to 301L)
        assertEquals("上期店", largestExpenseChange("merchant", now, prior))
        assertEquals("新增店", largestExpenseChange("merchant", now, prior - "上期店"))
        assertNull(largestExpenseChange("merchant", now, now))
    }

    @Test fun ignoresAlipayPlaceholdersInBothPeriods() {
        val now = groups("支付宝扣款" to 9000L, "合成早餐铺" to 500L)
        val prior = groups("支付宝支出" to 5000L)
        assertEquals("合成早餐铺", largestExpenseChange("merchant", now, prior))
    }

    @Test fun includesOneCentChangesAndSkipsMissingOrFlatCategories() {
        assertNull(largestExpenseChange("category", emptyMap(), emptyMap()))
        val prior = groups("餐饮" to 1000L, "交通" to 300L)
        assertNull(largestExpenseChange("category", prior, prior))
        assertEquals("餐饮", largestExpenseChange("category", prior + groups("餐饮" to 999L), prior))
    }
}
