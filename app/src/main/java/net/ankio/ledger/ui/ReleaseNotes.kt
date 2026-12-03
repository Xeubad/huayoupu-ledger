package net.ankio.ledger.ui

/**
 * 更新日志的两处来源共用这一套清洗规则：联网清单里的 notes，
 * 以及构建时内置到 BuildConfig 的当前版本日志。
 */
internal object ReleaseNotes {
    const val MAX_ITEMS = 6
    const val MAX_LENGTH = 120
    // 构建时用不可见分隔符拼接，避免正文里的标点与分隔符冲突。
    private const val SEPARATOR = '\u001F'

    fun parse(raw: String?): List<String> = sanitize(raw.orEmpty().split(SEPARATOR))

    // 超长或格式异常的清单不应该挡住更新，这里只丢条目、不抛错。
    fun sanitize(items: Iterable<String>): List<String> = items.asSequence()
        .map { it.replace('\n', ' ').replace('\r', ' ').trim() }
        .filter { it.isNotEmpty() }
        .take(MAX_ITEMS)
        .map { if (it.length > MAX_LENGTH) it.take(MAX_LENGTH) else it }
        .toList()
}
