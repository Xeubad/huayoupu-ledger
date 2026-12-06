package net.ankio.ledger.data

import android.util.Xml
import net.ankio.ledger.core.Capture
import net.ankio.ledger.core.Money
import net.ankio.ledger.core.ParsedBill
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.core.Source
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipFile

internal object KapiXlsxImport {
    const val FORMAT = "咔皮记账 Excel"
    const val MIME = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    private const val SHEET_NS = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
    private const val OFFICE_REL_NS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    private const val PACKAGE_REL_NS = "http://schemas.openxmlformats.org/package/2006/relationships"
    private const val MAX_PART = 16 * 1024 * 1024
    private const val MAX_EXPANDED = 32 * 1024 * 1024
    private const val MAX_ROWS = 50_000
    private const val MAX_COLUMNS = 64
    private const val MAX_CELL = 32_768
    private val sheetPath = Regex("xl/worksheets/[^/]+\\.xml")
    private val cellRef = Regex("([A-Z]{1,2})([1-9][0-9]{0,6})")
    private val billsHeader = listOf("日期", "时间", "类型", "金额", "一级分类", "二级分类", "标签", "账户", "计入收支", "计入预算", "所属账本", "备注", "分摊明细")
    private val transfersHeader = listOf("日期", "时间", "类型", "金额", "转入账户", "转出账户", "备注")

