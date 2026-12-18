package net.ankio.ledger.ocr

import kotlinx.coroutines.runBlocking
import net.ankio.ledger.core.Direction
import net.ankio.ledger.data.RecurringBillRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class QuickFeaturesUnitTest {
    @Test fun quickLocalParserExtractsExpenseReimbursementAndCategory() {
        val parser = QuickAiParser()
        val draft = parser.parseLocally(
            sentence = "打车去机场 65.5元 需报销",
            expenseCategories = listOf("餐饮", "交通", "购物"),
            incomeCategories = listOf("工资", "其他收益"),
            accountNames = listOf("微信零钱", "招商银行"),
        )
        assertEquals(6550L, draft.amountCents)
        assertEquals(Direction.EXPENSE, draft.direction)
        assertEquals("交通", draft.category)
        assertTrue(draft.requiresReimbursement)
        assertEquals("local", draft.source)
    }

    @Test fun quickLocalParserRecognizesIncome() {
        val parser = QuickAiParser()
        val draft = parser.parseLocally(
            sentence = "收到工资 12000 招商银行",
            expenseCategories = listOf("餐饮", "交通"),
            incomeCategories = listOf("工资", "奖金"),
            accountNames = listOf("招商银行"),
        )
        assertEquals(1200000L, draft.amountCents)
        assertEquals(Direction.INCOME, draft.direction)
        assertEquals("工资", draft.category)
        assertEquals("招商银行", draft.accountName)
        assertFalse(draft.requiresReimbursement)
    }

    @Test fun quickAiParserUsesAiModelAndReportsTokenUsage() = runBlocking {
        var recordedTotal = 0L
        val parser = QuickAiParser(
            transport = VisionAiTransport { _, _, _ ->
                """{"choices":[{"message":{"content":"{\"amount\":\"28.5\",\"direction\":\"expense\",\"merchant\":\"美团外卖\",\"category\":\"餐饮\",\"account\":\"微信零钱\",\"note\":\"午饭\",\"reimbursement\":false}"}}],"usage":{"prompt_tokens":60,"completion_tokens":25,"total_tokens":85}}"""
            },
            onUsage = { _, usage -> recordedTotal = usage.totalTokens },
        )
        val config = VisionAiConfig(enabled = true, consent = true, baseUrl = "https://api.example.com/v1", model = "gpt-4o-mini", hasApiKey = true)
        val draft = parser.parse(
            sentence = "午饭美团花了28.5微信零钱",
            config = config,
            apiKey = "sk-test",
            expenseCategories = listOf("餐饮", "交通"),
            incomeCategories = listOf("工资"),
            accountNames = listOf("微信零钱"),
        )
        assertEquals(2850L, draft.amountCents)
        assertEquals("美团外卖", draft.merchant)
        assertEquals("餐饮", draft.category)
        assertEquals("微信零钱", draft.accountName)
        assertEquals("ai", draft.source)
        assertEquals(85L, recordedTotal)
    }

    @Test fun recurringRuleComputesDueStatusAndMonthlyNormalization() {
        val monthly = RecurringBillRule(
            id = "r1", title = "房租", direction = Direction.EXPENSE,
            amountCents = 250000L, category = "住房", cycle = RecurringBillRule.CYCLE_MONTHLY,
            dayOfMonth = 15, lastPostedPeriod = "2026-11",
        )
        assertFalse(monthly.isDue(LocalDate.of(2026, 12, 14)))
        assertTrue(monthly.isDue(LocalDate.of(2026, 12, 15)))
        assertEquals(250000L, monthly.monthlyNormalizedCents())

        val yearly = RecurringBillRule(
            id = "r2", title = "云盘年费", direction = Direction.EXPENSE,
            amountCents = 12000L, category = "娱乐", cycle = RecurringBillRule.CYCLE_YEARLY,
            monthOfYear = 12, dayOfMonth = 10, lastPostedPeriod = "2025",
        )
        assertTrue(yearly.isDue(LocalDate.of(2026, 12, 18)))
        assertEquals(1000L, yearly.monthlyNormalizedCents())
    }
}
