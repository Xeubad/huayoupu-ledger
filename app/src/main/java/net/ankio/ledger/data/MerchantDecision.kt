package net.ankio.ledger.data

import net.ankio.ledger.core.Direction

typealias ChoiceSource = net.ankio.ledger.core.CategoryChoiceSource

data class MerchantPreference(val merchantKey: String, val direction: Direction, val path: String)

data class DecisionInput(
    val direction: Direction,
    val merchantKey: String?,
    val validPaths: Set<String>,
    val manual: MerchantPreference? = null,
    val brand: MerchantPreference? = null,
    val history: Map<String, Int> = emptyMap(),
    val ai: String? = null,
    val local: String? = null,
    val channelDefault: String? = null,
    val legacyMemory: String? = null,
    val catalogPaths: Set<String> = validPaths,
)

data class CategoryDecision(val path: String, val source: ChoiceSource, val explicit: Boolean)

/** 目录中有同名节点时先按原路径解释，包括已经封存的自定义节点。 */
internal fun DecisionInput.validPath(value: String?): String? {
    val raw = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val path = when {
        raw in catalogPaths -> raw
        direction == Direction.EXPENSE && raw == "出租车" -> "交通/打车"
        else -> CategoryCatalog.normalizeLegacy(direction, raw)
    }
    return path.takeIf { it in validPaths }
}

fun decide(input: DecisionInput): CategoryDecision = with(input) {
    fun preference(candidate: MerchantPreference?) = candidate?.takeIf {
        it.direction == direction && it.merchantKey == merchantKey
    }?.let { validPath(it.path) }

    if (!merchantKey.isNullOrBlank()) {
        preference(manual)?.let { return CategoryDecision(it, ChoiceSource.USER, true) }
        preference(brand)?.let { return CategoryDecision(it, ChoiceSource.BRAND, true) }
        // 旧档案没有可验证的确认序号，只作为旧建议使用。
        validPath(legacyMemory)?.let { return CategoryDecision(it, ChoiceSource.HISTORY, false) }
        val counts = mutableMapOf<String, Int>()
        for ((raw, count) in history) {
            val path = validPath(raw) ?: continue
            if (count > 0) counts[path] = counts.getOrDefault(path, 0) + count
        }
        val top = counts.maxByOrNull { it.value }
        if (top != null && top.value >= counts.values.sum() * 0.6) {
            return CategoryDecision(top.key, ChoiceSource.HISTORY, false)
        }
    }
    val fallback = if (direction == Direction.INCOME) "其他收益" else "其他支出"
    validPath(ai)?.takeUnless { it == fallback }?.let { return CategoryDecision(it, ChoiceSource.AI, false) }
    validPath(local)?.takeUnless { it == fallback }?.let { return CategoryDecision(it, ChoiceSource.LOCAL, false) }
    if (direction == Direction.EXPENSE) {
        validPath(channelDefault)?.takeIf { '/' !in it || it in CategoryCatalog.topLevelNames(direction) }?.let {
            return CategoryDecision(it, ChoiceSource.CHANNEL, false)
        }
    }
    CategoryDecision(fallback, ChoiceSource.FALLBACK, false)
}
