package net.ankio.ledger.data

import net.ankio.ledger.core.Direction
import org.junit.Assert.assertEquals
import org.junit.Test

/** 分类决策链：商户记忆 > 历史统计 > AI 建议 > 本地规则 > 兜底。 */
class CategoryResolverTest {
    private val valid = setOf(
        "餐饮", "餐饮/日常用餐", "餐饮/奶茶", "购物", "交通", "其他支出",
        "工资", "其他收益",
    )

    private fun resolve(
        memory: String? = null,
        history: Map<String, Int>? = null,
        ai: String? = null,
        local: String? = null,
        direction: Direction = Direction.EXPENSE,
    ) = CategoryResolver.resolve(direction, memory, history, ai, local, valid)

    @Test
    fun memoryWinsOverEverything() {
        val decision = resolve(memory = "餐饮/奶茶", history = mapOf("交通" to 5), ai = "购物", local = "交通")
        assertEquals("餐饮/奶茶", decision.category)
        assertEquals(CategoryResolver.MEMORY, decision.source)
    }

    @Test
    fun historyWinsWhenNoMemory() {
        val decision = resolve(history = mapOf("餐饮" to 4, "交通" to 1), ai = "购物", local = "交通")
        assertEquals("餐饮", decision.category)
        assertEquals(CategoryResolver.HISTORY, decision.source)
    }

    @Test
    fun aiWinsWhenNoMemoryOrHistory() {
        val decision = resolve(ai = "餐饮/日常用餐", local = "交通")
        assertEquals("餐饮/日常用餐", decision.category)
        assertEquals(CategoryResolver.AI, decision.source)
    }

    @Test
    fun localRuleUsedWhenAiMissing() {
        val decision = resolve(local = "交通")
        assertEquals("交通", decision.category)
        assertEquals(CategoryResolver.LOCAL, decision.source)
    }

    @Test
    fun fallbackWhenNothingMatches() {
        val decision = resolve(ai = "不存在的分类", local = "旧分类")
        assertEquals("其他支出", decision.category)
        assertEquals(CategoryResolver.FALLBACK, decision.source)
    }

    @Test
    fun incomeFallsBackToIncomeCategory() {
        val decision = resolve(direction = Direction.INCOME)
        assertEquals("其他收益", decision.category)
    }

    @Test
    fun invalidMemoryFallsThroughToNextSource() {
        val decision = resolve(memory = "已删除分类", ai = "餐饮")
        assertEquals("餐饮", decision.category)
        assertEquals(CategoryResolver.AI, decision.source)
    }

    @Test
    fun historyAcceptsSingleSample() {
        // 商户历史只有 1 笔也视为当前习惯，优先于 AI 建议。
        val decision = resolve(history = mapOf("餐饮" to 1), ai = "交通")
        assertEquals("餐饮", decision.category)
        assertEquals(CategoryResolver.HISTORY, decision.source)
    }

    @Test
    fun historyNeedsSixtyPercentMajority() {
        // 2/4 = 50%，未达 60%，视为不确定。
        val decision = resolve(history = mapOf("餐饮" to 2, "交通" to 2), ai = "购物")
        assertEquals("购物", decision.category)
        assertEquals(CategoryResolver.AI, decision.source)
    }

    @Test
    fun historyIgnoresUnknownCategories() {
        val decision = resolve(history = mapOf("已删除分类" to 5), local = "交通")
        assertEquals("交通", decision.category)
        assertEquals(CategoryResolver.LOCAL, decision.source)
    }

    @Test
    fun whitespaceIsTrimmed() {
        val decision = resolve(ai = "  餐饮  ")
        assertEquals("餐饮", decision.category)
    }
}
