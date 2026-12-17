package net.ankio.ledger.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ReleaseNotesTest {
    @Test fun splitsBundledNotesInOrder() {
        assertEquals(listOf("第一条", "第二条"), ReleaseNotes.parse("第一条\u001F第二条"))
    }

    @Test fun blankInputProducesNoNotes() {
        assertEquals(emptyList<String>(), ReleaseNotes.parse(null))
        assertEquals(emptyList<String>(), ReleaseNotes.parse(""))
        assertEquals(emptyList<String>(), ReleaseNotes.parse("\u001F \u001F"))
    }

    @Test fun malformedEntriesAreDroppedAndLongListsCapped() {
        val notes = ReleaseNotes.sanitize(
            listOf("  第一条  ", "", "\n ", "第二条", "第三条", "第四条", "第五条", "第六条", "第七条")
        )
        assertEquals(listOf("第一条", "第二条", "第三条", "第四条", "第五条", "第六条"), notes)
    }

    @Test fun longNotesAreTruncated() {
        assertEquals(ReleaseNotes.MAX_LENGTH, ReleaseNotes.sanitize(listOf("字".repeat(300))).single().length)
    }

    @Test fun markdownSyntaxIsStripped() {
        assertEquals("加粗与代码", ReleaseNotes.clean("**加粗**与`代码`"))
        assertEquals("链接文字", ReleaseNotes.clean("[链接文字](https://example.com)"))
        assertEquals("图片说明", ReleaseNotes.clean("![图片说明](img.png)"))
        assertEquals("斜体文本", ReleaseNotes.clean("*斜体文本*"))
        assertEquals("纯文本", ReleaseNotes.clean("<b>纯</b>文本"))
    }

    @Test fun overviewSplitsBodyIntoCleanItems() {
        assertEquals(
            listOf("第一条说明", "第二条", "正文段落"),
            ReleaseNotes.overview("# 标题\n\n- **第一条**说明\n- 第二条\n\n---\n正文段落")
        )
    }

    @Test fun overviewHandlesLinksCodeAndNumberedLists() {
        assertEquals(
            listOf("链接文字与代码", "编号项"),
            ReleaseNotes.overview("- [链接文字](https://example.com)与`代码`\n1. 编号项")
        )
    }

    @Test fun overviewCapsItemsAndLength() {
        val body = (1..20).joinToString("\n") { "第${"字".repeat(300)}$it" }
        val items = ReleaseNotes.overview(body)
        assertEquals(ReleaseNotes.MAX_OVERVIEW_ITEMS, items.size)
        items.forEach { assertEquals(ReleaseNotes.MAX_OVERVIEW_LENGTH, it.length) }
    }

    @Test fun overviewOfPlainLinesKeepsEveryLine() {
        assertEquals(
            listOf("旧版数据可导入", "导入前先核对"),
            ReleaseNotes.overview("旧版数据可导入\n导入前先核对")
        )
        assertEquals(emptyList<String>(), ReleaseNotes.overview(null))
    }
}
