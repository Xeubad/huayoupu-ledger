package net.ankio.ledger.data

import net.ankio.ledger.core.Direction
import org.json.JSONObject

internal data class StatisticsReadQuery(
    val from: String,
    val through: String,
    val reimbursement: String,
    val direction: String,
    val drill: Drill?,
    val cursor: Cursor?,
    val expectedRevision: String,
) {
    data class Cursor(val occurredAt: Long, val id: Long)

    data class Drill(val type: String, val key: String) {
        init {
            require(key.length <= 8192)
            require(when (type) {
                "categoryTree", "categoryExact" -> true
                "merchant", "account" -> key.isNotEmpty()
                "hour" -> key in (0..23).map(Int::toString)
                "weekday" -> key in (1..7).map(Int::toString)
                "amountBand" -> StatisticsAmountBand.entries.any { it.key == key }
                else -> false
            })
        }
    }

    fun readVersioned(currentRevision: () -> String, read: () -> JSONObject): JSONObject {
        val revision = currentRevision()
        if (expectedRevision != revision) return reset()
        val page = read()
        if (currentRevision() != revision) return reset()
        return page.put("ok", true).put("revision", revision)
    }

    private fun reset() = JSONObject().put("ok", true).put("reset", true)

    companion object {
        private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L

        fun parse(input: JSONObject): StatisticsReadQuery {
            val direction = input.strictString("direction")
            require(direction.isEmpty() || Direction.entries.any { it.name == direction })
            val reimbursement = input.strictString("reimbursement")
            require(reimbursement in listOf("", "required", "notRequired"))
            val revision = input.strictString("expectedRevision")
            require(revision.length in 1..32)
            val drill = if (input.isNull("drill")) null else input.getJSONObject("drill").let {
                Drill(it.strictString("type"), it.strictString("key"))
            }
            val cursor = if (input.isNull("cursor")) null else input.getJSONObject("cursor").let {
                Cursor(it.strictInteger("occurredAt", -MAX_SAFE_INTEGER, MAX_SAFE_INTEGER),
                    it.strictInteger("id", 1, MAX_SAFE_INTEGER))
            }
            return StatisticsReadQuery(input.strictString("from"), input.strictString("through"),
                reimbursement, direction, drill, cursor, revision)
        }

        private fun JSONObject.strictString(key: String) = get(key) as? String
            ?: throw IllegalArgumentException("字段格式无效：$key")

        private fun JSONObject.strictInteger(key: String, min: Long, max: Long): Long {
            val value = get(key)
            require(value is Int || value is Long) { "字段必须是整数：$key" }
            return (value as Number).toLong().also { require(it in min..max) }
        }
    }
}

internal enum class StatisticsAmountBand(val key: String, val label: String, val upperExclusive: Long?) {
    NEGATIVE("negative", "负净额", 0),
    ZERO("zero", "0 元", 1),
    UNDER_TEN("under10", "大于 0 至不足 10 元", 1_000),
    UNDER_HUNDRED("10to100", "10 至不足 100 元", 10_000),
    UNDER_FIVE_HUNDRED("100to500", "100 至不足 500 元", 50_000),
    UNDER_THOUSAND("500to1000", "500 至不足 1000 元", 100_000),
    REST("atLeast1000", "1000 元及以上", null);

    companion object {
        fun keySql(amountSql: String) = entries.joinToString(" ", prefix = "CASE ", postfix = " END") {
            if (it.upperExclusive == null) "ELSE '${it.key}'" else "WHEN $amountSql<${it.upperExclusive} THEN '${it.key}'"
        }
    }
}
