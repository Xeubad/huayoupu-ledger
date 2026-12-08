package net.ankio.ledger.data

import net.ankio.ledger.core.Direction

/**
 * 识别结果的分类决策链：商户记忆 > 商户历史 > AI 建议 > 本地规则 > 兜底。
 * 纯函数，方便 JVM 单测；合法分类由调用方按当前账本（含自定义分类）传入。
 */
object CategoryResolver {
    const val MEMORY = "memory"
    const val HISTORY = "history"
    const val AI = "ai"
    const val LOCAL = "local"
    const val FALLBACK = "fallback"

    /** 历史统计至少 1 笔、且最高频分类占比 ≥60% 才采用；最近一笔即可代表当前习惯。 */
    private const val HISTORY_MIN_SAMPLES = 1
    private const val HISTORY_MIN_SHARE = 0.6

    /** 兜底分类不写进商户档案，否则「其他支出」会永久挡住 AI 和本地规则。 */
    fun isFallback(category: String): Boolean = category in setOf("", "其他", "其他支出", "其他收益")

    data class Decision(val category: String, val source: String)

    fun resolve(
        direction: Direction,
        memory: String?,
        history: Map<String, Int>?,
        aiSuggestion: String?,
        localCategory: String?,
        validCategories: Set<String>,
    ): Decision {
        valid(memory, validCategories)?.let { return Decision(it, MEMORY) }
        dominant(history, validCategories)?.let { return Decision(it, HISTORY) }
        valid(aiSuggestion, validCategories)?.let { return Decision(it, AI) }
        valid(localCategory, validCategories)?.let { return Decision(it, LOCAL) }
        return Decision(fallback(direction, validCategories), FALLBACK)
    }

    private fun valid(value: String?, validCategories: Set<String>): String? =
        value?.trim()?.takeIf { it.isNotEmpty() && it in validCategories }

    private fun dominant(history: Map<String, Int>?, validCategories: Set<String>): String? {
        val counts = history?.filterKeys { it in validCategories }?.filterValues { it > 0 } ?: return null
        val total = counts.values.sum()
        if (total < HISTORY_MIN_SAMPLES) return null
        val (category, count) = counts.maxByOrNull { it.value } ?: return null
        // 并列最高频时取先出现项；占比不足则放弃，交给下一来源。
        return category.takeIf { count.toDouble() / total >= HISTORY_MIN_SHARE }
    }

    private fun fallback(direction: Direction, validCategories: Set<String>): String {
        val preferred = if (direction == Direction.INCOME) "其他收益" else "其他支出"
        return preferred.takeIf { it in validCategories } ?: "其他"
    }
}
