package net.ankio.ledger.data

import net.ankio.ledger.core.Capture
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.ParsedBill
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.core.RefundInfo
import net.ankio.ledger.core.Source
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MigrationLegacyScreenshotTest {
    private val name = "synthetic.db"
    private val sha = "a".repeat(64)
    private val at = 1_700_000_000_000L

    private fun record(id: Long, refunded: Long = 0): LedgerRecord {
        val refund = if (refunded > 0) RefundInfo("wechat", 1000L, refunded) else null
        return LedgerRecord(
            id = id,
            capture = Capture(Source.OCR, "com.tencent.mm", "合成截图 $id", at + id),
            bill = ParsedBill(1000L - refunded, Direction.EXPENSE, "合成商户", "购物", at,
                "synthetic-$id", true, "", true, refund),
            state = RecordState.POSTED
        )
    }

    @Test fun legacyPaymentAndRefundsShareOneAssetAndKeepTheirOwnHistory() {
        val records = listOf(record(1), record(2, 300), record(3, 1000))
        val refs = records.associate { "ledger:$name:${it.id}" to sha }
        val images = mutableListOf<String>()
        val histories = migrationHistories(name, records.associateBy { it.id }, refs, emptyList()) { images.add(it) }
        assertEquals(listOf(sha), images)
        val ledger = MigrationFixtures.source("candidate10")
        val encoded = MigrationRecordCodec.encode(records)
        for (i in records.indices) ledger.getJSONArray("records").put(encoded.getJSONObject(i))
        for (record in records) ledger.getJSONObject("histories").put(record.uid, histories.getJSONArray(record.uid))
        val restored = ArchiveManifest.decode(ledger).first
        val kinds = listOf("payment", "partial_refund", "full_refund")
        records.forEachIndexed { index, record ->
            val event = histories.rows(record.uid).single()
            val expected = RecordCaptureHistory(1, record.capture.receivedAt, kinds[index], record.bill.amountCents,
                record.bill.refund?.refundedCents ?: 0L, record.capture.text, true, "cumulative")
            assertEquals(canonicalJson(LedgerBackup.historyJson(expected).put("asset", sha)), canonicalJson(event))
            assertEquals(kinds[index], restored.histories.getValue(record.uid).single().entry.kind)
        }
    }

    @Test fun actualHistoryKeepsItsOwnTextAndSequenceOwnersWithoutAnotherPrimary() {
        val saved = record(1)
        val second = "b".repeat(64)
        val refs = mapOf("ledger:$name:1" to sha, "ledger:$name:1:history:2" to second)
        val rows = listOf("payment", "payment_supplement").mapIndexed { index, kind ->
            LedgerBackup.historyJson(RecordCaptureHistory(index + 1, at, kind, 1000L, 0, "原始 $index", true))
                .put("record_id", saved.id)
        }
        val images = mutableListOf<String>()
        val histories = migrationHistories(name, mapOf(saved.id to saved), refs, rows) { images.add(it) }
        val events = histories.rows(saved.uid)
        assertEquals(listOf("原始 0", "原始 1"), events.map { it.getString("rawText") })
        assertEquals(listOf(sha, second), images)
        assertEquals(images, events.map { it.getString("asset") })
        assertTrue(events.none { it.has("record_id") })
    }

    @Test fun noPrimaryOrInactiveRecordDoesNotCreateAnEvent() {
        val refs = mapOf("ledger:$name:2" to sha, "ledger:other.db:1" to sha)
        val rows = listOf(JSONObject().put("record_id", 2L).put("sequence", 1))
        val histories = migrationHistories(name, mapOf(1L to record(1)), refs, rows) { error("不应登记图片") }
        assertEquals(0, histories.length())
    }

    @Test(expected = java.io.FileNotFoundException::class)
    fun missingLegacyPrimaryAbortsTheSnapshot() {
        migrationHistories(name, mapOf(1L to record(1)), mapOf("ledger:$name:1" to sha), emptyList()) {
            throw java.io.FileNotFoundException(it)
        }
    }
}
