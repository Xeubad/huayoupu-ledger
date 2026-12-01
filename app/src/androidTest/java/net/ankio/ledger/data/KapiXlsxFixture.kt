package net.ankio.ledger.data

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal object KapiXlsxFixture {
    private const val NS = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
    private const val REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    private val headers = listOf("日期", "时间", "类型", "金额", "一级分类", "二级分类", "标签", "账户", "计入收支", "计入预算", "所属账本", "备注", "分摊明细")

    fun make(
        extraRows: Boolean = false,
        workbookPrefix: String = "",
        target: String = "/xl/worksheets/sheet2.xml",
        targetMode: String = "",
        extraPart: String? = null,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            fun part(path: String, body: String) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(body.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            part("[Content_Types].xml", "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"/>")
            part("xl/workbook.xml", "$workbookPrefix<workbook xmlns=\"$NS\" xmlns:r=\"$REL\"><sheets><sheet name=\"内部转账\" r:id=\"r1\"/><sheet name=\"收支账单\" r:id=\"r2\"/></sheets></workbook>")
            part("xl/_rels/workbook.xml.rels", """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                <Relationship Id="r1" Type="$REL/worksheet" Target="worksheets/sheet3.xml"/>
                <Relationship Id="r2" Type="$REL/worksheet" Target="$target" $targetMode/>
                <Relationship Id="r3" Type="$REL/sharedStrings" Target="/xl/sharedStrings.xml"/>
                </Relationships>""")
            part("xl/sharedStrings.xml", "<sst xmlns=\"$NS\"><si><r><t>合成</t></r><r><t> &amp; 样例</t></r></si></sst>")
            part("xl/worksheets/sheet2.xml", buildString {
                append("<worksheet xmlns=\"$NS\"><sheetData>")
                append(row(1, headers))
                fun bill(n: Int, amount: String = "12.34", budget: String = "是", split: String = "", formula: Boolean = false, direction: String = "支出", date: String = "2026-10-02") {
                    val fields = listOf(date, "12:30:45", direction, amount, "交通", "地铁", "样例", "虚构账户", "是", budget, "虚构账本", "", split)
                    append("<row r=\"$n\">")
                    fields.forEachIndexed { i, value ->
                        val ref = "${'A' + i}$n"
                        when (i) {
                            3 -> append("<c r=\"$ref\">${if (formula) "<f>1+1</f>" else ""}<v>$value</v></c>")
                            11 -> append("<c r=\"$ref\" t=\"s\"><v>0</v></c>")
                            else -> if (value.isNotEmpty()) append(text(ref, value))
                        }
                    }
                    append("</row>")
                }
                bill(2)
                if (extraRows) {
                    bill(4, amount = "0")
                    bill(5, budget = "否")
                    bill(6, formula = true)
                    bill(7, split = "样例分摊")
                    bill(8, amount = "12.345")
                    bill(9, date = "2026-02-31")
                    bill(10)
                    bill(11, direction = "收入")
                }
                append(extraPart.orEmpty())
                append("</sheetData></worksheet>")
            })
            part("xl/worksheets/sheet3.xml", "<worksheet xmlns=\"$NS\"><sheetData>" +
                row(1, listOf("日期", "时间", "类型", "金额", "转入账户", "转出账户", "备注")) +
                row(2, listOf("2026-10-02", "12:30:45", "账户互转", "1.00", "账户甲", "账户乙", "")) +
                "</sheetData></worksheet>")
        }
        return out.toByteArray()
    }

    private fun row(number: Int, values: List<String>) = values.mapIndexed { i, value -> text("${'A' + i}$number", value) }
        .joinToString("", "<row r=\"$number\">", "</row>")

    private fun text(ref: String, value: String) = "<c r=\"$ref\" t=\"inlineStr\"><is><t>$value</t></is></c>"
}
