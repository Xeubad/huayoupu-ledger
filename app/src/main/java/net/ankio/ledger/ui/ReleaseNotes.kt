package net.ankio.ledger.ui

/**
 * 更新日志的两处来源共用这一套清洗规则：联网清单里的 notes，
 * 以及构建时内置到 BuildConfig 的当前版本日志。
 *
 * 文本分工（2026-12-17 约定）：
 * - GitHub Release 正文是完整 markdown，给网页端看；
 * - 更新清单 releaseNotes 是手机端「更新概述」，纯文本、每行一条，签发时不带 markdown 语法。
 * 这里仍对两种来源做 markdown 清洗兜底，旧清单混入 markdown 也能显示成干净文本。
 */
internal object ReleaseNotes {
    const val MAX_ITEMS = 6
    const val MAX_LENGTH = 120

    /** 更新弹窗的「更新概述」条目上限；清单正文比关于页条目长，按行展示。 */
    const val MAX_OVERVIEW_ITEMS = 12
    const val MAX_OVERVIEW_LENGTH = 200

    // 构建时用不可见分隔符拼接，避免正文里的标点与分隔符冲突。
    private const val SEPARATOR = '\u001F'

    private val HEADING = Regex("""^\s*#{1,6}\s+""")
    private val RULE = Regex("""^\s*(?:-{3,}|\*{3,}|_{3,})\s*$""")
    private val BULLET = Regex("""^\s*(?:[-*+]|\d+[.)])\s+""")
    private val IMAGE = Regex("""!\[([^\]\n]*)]\([^)\s]*\)""")
    private val LINK = Regex("""\[([^\]\n]+)]\(([^)\s]*)\)""")
    private val CODE = Regex("""`([^`\n]+)`""")
    private val STRONG = Regex("""(\*\*|__)(.+?)\1""")
    private val EMPHASIS = Regex("""(?<![\w`*_])([*_])([^*_\n]+?)\1(?![\w`*_])""")
    private val TAG = Regex("""<[^>\n]+>""")

    fun parse(raw: String?): List<String> = sanitize(raw.orEmpty().split(SEPARATOR))

    /** 清掉 markdown 语法，只留可读文本；不抛错，异常输入原样降级。 */
    fun clean(text: String): String = text
        .replace(IMAGE, "$1")
        .replace(LINK, "$1")
        .replace(STRONG, "$2")
        .replace(CODE, "$1")
        .replace(EMPHASIS, "$2")
        .replace(TAG, "")
        .trim()

    /** 把清单正文解析成手机端「更新概述」条目：丢标题与分隔线，行首列表符转成条目。 */
    fun overview(raw: String?): List<String> {
        val items = raw.orEmpty().lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !RULE.matches(it) && !HEADING.containsMatchIn(it) }
            .map { clean(BULLET.replace(it, "")) }
            .filter { it.isNotEmpty() }
            .toList()
        return sanitize(items, MAX_OVERVIEW_ITEMS, MAX_OVERVIEW_LENGTH)
    }

    // 超长或格式异常的清单不应该挡住更新，这里只丢条目、不抛错。
    fun sanitize(
        items: Iterable<String>,
        maxItems: Int = MAX_ITEMS,
        maxLength: Int = MAX_LENGTH
    ): List<String> = items.asSequence()
        .map { clean(it.replace('\n', ' ').replace('\r', ' ')) }
        .filter { it.isNotEmpty() }
        .take(maxItems)
        .map { if (it.length > maxLength) it.take(maxLength) else it }
        .toList()
}
