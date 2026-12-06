package net.ankio.ledger.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.ankio.ledger.core.Direction
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.file.Files
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class KapiXlsxImportTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test fun mapsFieldsAndReportsSkippedRowsWithoutChangingExistingAccounts() {
        val document = read(KapiXlsxFixture.make(extraRows = true))
        assertEquals("咔皮记账 Excel", document.format)
        assertEquals(10, document.totalRows)
        assertEquals(1, document.skippedTransfers)
        assertEquals(listOf(4, 5, 6, 7, 8, 9), document.errors.map { it.row })
        assertTrue(document.errors.any { "公式" in it.message })
        val first = document.records.first()
        assertEquals(1234L, first.bill.amountCents)
        assertEquals(Direction.EXPENSE, first.bill.direction)
        assertEquals(Direction.INCOME, document.records.last().bill.direction)
        assertEquals("交通/地铁", first.bill.category)
        assertEquals("合成 & 样例；原账户：虚构账户；原账本：虚构账本；原标签：样例", first.note)
        assertNull(first.accountUid)
        assertNotEquals(first.uid, document.records[1].uid)
        val moved = read(KapiXlsxFixture.make(extraRows = true, target = "worksheets/sheet2.xml"))
        assertEquals(document.records.map { it.uid }, moved.records.map { it.uid })

        val name = "kapi-test-${UUID.randomUUID()}.db"
        try {
            LedgerStore(context, name).use { store ->
                val preview = LedgerCsvImport.preview(store, document)
                assertEquals(3, preview.ready)
                assertEquals(preview.total, preview.ready + preview.duplicates + preview.errors.size + preview.skippedTransfers)
                assertTrue(store.all().isEmpty())
                assertEquals(LedgerCsvImport.Result(3, 0, 7), LedgerCsvImport.apply(store, document))
                assertEquals(LedgerCsvImport.Result(0, 3, 7), LedgerCsvImport.apply(store, moved))
                assertEquals(3, store.all().size)
                assertTrue(store.accounts().isEmpty())
                assertTrue(AccountTransfers(store).list().isEmpty())
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun rejectsIncompleteOrUnsupportedWorkbookAndCleansTemporaryFiles() {
        val valid = KapiXlsxFixture.make()
        val dir = Files.createTempDirectory(context.cacheDir.toPath(), "kapi-fixture-").toFile()
        try {
            val invalidFiles = listOf(
                valid.copyOf(valid.size - 22),
                KapiXlsxFixture.make(workbookPrefix = "<!DOCTYPE workbook>"),
                KapiXlsxFixture.make(target = "file:///sample.xml", targetMode = "TargetMode=\"External\""),
                valid.copyOf(LedgerCsvImport.MAX_BYTES + 1),
                KapiXlsxFixture.make(extraPart = " ".repeat(16 * 1024 * 1024)),
            )
            invalidFiles.forEach { bytes ->
                assertThrows(IllegalArgumentException::class.java) { LedgerCsvImport.readFile(bytes.inputStream(), dir) }
                assertEquals(0, dir.listFiles()?.size)
            }
        } finally {
            dir.delete()
        }
    }

    private fun read(bytes: ByteArray) = LedgerCsvImport.readFile(bytes.inputStream(), context.cacheDir)
}
