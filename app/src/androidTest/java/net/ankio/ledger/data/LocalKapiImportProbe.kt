package net.ankio.ledger.data

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalKapiImportProbe {
    @Test fun checkCountsWithoutWritingLedger() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.cacheDir, "local-kapi-probe.xlsx")
        val document = file.inputStream().use { LedgerCsvImport.readFile(it, context.cacheDir) }
        LedgerStore(context, "local-kapi-empty.db").use { store ->
            val preview = LedgerCsvImport.preview(store, document)
            assertEquals(1439, preview.total)
            assertEquals(1394, preview.ready)
            assertEquals(39, preview.skippedTransfers)
            assertEquals(6, preview.errors.size)
            assertEquals(0, preview.duplicates)
            assertEquals(0, store.all().size)
        }
    }
}
