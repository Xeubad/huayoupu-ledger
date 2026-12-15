package net.ankio.ledger.data

internal object StatisticsDimensions {
    data class Dimension(val field: String, val type: String, val keySql: String, val labelSql: String, val join: String = "")

    // SQLite 的整数除法向零舍入，负时间戳也必须按实际秒归入本地日期。
    private const val LOCAL_TIMESTAMP = "(r.occurred_at/1000 - (r.occurred_at%1000<0)), 'unixepoch','localtime'"
    const val DAY_SQL = "strftime('%Y-%m-%d',$LOCAL_TIMESTAMP)"
    private const val HOUR = "CAST(strftime('%H',$LOCAL_TIMESTAMP) AS INTEGER)"
    private const val WEEKDAY = "((CAST(strftime('%w',$LOCAL_TIMESTAMP) AS INTEGER)+6)%7+1)"
    private const val WHITESPACE = "char(9,10,11,12,13,28,29,30,31,32,133,160,5760,8192,8193,8194,8195,8196,8197,8198,8199,8200,8201,8202,8232,8233,8239,8287,12288)"
    private const val MERCHANT_TEXT = "trim(r.merchant,$WHITESPACE)"
    private const val MERCHANT_KEY = "CASE WHEN $MERCHANT_TEXT='' THEN 'unfilled' " +
        "WHEN NULLIF(trim(o.merchantKey),'') IS NOT NULL THEN 'merchant:'||o.merchantKey ELSE 'text:'||$MERCHANT_TEXT END"

    fun all(amountSql: String): List<Dimension> {
        val amountBand = StatisticsAmountBand.keySql(amountSql)
        return listOf(
            Dimension("merchants", "merchant", MERCHANT_KEY,
                "COALESCE(NULLIF($MERCHANT_TEXT,''),'未填写商家')", " LEFT JOIN record_origin o ON o.recordUid=r.uid"),
            Dimension("accounts", "account", "COALESCE('account:'||ac.uid,'unknown')",
                "COALESCE(ac.name,'未知账户')", " LEFT JOIN accounts ac ON ac.uid=r.account_uid"),
            Dimension("hours", "hour", "CAST($HOUR AS TEXT)", "strftime('%H:00',$LOCAL_TIMESTAMP)"),
            Dimension("weekdays", "weekday", "CAST($WEEKDAY AS TEXT)",
                "'周'||substr('一二三四五六日',$WEEKDAY,1)"),
            Dimension("amountBands", "amountBand", amountBand,
                StatisticsAmountBand.entries.joinToString(" ", prefix = "CASE $amountBand ", postfix = " END") {
                    "WHEN '${it.key}' THEN '${it.label}'"
                }),
        )
    }
}