    fun read(input: InputStream, cacheDir: File): LedgerCsvImport.Document {
        val temporary = File.createTempFile("ledger-import-", ".xlsx", cacheDir)
        try {
            temporary.outputStream().use { output ->
                val buffer = ByteArray(8192)
                var size = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count == -1) break
                    size += count
                    require(size <= LedgerCsvImport.MAX_BYTES) { "Excel 超过 8 MB，请分批导入" }
                    output.write(buffer, 0, count)
                }
            }
            // 中央目录缺失时拒绝整份文件，避免只读到一部分账单也开放确认。
            return ZipFile(temporary).use { parse(Workbook(it)) }
        } catch (error: IOException) {
            throw IllegalArgumentException("无法读取 Excel，文件可能已损坏", error)
        } catch (error: XmlPullParserException) {
            throw IllegalArgumentException("Excel 工作表格式无效或已损坏", error)
        } finally {
            temporary.delete()
        }
    }

    private class Workbook(private val zip: ZipFile) {
        private var expanded = 0L

        init {
            require(zip.size() <= 128) { "Excel 文件项过多" }
            val names = mutableSetOf<String>()
            for (entry in zip.entries()) {
                require(names.add(entry.name)) { "Excel 包含重复文件项" }
            }
            require("[Content_Types].xml" in names) { "请选择咔皮记账导出的 Excel 文件" }
        }

        fun xml(path: String, limit: Int = MAX_PART, block: XmlPullParser.() -> Unit) {
            val entry = requireNotNull(zip.getEntry(path)) { "Excel 缺少必要的工作簿文件" }
            require(!entry.isDirectory && entry.size in 0..limit.toLong()) { "Excel 解压内容超过容量限制" }
            val bytes = ByteArrayOutputStream()
            val crc = CRC32()
            zip.getInputStream(entry).use { stream ->
                val buffer = ByteArray(8192)
                while (true) {
                    val count = stream.read(buffer)
                    if (count == -1) break
                    expanded += count
                    require(bytes.size() + count <= limit && expanded <= MAX_EXPANDED) { "Excel 解压内容超过容量限制" }
                    bytes.write(buffer, 0, count)
                    crc.update(buffer, 0, count)
                }
            }
            require(bytes.size().toLong() == entry.size && crc.value == entry.crc) { "Excel 文件已损坏" }
            // Android 的解析器默认会处理文档类型声明，外部账单只能读取字面值。
            val parser = Xml.newPullParser().apply {
                setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
                setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
                setInput(bytes.toByteArray().inputStream(), null)
            }
            parser.block()
            while (parser.eventType != XmlPullParser.END_DOCUMENT) parser.advance()
        }
    }

    private data class Relation(val type: String, val target: String, val mode: String?)

    private fun parse(workbook: Workbook): LedgerCsvImport.Document {
        val sheets = mutableMapOf<String, String>()
        workbook.xml("xl/workbook.xml", 256 * 1024) {
            root(SHEET_NS, "workbook")
            children { if (isTag(SHEET_NS, "sheets")) {
                children { if (isTag(SHEET_NS, "sheet")) {
                    val name = attribute("name")
                    val id = getAttributeValue(OFFICE_REL_NS, "id")
                    require(!name.isNullOrEmpty() && !id.isNullOrEmpty() && sheets.put(name, id) == null) { "Excel 工作表定义无效" }
                } }
            } }
        }
        val relations = mutableMapOf<String, Relation>()
        workbook.xml("xl/_rels/workbook.xml.rels", 256 * 1024) {
            root(PACKAGE_REL_NS, "Relationships")
            children { if (isTag(PACKAGE_REL_NS, "Relationship")) {
                val id = attribute("Id")
                val type = attribute("Type")
                val target = attribute("Target")
                require(!id.isNullOrEmpty() && !type.isNullOrEmpty() && !target.isNullOrEmpty() &&
                    relations.put(id, Relation(type, target, attribute("TargetMode"))) == null) { "Excel 工作簿关系无效" }
            } }
        }
        fun sheet(name: String): String {
            val relation = requireNotNull(relations[sheets[name]]) { "咔皮 Excel 缺少「$name」工作表" }
            val path = relation.internalPath()
            require(relation.type == "$OFFICE_REL_NS/worksheet" && sheetPath.matches(path)) { "Excel 工作表路径无效" }
            return path
        }
        val bills = sheet("收支账单")
        val transfers = if ("内部转账" in sheets) sheet("内部转账") else null
        require(bills != transfers) { "Excel 工作表路径重复" }
        val strings = mutableListOf<String>()
        val tables = relations.values.filter { it.type == "$OFFICE_REL_NS/sharedStrings" }
        require(tables.size <= 1) { "Excel 共享文本表重复" }
        tables.singleOrNull()?.let { relation ->
            val path = relation.internalPath()
            require(path == "xl/sharedStrings.xml") { "Excel 共享文本路径无效" }
            workbook.xml(path) {
                root(SHEET_NS, "sst")
                children { if (isTag(SHEET_NS, "si")) {
                    require(strings.size < 250_000) { "Excel 共享文本过多" }
                    strings += richText()
                } }
            }
        }

        val records = mutableListOf<LedgerRecord>()
        val errors = mutableListOf<LedgerCsvImport.RowError>()
        val occurrences = mutableMapOf<String, Int>()
        val billCount = workbook.rows(bills, billsHeader, strings, MAX_ROWS) { row, fields, error ->
            try {
                require(error == null) { error.orEmpty() }
                records += record(fields, occurrences)
            } catch (invalid: IllegalArgumentException) {
                errors += LedgerCsvImport.RowError(row, invalid.message ?: "字段无效")
            }
        }
        val skipped = transfers?.let { workbook.rows(it, transfersHeader, strings, MAX_ROWS - billCount) { _, _, _ -> } } ?: 0
        return LedgerCsvImport.Document(FORMAT, records, errors, billCount + skipped, skipped)
    }

    private fun Relation.internalPath(): String {
        require(mode == null || mode == "Internal") { "Excel 不支持外部链接" }
        // 咔皮使用包内绝对路径；Excel 另存时也可能改为相对工作簿路径。
        return if (target.startsWith('/')) target.removePrefix("/") else "xl/$target"
    }

    private fun Workbook.rows(
        path: String, columns: List<String>, strings: List<String>, limit: Int,
        onRow: (Int, Map<String, String>, String?) -> Unit,
    ): Int {
        var header: Map<Int, String>? = null
        var count = 0
        var lastRow = 0
        var foundData = false
        xml(path) {
            root(SHEET_NS, "worksheet")
            children { if (isTag(SHEET_NS, "sheetData")) {
                require(!foundData) { "Excel 工作表包含重复数据区" }
                foundData = true
                children { if (isTag(SHEET_NS, "row")) {
                    val row = attribute("r")?.toIntOrNull() ?: 0
                    require(row > lastRow && row <= 1_048_576) { "Excel 行号无效" }
                    lastRow = row
                    val values = mutableMapOf<Int, String>()
                    var error: String? = null
                    var cells = 0
                    children { if (isTag(SHEET_NS, "c")) {
                        require(++cells <= MAX_COLUMNS) { "Excel 列数过多" }
                        try {
                            val col = column(attribute("r"), row)
                            val value = cellValue(strings)
                            require(values.putIfAbsent(col, value) == null) { "单元格坐标重复" }
                        } catch (invalid: IllegalArgumentException) {
                            error = error ?: invalid.message ?: "单元格格式无效"
                        }
                    } }
                    if (error != null || values.values.any { it.isNotBlank() }) {
                        val known = header
                        if (known == null) {
                            val names = values.filterValues { it.isNotBlank() }
                            require(error == null && names.size == columns.size && names.values.toSet() == columns.toSet()) { "咔皮 Excel 工作表表头不匹配" }
                            header = names
                        } else {
                            require(++count <= limit) { "最多导入 50000 笔，请分批导入" }
                            if (values.any { (col, value) -> col !in known && value.isNotBlank() }) error = error ?: "含未识别的列"
                            onRow(row, known.entries.associate { (col, name) -> name to values[col].orEmpty() }, error)
                        }
                    }
                } }
            } }
        }
        require(header != null) { "咔皮 Excel 工作表缺少表头" }
        return count
    }

    private fun column(reference: String?, row: Int): Int {
        val match = reference?.let(cellRef::matchEntire)
        require(match != null && match.groupValues[2].toInt() == row) { "单元格坐标无效" }
        val column = match.groupValues[1].fold(0) { value, letter -> value * 26 + (letter - 'A' + 1) }
        require(column <= MAX_COLUMNS) { "单元格列超出范围" }
        return column
    }

    private fun XmlPullParser.cellValue(strings: List<String>): String {
        val type = attribute("t")
        var value: String? = null
        var formula = false
        children {
            when {
                isTag(SHEET_NS, "f") -> formula = true
                isTag(SHEET_NS, "v") && type != "inlineStr" -> {
                    require(value == null) { "单元格有多个值" }
                    value = literal()
                }
                isTag(SHEET_NS, "is") && type == "inlineStr" -> {
                    require(value == null) { "单元格有多个值" }
                    value = richText()
                }
            }
        }
        require(!formula) { "不导入含公式的账单" }
        return when (type) {
            null, "n", "inlineStr", "str" -> value.orEmpty()
            "s" -> requireNotNull(value?.toIntOrNull()?.let(strings::getOrNull)) { "共享文本引用无效" }
            else -> throw IllegalArgumentException("单元格类型不支持")
        }
    }

    private fun record(fields: Map<String, String>, occurrences: MutableMap<String, Int>): LedgerRecord {
        require(fields.values.all { it.length <= 1024 }) { "字段过长" }
        require(fields["计入收支"] == "是") { "不计收支或标记无效，暂不导入" }
        require(fields["计入预算"] == "是") { "不计预算或标记无效，暂不导入" }
        require(fields.getValue("分摊明细").isBlank()) { "有分摊明细，暂不导入" }
        val direction = LedgerCsvImport.direction(fields.getValue("类型"))
        val amount = LedgerCsvImport.money(fields.getValue("金额"), zero = true)
        require(amount > 0) { "零金额账单暂不支持" }
        val at = LedgerCsvImport.date("${fields.getValue("日期")} ${fields.getValue("时间")}")
        val category = listOf(fields.getValue("一级分类"), fields.getValue("二级分类"))
            .filter(String::isNotBlank).joinToString("/").ifBlank { "其他" }
        require(category.length <= 1024) { "分类过长" }
        val note = buildList {
            fields.getValue("备注").takeIf(String::isNotBlank)?.let(::add)
            for ((key, label) in listOf("账户" to "原账户", "所属账本" to "原账本", "标签" to "原标签")) {
                fields.getValue(key).takeIf(String::isNotBlank)?.let { add("$label：$it") }
            }
        }.joinToString("；")
        require(note.length <= 500) { "备注及来源信息合计超过 500 字" }

        // 咔皮没有交易号。相同行加出现序号，既保留同一文件中的多笔同款交易，也能稳定去重。
        val signature = billsHeader.joinToString("") { key ->
            val value = if (key == "金额") Money.format(amount) else fields.getValue(key)
            "${value.length}:$value"
        }
        val occurrence = occurrences.getOrDefault(signature, 0)
        occurrences[signature] = occurrence + 1
        val uid = UUID.nameUUIDFromBytes("kapi-xlsx\u0000$signature\u0000$occurrence".toByteArray(Charsets.UTF_8)).toString()
        return LedgerRecord(uid = uid, capture = Capture(Source.MANUAL, "xlsx:kapibill", "", at),
            bill = ParsedBill(amount, direction, "导入账单", category, at, null, true, "", true),
            state = RecordState.POSTED, note = note)
    }

    private fun XmlPullParser.attribute(name: String): String? = getAttributeValue(null, name)
    private fun XmlPullParser.isTag(ns: String, tag: String): Boolean = namespace == ns && name == tag

    private fun XmlPullParser.advance(): Int = nextToken().also { event ->
        if (event == XmlPullParser.DOCDECL || depth > 32) throw XmlPullParserException("XML 结构不受支持")
    }

    private fun XmlPullParser.root(ns: String, tag: String) {
        while (eventType != XmlPullParser.START_TAG && eventType != XmlPullParser.END_DOCUMENT) advance()
        require(eventType == XmlPullParser.START_TAG && isTag(ns, tag)) { "Excel 工作簿结构无效" }
    }

    // 异常单元格可能在消费完标签前退出，继续按深度推进可保留后续行及其原始行号。
    private fun XmlPullParser.children(block: XmlPullParser.() -> Unit) {
        val parent = depth
        while (true) {
            when (advance()) {
                XmlPullParser.START_TAG -> if (depth == parent + 1) block()
                XmlPullParser.END_TAG -> if (depth == parent) return
                XmlPullParser.END_DOCUMENT -> throw XmlPullParserException("XML 提前结束")
            }
        }
    }

    private fun XmlPullParser.literal(): String {
        val value = StringBuilder()
        val parent = depth
        while (true) {
            when (advance()) {
                XmlPullParser.TEXT, XmlPullParser.CDSECT, XmlPullParser.ENTITY_REF, XmlPullParser.IGNORABLE_WHITESPACE -> {
                    val part = text ?: throw XmlPullParserException("XML 文本引用无效")
                    require(value.length + part.length <= MAX_CELL) { "单元格文本过长" }
                    value.append(part)
                }
                XmlPullParser.END_TAG -> if (depth == parent) return value.toString()
                XmlPullParser.START_TAG -> throw IllegalArgumentException("单元格文本结构无效")
                XmlPullParser.END_DOCUMENT -> throw XmlPullParserException("XML 提前结束")
            }
        }
    }

    private fun XmlPullParser.richText(): String {
        val value = StringBuilder()
        fun appendLiteral() {
            value.append(literal())
            require(value.length <= MAX_CELL) { "单元格文本过长" }
        }
        children {
            if (isTag(SHEET_NS, "t")) appendLiteral()
            else if (isTag(SHEET_NS, "r")) children { if (isTag(SHEET_NS, "t")) appendLiteral() }
        }
        return value.toString()
    }
}
