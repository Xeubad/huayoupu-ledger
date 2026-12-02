package net.ankio.ledger.data

import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException

data class LedgerCsvDateRange(val from: LocalDate, val through: LocalDate) {
    init {
        require(from <= through) { "开始日期不能晚于结束日期" }
    }

    // 结束日包含整天，按当地日历取次日零点以兼容夏令时。
    fun epochMillis(zone: ZoneId): Pair<Long, Long> =
        from.atStartOfDay(zone).toInstant().toEpochMilli() to
            through.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

    companion object {
        fun parse(from: String, through: String): LedgerCsvDateRange = try {
            LedgerCsvDateRange(LocalDate.parse(from), LocalDate.parse(through))
        } catch (error: DateTimeParseException) {
            throw IllegalArgumentException("请选择有效的开始和结束日期", error)
        }
    }
}
