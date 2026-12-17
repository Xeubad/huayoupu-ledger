package net.ankio.ledger.ui

import android.webkit.JavascriptInterface
import net.ankio.ledger.data.DiscoverySource
import net.ankio.ledger.data.MigrationErrorCode
import net.ankio.ledger.data.MigrationReport
import net.ankio.ledger.data.ReceiptLookup
import org.junit.Assert.*
import org.junit.Test

class BackupBridgeContractTest {
    @Test fun exposesRequestScopedJavascriptMethods() {
        for ((name, arity) in mapOf("openBackupMigration" to 1, "discoverBackupMigration" to 1,
            "selectBackupMigrationCandidate" to 3, "openBackupRestore" to 1, "cancelBackupRequest" to 1)) {
            val method = LedgerWebBridge::class.java.getMethod(name, *Array(arity) { String::class.java })
            assertNotNull(name, method.getAnnotation(JavascriptInterface::class.java))
            assertEquals(Void.TYPE, method.returnType)
        }
    }

    @Test fun discoveryOnlySerializesOpaqueIdAndDisplayMetadata() {
        val payload = backupDiscoveryPayload("request-1", "OK", true, listOf(
            BackupDisplayRow("opaque", "合成备份.zip", 123, null, DiscoverySource.DOWNLOADS)
        ), setOf(DiscoverySource.SAF_TREE))
        assertEquals("request-1", payload.getString("requestId"))
        assertEquals("OK", payload.getString("status"))
        assertTrue(payload.getBoolean("oldAppVisible"))
        assertEquals("SAF_TREE", payload.getJSONArray("unavailableSources").getString(0))
        val row = payload.getJSONArray("rows").getJSONObject(0)
        assertEquals(setOf("id", "displayName", "size", "modifiedAt", "source"), row.keys().asSequence().toSet())
        assertEquals("opaque", row.getString("id"))
        assertTrue(row.isNull("modifiedAt"))
    }

    @Test fun staleRequestsCannotSelectOrCancelNewerWork() {
        val slots = BackupRequestSlot()
        val first = slots.begin("first")
        val second = slots.begin("second")
        assertFalse(slots.isCurrent(first))
        assertFalse(slots.cancel("first"))
        assertTrue(slots.isCurrent(second))
        assertTrue(slots.cancel("second"))
        assertFalse(slots.isCurrent(second))
        assertFalse(slots.isCurrent(slots.begin("second").also { slots.clear() }))
    }

    @Test fun candidateFailureInvalidatesOneFileOrTheEntireTreeWithinItsOwnRound() {
        val round = BackupCandidateRound(linkedMapOf(
            "tree-1" to DiscoverySource.SAF_TREE, "tree-2" to DiscoverySource.SAF_TREE,
            "tree-3" to DiscoverySource.SAF_TREE, "download" to DiscoverySource.DOWNLOADS
        )) { it }
        round.invalidate("tree-1", treeRevoked = false)
        assertEquals(listOf("tree-2", "tree-3", "download"), round.rows.keys.toList())
        round.invalidate("unknown", treeRevoked = true)
        assertEquals(3, round.rows.size)
        round.invalidate("tree-2", treeRevoked = true)
        assertEquals(setOf("download"), round.rows.keys)
        assertEquals(setOf(DiscoverySource.SAF_TREE), round.unavailableSources)
    }

    @Test fun previewOutcomesHaveExplicitCodesAndNeverExposeInternalDiagnostics() {
        val cases = listOf(
            Triple(ReceiptLookup.BadReceipt(null, "private-source"), "BAD_RECEIPT", "E_BAD_RECEIPT"),
            Triple(ReceiptLookup.Pending, "PENDING_RECEIPT", "E_PENDING_RECEIPT"),
            Triple(ReceiptLookup.Absent, "ZIP_PREVIEW", null),
            Triple(ReceiptLookup.Committed(MigrationReport.result("COMMITTED", "", batch = "a".repeat(64))),
                "HISTORICAL_COMMITTED", null),
            Triple(ReceiptLookup.Invalid, "ERROR", "E_INVALID"),
            Triple(ReceiptLookup.Unavailable, "ERROR", "E_UNAVAILABLE")
        )
        for ((receipt, status, code) in cases) {
            val outcome = backupReceiptPreviewOutcome(receipt)
            val payload = backupPreviewPayload("request", outcome.status, error = outcome.error)
            assertEquals(status, payload.getString("status"))
            assertEquals(code, payload.opt("errorCode"))
            assertEquals(if (code == null) 2 else 3, payload.length())
        }
        val payload = backupPreviewPayload("tree", "REVOKED", error = MigrationErrorCode.E_TREE_REVOKED)
        assertEquals("SAF_TREE", payload.getJSONArray("unavailableSources").getString(0))
        assertFalse(backupPreviewPayload("file", "REVOKED", error = MigrationErrorCode.E_REVOKED).has("unavailableSources"))
    }

    @Test fun receiptPreviewStatesDoNotCollapsePendingOrBadReceiptIntoOpened() {
        val states = listOf(ReceiptLookup.Absent, ReceiptLookup.Pending,
            ReceiptLookup.BadReceipt(null, "private"), ReceiptLookup.Invalid,
            ReceiptLookup.Committed(MigrationReport.result("COMMITTED", "", batch = "a".repeat(64))))
            .map { backupReceiptPreviewOutcome(it).status }
        assertEquals(listOf("ZIP_PREVIEW", "PENDING_RECEIPT", "BAD_RECEIPT", "ERROR", "HISTORICAL_COMMITTED"), states)
        assertFalse(states.contains("OPENED"))
    }
}
