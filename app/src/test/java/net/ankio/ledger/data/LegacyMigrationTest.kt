package net.ankio.ledger.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LegacyMigrationTest {
    @get:Rule val cache = TemporaryFolder()
    private val uid = "00000000-0000-4000-8000-000000000001"
    private fun record() = JSONObject("""{
        "uid":"$uid", "source":"MANUAL", "origin":"manual", "text":"", "receivedAt":123,
        "amount":125, "direction":"EXPENSE", "merchant":"测试", "category":"餐饮", "occurredAt":123,
        "reliable":true, "timeExplicit":true, "state":"POSTED", "reason":"", "note":""
    }""")
    private fun ledger() = JSONObject("""{"format":"simple-ledger","version":1,"channels":{"ocr":true}}""")
        .put("records", JSONArray().put(record()))

    private fun zip(ledger: JSONObject): ByteArray {
        val manifest = JSONObject().put("format", "simple-ledger-archive").put("version", 1)
            .put("ledger", ledger).put("merchantIcons", JSONObject())
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use {
            it.putNextEntry(ZipEntry("manifest.json"))
            it.write(manifest.toString().toByteArray())
            it.closeEntry()
        }
        return output.toByteArray()
    }

    private fun migration(bytes: ByteArray) = LedgerArchive.readMigration(bytes.inputStream(), cache.root)

    private fun oldReview(reason: String): JSONObject {
        val review = record().put("state", "REVIEW").put("reason", reason)
            .put("source", "OCR").put("origin", "com.tencent.mm").put("accountEffect", 0)
            .put("tags", JSONArray()).put("requiresReimbursement", false).put("identities", JSONArray())
        return ledger().put("version", 9).put("records", JSONArray().put(review))
            .put("accounts", JSONArray()).put("transfers", JSONArray()).put("channelDefaultAccounts", JSONObject())
            .put("customCategories", JSONObject("""{"expense":[],"income":[]}"""))
            .put("histories", JSONObject()).put("reimbursement", JSONObject("""{"version":1,"expenses":[],
                "claims":[],"items":[],"attachments":[],"links":[],"repayments":[]}"""))
    }

    @Test fun migratedDuplicateMustKeepConfirmationWithoutReusingAnId() {
        for (reason in listOf("疑似与已有账单重复，请核对后保存", "疑似为已退款账单的原付款页面，请核对后保存",
            "手动选图，请核对后确认。疑似与已有账单重复，请核对后保存")) {
            migration(zip(oldReview(reason))).use {
                val review = it.backup.records.single()
                assertNull(review.duplicateId)
                assertEquals(reason, review.reason)
                assertTrue(review.requiresDuplicateConfirmation)
                assertFalse(review.copy(reason = "疑似与已有账单重复").requiresDuplicateConfirmation)
                assertThrows(LegacyMigration.Mismatch::class.java) {
                    LegacyMigration.reconcile(it.backup, listOf(review.copy(reason = "")), emptyList(), emptyList())
                }
            }
        }
    }

    @Test fun pendingRefundCannotLoseItsSummaryBeforeConfirmation() {
        val input = oldReview("待核对退款")
        val bill = input.getJSONArray("records").getJSONObject(0)
        val refund = JSONObject("""{"provider":"wechat","originalAmountCents":150,"refundedCents":25,
            "mode":"single","refundId":"R1"}""")
        bill.put("refund", refund)
        val entry = JSONObject("""{"sequence":1,"at":123,"kind":"refund_pending","amountCents":125,
            "refundedCents":25,"rawText":"","refundMode":"single","refundId":"R1","refundAmountCents":25}""")
        input.getJSONObject("histories").put(uid, JSONArray().put(entry))
        migration(zip(input)).use { assertEquals(refund.getString("refundId"), it.backup.records.single().bill.refund?.refundId) }
        fun rejected() {
            val bytes = zip(input)
            assertThrows(IllegalArgumentException::class.java) { migration(bytes).close() }
            assertThrows(IllegalArgumentException::class.java) { LedgerArchive.read(bytes.inputStream(), cache.root).close() }
        }
        bill.remove("refund")
        rejected()
        bill.put("refund", refund)
        for ((key, value) in mapOf("amountCents" to 124, "refundedCents" to 26, "refundMode" to "cumulative",
            "refundId" to "R2", "refundAmountCents" to 24)) {
            val original = entry.get(key)
            entry.put(key, value)
            rejected()
            entry.put(key, original)
        }
        bill.put("state", "POSTED")
        rejected()
        bill.put("state", "REVIEW").put("refund", "损坏")
        input.getJSONObject("histories").remove(uid)
        rejected()
    }

    @Test fun identicalRecordsImportOnce() {
        val input = ledger()
        input.getJSONArray("records").put(record())
        val bytes = zip(input)
        migration(bytes).use {
            assertEquals(1, it.recordCount)
            assertEquals(1, it.migration?.duplicates)
        }
        assertThrows(IllegalArgumentException::class.java) { LedgerArchive.read(bytes.inputStream(), cache.root).close() }
    }

    @Test fun conflictingUuidIsRejected() {
        val input = ledger()
        input.getJSONArray("records").put(record().put("note", "冲突"))
        assertThrows(IllegalArgumentException::class.java) { migration(zip(input)).close() }
    }

    @Test fun migrationRequiresZip() {
        assertThrows(IllegalArgumentException::class.java) { migration(ledger().toString().toByteArray()).close() }
    }

    @Test fun olderVersionCannotHideAccountReferences() {
        val withAccount = ledger()
        withAccount.getJSONArray("records").getJSONObject(0).put("accountUid", uid)
        for (invalid in listOf(withAccount, ledger().put("defaultAccountUid", uid),
            ledger().put("channelDefaultAccounts", JSONObject().put("wechat", uid)),
            ledger().put("transfers", JSONArray().put(JSONObject().put("fromUid", uid))))) {
            val bytes = zip(invalid)
            assertThrows(IllegalArgumentException::class.java) { migration(bytes).close() }
            LedgerArchive.read(bytes.inputStream(), cache.root).use { assertEquals(1, it.recordCount) }
        }
    }

    @Test fun missingSectionsDifferFromEmptySections() {
        migration(zip(ledger())).use {
            val preview = requireNotNull(it.migration)
            assertEquals(1, preview.version)
            assertTrue(preview.missing.containsAll(listOf("预算", "分类排序", "商户档案", "账户余额")))
        }
        migration(zip(ledger().put("merchantProfiles", JSONArray()))).use {
            assertFalse(requireNotNull(it.migration).missing.contains("商户档案"))
        }
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    @Test fun brokenReferencesAndUnknownVersionsFailBeforeConfirmation() {
        val expense = JSONObject().put("recordUid", "00000000-0000-4000-8000-000000000002")
            .put("requestedCents", 100).put("purpose", "").put("differenceReason", "")
            .put("unitRequirements", "").put("materialsReviewed", false)
        val reimbursement = JSONObject("""{"version":1,"claims":[],"items":[],"attachments":[],"links":[],"repayments":[]}""")
            .put("expenses", JSONArray().put(expense))
        val history = JSONObject().put("sequence", 1).put("asset", "a".repeat(64))
        for (invalid in listOf(ledger().put("version", 10), ledger().put("histories", JSONArray()),
            ledger().put("histories", JSONObject().put(uid, JSONArray().put(history))),
            ledger().put("reimbursement", reimbursement))) {
            assertThrows(IllegalArgumentException::class.java) { migration(zip(invalid)).close() }
        }
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    @Test fun reconciliationChecksEachBillAndAccountEvenWhenTotalsMatch() {
        migration(zip(ledger())).use {
            val first = it.backup.records.single()
            val second = first.copy(uid = "00000000-0000-4000-8000-000000000002")
            val cash = LedgerAccount(name = "现金", amountCents = 200)
            val bank = LedgerAccount(name = "存款", amountCents = -50)
            val transfer = AccountTransfer(fromUid = cash.uid, toUid = bank.uid, amountCents = 15, occurredAt = 123)
            val expected = it.backup.copy(records = listOf(first, second), accounts = listOf(cash, bank), transfers = listOf(transfer))
            fun check(actual: ValidatedBackup) = LegacyMigration.reconcile(expected, actual.records, actual.accounts, actual.transfers)
            check(expected.copy(records = listOf(second, first)))
            for (incorrect in listOf(expected.copy(records = listOf(first)),
                expected.copy(records = listOf(first.copy(bill = first.bill.copy(amountCents = 124)),
                    second.copy(bill = second.bill.copy(amountCents = 126)))),
                expected.copy(accounts = listOf(cash.copy(amountCents = 199), bank.copy(amountCents = -49))),
                expected.copy(transfers = listOf(transfer.copy(amountCents = 16))))) {
                assertThrows(IllegalStateException::class.java) { check(incorrect) }
            }
        }
    }
}
