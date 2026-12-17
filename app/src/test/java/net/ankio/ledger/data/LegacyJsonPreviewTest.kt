package net.ankio.ledger.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import net.ankio.ledger.ui.LeasedBackupPreview
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

class LegacyJsonPreviewTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun wizardAndRestoreLeaseEntryUseTheFirstProviderStreamForThePreviewAndDigest() {
        for (forRestore in listOf(false, true)) {
            val cache = temp.newFolder()
            val first = fixture(1).toString().toByteArray()
            var opened = 0
            var closed = 0
            var classified = 0
            val result = readSelectedBackupPreview({ read ->
                withSelectedBackupStream({
                    val bytes = if (++opened == 1) first else fixture(2).toString().toByteArray()
                    object : ByteArrayInputStream(bytes) {
                        override fun close() { closed++ }
                    }
                }, read)
            }, cache, forRestore, classifySnapshot = { snapshot ->
                classified++
                assertTrue(snapshot.isFile)
                BackupContent.LEGACY_JSON
            }) as LeasedBackupPreview.Json
            assertEquals(1, opened)
            assertEquals(1, closed)
            assertEquals(1, classified)
            assertEquals(first.migrationHash(), result.preview.source.sourceHash)
            assertEquals(forRestore, result.preview.mergeBackup != null)
            // 即使旧 JSON 可供旧合并流程使用，生产预览结果仍保持只读 JSON 类型。
            assertTrue(result is LeasedBackupPreview.Json)
            assertTrue(File(cache, "migration-input").listFiles().isNullOrEmpty())
        }
    }

    @Test fun unsupportedSnapshotIsRejectedByTheProductionLeaseEntry() {
        val bytes = "not a backup".toByteArray()
        var opened = 0
        val error = runCatching {
            readSelectedBackupPreview({ read ->
                withSelectedBackupStream({ opened++; bytes.inputStream() }, read)
            }, temp.newFolder(), false, classifySnapshot = { BackupContent.UNSUPPORTED })
        }.exceptionOrNull()
        assertEquals(1, opened)
        assertEquals(MigrationErrorCode.E_INVALID, error?.backupContentErrorCode())
    }

    @Test fun zipClassificationAndPreviewUseTheSameLeasedSnapshotForBothEntries() {
        val first = MigrationFixtures.zip("candidate10").readBytes()
        for (forRestore in listOf(false, true)) {
            val cache = temp.newFolder()
            var opened = 0
            var classified: File? = null
            val result = readSelectedBackupPreview({ read ->
                withSelectedBackupStream({
                    (if (++opened == 1) first else fixture(1).toString().toByteArray()).inputStream()
                }, read)
            }, cache, forRestore, imageCheck = { requireNotNull(javax.imageio.ImageIO.read(it.inputStream())) },
                classifySnapshot = { snapshot ->
                    assertNull(classified)
                    classified = snapshot
                    classifyBackupSnapshot(snapshot, LedgerArchive.MAX_MANIFEST_BYTES, LedgerBackup.MAX_BYTES)
                }) as LeasedBackupPreview.Zip
            result.lease.use { lease ->
                assertEquals(1, opened)
                assertEquals(classified, lease.file)
                assertTrue(lease.file.isFile)
                assertEquals(first.migrationHash(), result.source.sourceHash)
                assertEquals(result.source.sourceHash, lease.sha256)
            }
            assertTrue(File(cache, "migration-input").listFiles().isNullOrEmpty())
        }
    }

    @Test fun rejectsMissingNullOrNonIntegerSourceBalance() {
        val account = JSONObject().put("uid", "00000000-0000-0000-0000-000000000201")
            .put("name", "无来源余额").put("description", "").put("kind", "custom")
            .put("type", "ASSET").put("includedInAssets", true)
        for (amount in listOf(null, JSONObject.NULL, 12.5, "12")) {
            val source = fixture(6).put("accounts", JSONArray().put(JSONObject(account.toString()).put("amountCents", amount)))
            assertTrue("amountCents=$amount", runCatching { preview(source) }.isFailure)
        }
    }

    @Test fun onlyOrdinaryRestoreCanOfferLegacyMergeAndItCannotOfferMissingOriginals() {
        fun inspect(json: JSONObject, forRestore: Boolean): LegacyJsonPreview =
            (readSelectedBackupPreview({ read -> json.toString().byteInputStream().use(read) }, temp.newFolder(),
                forRestore, classifySnapshot = { classifyBackupSnapshot(it, LedgerArchive.MAX_MANIFEST_BYTES, LedgerBackup.MAX_BYTES) })
                as LeasedBackupPreview.Json).preview
        val valid = fixture(8)
        assertNull(inspect(valid, false).mergeBackup)
        assertNotNull(inspect(valid, true).mergeBackup)
        val reimbursement = JSONObject().put("version", 1).apply {
            listOf("expenses", "claims", "items", "repayments", "links").forEach { put(it, JSONArray()) }
            put("attachments", JSONArray().put(JSONObject().put("uid", "00000000-0000-0000-0000-000000000207")
                .put("name", "合成附件.pdf").put("mime", "application/pdf").put("kind", "explanation")
                .put("sha256", "a".repeat(64)).put("size", 32).put("invoiceNumber", "").put("issueDate", "")
                .put("buyer", "").put("taxId", "").put("amountCents", JSONObject.NULL).put("reviewed", false)))
        }
        val preview = inspect(valid.put("reimbursement", reimbursement), true)
        assertEquals(1, preview.summary().getInt("reimbursementMissingOriginalCount"))
        assertNull(preview.mergeBackup)
    }

    @Test fun productionReaderReportsDistinctContentErrors() {
        val malformed = fixture(1).put("ignored", "!BAD!").toString().split("!BAD!")
        val badUtf8 = malformed[0].toByteArray() + byteArrayOf(0xc3.toByte(), 0x28) + malformed[1].toByteArray()
        val records = JSONArray().put(JSONObject().put("uid", "00000000-0000-0000-0000-000000000102")
            .put("amount", 12).put("direction", "EXPENSE").put("state", "POSTED").put("source", "IMAGE")
            .put("origin", "share").put("text", "").put("receivedAt", 1).put("occurredAt", 1)
            .put("category", "其他").put("merchant", "合成商户").put("reliable", true).put("reason", "")
            .put("timeExplicit", false).put("note", "").put("tags", JSONArray())
            .put("requiresReimbursement", false).put("accountEffect", 0))
        val badImage = fixture(8).put("records", records).put("histories", JSONObject()
            .put("00000000-0000-0000-0000-000000000102", JSONArray().put(JSONObject().put("sequence", 1)
                .put("at", 1).put("kind", "payment").put("amountCents", 12).put("refundedCents", 0)
                .put("rawText", "").put("image", "invalid%%")))).toString().toByteArray()
        val csvCases = LedgerCsvExport.Format.entries.map { format ->
            val output = ByteArrayOutputStream()
            LedgerCsvExport.write(emptyList(), format, output)
            output.toByteArray() to MigrationErrorCode.E_CSV
        }
        val cases = csvCases + listOf(
            "SQLite format 3\u0000".toByteArray() to MigrationErrorCode.E_RAW_DB,
            "PK damaged".toByteArray() to MigrationErrorCode.E_BAD_ZIP,
            badUtf8 to MigrationErrorCode.E_BAD_UTF8,
            badImage to MigrationErrorCode.E_BAD_IMAGE
        )
        for ((bytes, code) in cases) {
            val cache = temp.newFolder()
            val error = runCatching {
                readSelectedBackupPreview({ read -> bytes.inputStream().use(read) }, cache, false,
                    classifySnapshot = { snapshot ->
                        classifyBackupSnapshot(snapshot, LedgerArchive.MAX_MANIFEST_BYTES, LedgerBackup.MAX_BYTES)
                    })
            }.exceptionOrNull()
            assertEquals("${code.name}: ${error?.message}", code, error?.backupContentErrorCode())
            assertTrue(File(cache, "migration-input").listFiles().isNullOrEmpty())
        }
    }

    @Test fun rejectsInvalidAndTruncatedUtf8() {
        for (bytes in listOf(byteArrayOf(0xc3.toByte(), 0x28), byteArrayOf(0xe2.toByte(), 0x82.toByte()))) {
            val input = ("{\"format\":\"simple-ledger\",\"version\":1,\"records\":[]," +
                "\"channels\":{\"ocr\":false},\"ignored\":\"").toByteArray() + bytes + "\"}".toByteArray()
            assertTrue(runCatching { LedgerBackup.decode(input.inputStream()) }.isFailure)
        }
    }

    @Test fun rejectsFieldsOutsideTheirVersion() {
        for ((version, key, value) in listOf(
            Triple(1, "accounts", JSONArray().put(JSONObject())),
            Triple(5, "defaultAccountUid", "unexpected"),
            Triple(6, "channelDefaultAccounts", JSONObject().put("wechat", "unexpected")),
            Triple(7, "transfers", JSONArray().put(JSONObject()))
        )) {
            assertTrue("v$version $key", runCatching { decode(fixture(version).put(key, value)) }.isFailure)
        }
        decode(fixture(1).put("accounts", JSONArray()).put("transfers", JSONArray()))
        assertTrue(runCatching { decode(fixture(2).apply { remove("accounts") }) }.isFailure)
        assertTrue(runCatching { decode(fixture(8).apply { remove("transfers") }) }.isFailure)
    }

    @Test fun separatesVersionLimitsFromMissingSectionsAndKeepsIntegerBalances() {
        val uid = "00000000-0000-0000-0000-000000000101"
        val account = JSONObject().put("uid", uid).put("name", "合成账户").put("description", "")
            .put("kind", "custom").put("type", "ASSET").put("amountCents", 4_294_967_299L)
        val v1 = preview(fixture(1)).summary()
        assertTrue("账户余额" in strings(v1.getJSONArray("notApplicable")))
        assertEquals(0, v1.getJSONArray("accountBalances").length())
        val v2 = preview(fixture(2).put("accounts", JSONArray().put(account))).summary()
        val row = v2.getJSONArray("accountBalances").getJSONObject(0)
        assertEquals(4_294_967_299L, row.getLong("balanceCents"))
        assertEquals("UNVERIFIABLE", row.getString("status"))
        assertTrue("流水账户关联" in strings(v2.getJSONArray("notApplicable")))
        val v6 = preview(fixture(6)).summary()
        assertTrue("渠道默认账户" in strings(v6.getJSONArray("notApplicable")))
        val v7 = preview(fixture(7)).summary()
        assertTrue("渠道默认账户" in strings(v7.getJSONArray("missing")))
        val v8 = preview(fixture(8))
        assertEquals("PRESENT", v8.source.sections["transfers"])
        assertEquals(0L, v8.source.transfers["count"])
    }

    @Test fun previewsMediaWithoutEmbeddingItsBodyAndCountsDeclarationsSeparately() {
        val uid = "00000000-0000-0000-0000-000000000102"
        val attachment = JSONObject().put("uid", "00000000-0000-0000-0000-000000000103")
            .put("name", "合成附件.pdf").put("mime", "application/pdf").put("kind", "explanation")
            .put("sha256", "a".repeat(64)).put("size", 32).put("invoiceNumber", "").put("issueDate", "")
            .put("buyer", "").put("taxId", "").put("amountCents", JSONObject.NULL).put("reviewed", false)
        val metadata = JSONObject().put("version", 1).apply {
            listOf("expenses", "claims", "items", "repayments", "links").forEach { put(it, JSONArray()) }
            put("attachments", JSONArray().put(attachment))
        }
        val record = JSONObject().put("uid", uid).put("amount", 12).put("direction", "EXPENSE")
            .put("state", "POSTED").put("source", "IMAGE").put("origin", "share").put("text", "")
            .put("receivedAt", 1).put("occurredAt", 1).put("merchant", "合成商户").put("category", "其他")
            .put("reliable", true).put("reason", "").put("timeExplicit", false).put("note", "")
            .put("tags", JSONArray()).put("requiresReimbursement", true).put("accountEffect", 0)
        val history = JSONObject().put("sequence", 1).put("at", 1).put("kind", "payment")
            .put("amountCents", 12).put("refundedCents", 0).put("rawText", "").put("image", "iVBORw0KGgo=")
        val fixture = fixture(8).put("records", JSONArray().put(record)).put("reimbursement", metadata)
            .put("histories", JSONObject().put(uid, JSONArray().put(history)))
        val result = LegacyJsonPreview.read(fixture.toString().byteInputStream(), media = testMedia())
        val summary = result.summary()
        assertEquals(1, summary.getInt("embeddedScreenshotCount"))
        assertEquals(1, summary.getInt("reimbursementMarkedCount"))
        assertEquals(1, summary.getInt("reimbursementDeclarationCount"))
        assertEquals(1, summary.getInt("reimbursementMissingOriginalCount"))
        assertEquals(0, summary.getInt("reimbursementVerifiedOriginalCount"))
        assertFalse(result.source.manifest().toString().contains("iVBORw0KGgo="))
        assertFalse(summary.toString().contains("合成附件.pdf"))
        assertTrue(result.lacksOriginal(MigrationKey("attachments", attachment.getString("uid"))))
    }

    @Test fun checksMediaBudgetsBeforeDecodingAndRejectsNonImageBytes() {
        var decoded = 0
        val tooWide = LegacyJsonMedia(bounds = { ImageSize(4097, 1) }, decode = { _, _ -> decoded++ })
        assertTrue(runCatching { tooWide.check("iVBORw0KGgo=") }.isFailure)
        assertEquals(0, decoded)
        val cumulative = LegacyJsonMedia(bounds = { ImageSize(2048, 2048) }, decode = { _, _ -> decoded++ })
        repeat(4) { cumulative.check("iVBORw0KGgo=") }
        assertTrue(runCatching { cumulative.check("iVBORw0KGgo=") }.isFailure)
        assertTrue(runCatching { cumulative.check("bm90IGEgcGljdHVyZQ==") }.isFailure)
        assertTrue(runCatching { cumulative.check("invalid%%") }.isFailure)
        assertEquals(4, decoded)
    }

    @Test fun requiresActualTrialAndReportsMissingOriginalImpactOnClaimAndRepayment() {
        fun uid(n: Int) = "00000000-0000-0000-0000-${n.toString().padStart(12, '0')}"
        fun account(n: Int, name: String, cents: Long) = JSONObject().put("uid", uid(n)).put("name", name)
            .put("description", "").put("kind", "custom").put("type", "ASSET").put("amountCents", cents)
            .put("includedInAssets", true)
        fun record(n: Int, account: Int, income: Boolean) = JSONObject().put("uid", uid(n)).put("amount", 12)
            .put("direction", if (income) "INCOME" else "EXPENSE").put("state", "POSTED").put("source", "IMAGE")
            .put("origin", "share").put("text", "").put("receivedAt", n).put("occurredAt", n)
            .put("merchant", "合成商户 $n").put("category", "其他").put("reliable", true).put("reason", "")
            .put("timeExplicit", false).put("note", "").put("tags", JSONArray())
            .put("requiresReimbursement", n == 4).put("accountUid", uid(account)).put("accountEffect", if (income) 12 else -12)
        val attachment = JSONObject().put("uid", uid(7)).put("name", "合成附件.pdf")
            .put("mime", "application/pdf").put("kind", "explanation").put("sha256", "a".repeat(64))
            .put("size", 32).put("invoiceNumber", "").put("issueDate", "").put("buyer", "").put("taxId", "")
            .put("amountCents", JSONObject.NULL).put("reviewed", false)
        val metadata = JSONObject().put("version", 1)
            .put("expenses", JSONArray().put(JSONObject().put("recordUid", uid(4)).put("requestedCents", 12)
                .put("purpose", "").put("differenceReason", "").put("unitRequirements", "").put("materialsReviewed", false)))
            .put("claims", JSONArray().put(JSONObject().put("uid", uid(8)).put("title", "合成报销单")
                .put("claimant", "合成姓名").put("company", "合成单位").put("reason", "合成用途").put("department", "")
                .put("project", "").put("costCenter", "").put("createdAt", 1).put("submittedAt", JSONObject.NULL)
                .put("workflowStatus", "draft")))
            .put("items", JSONArray().put(JSONObject().put("recordUid", uid(4)).put("claimUid", uid(8))))
            .put("repayments", JSONArray().put(JSONObject().put("uid", uid(9)).put("sourceRecordUid", uid(5))
                .put("claimUid", uid(8)).put("amountCents", 12).put("receivedAt", 5).put("note", "")))
            .put("attachments", JSONArray().put(attachment))
            .put("links", JSONArray().put(JSONObject().put("attachmentUid", uid(7)).put("recordUid", uid(4))))
        val records = JSONArray().put(record(4, 1, false)).put(record(5, 2, true)).put(record(6, 3, true))
        val source = preview(fixture(8).put("records", records).put("reimbursement", metadata).put("accounts", JSONArray()
            .put(account(1, "报销支出", 88)).put(account(2, "报销回款", 112)).put(account(3, "无关账户", 112))))
        fun balances(summary: JSONObject) = summary.getJSONArray("accountBalances").let { rows ->
            List(rows.length(), rows::getJSONObject).associateBy { it.getString("label") }
        }
        assertTrue(balances(source.summary()).values.all { it.getString("status") == "UNVERIFIABLE" })
        val emptyPlan = MigrationPlanner.planImport(source.source, TargetSnapshot(0, JSONObject()), emptyList())
        assertEquals("UNVERIFIABLE", balances(source.summary(emptyPlan)).getValue("无关账户").getString("status"))
        fun summary(localBalance: Long): JSONObject {
            val target = TargetSnapshot(1, JSONObject().put("accounts", JSONArray()
                .put(account(1, "报销支出", 100)).put(account(2, "报销回款", 100)).put(account(3, "无关账户", localBalance))))
            return source.summary(MigrationPlanner.planImport(source.source, target, emptyList()))
        }
        val summary = summary(100)
        val detail = summary.getJSONArray("reimbursementOriginals").getJSONObject(0)
        assertEquals("MISSING", detail.getString("status"))
        assertEquals(setOf("报销支出", "报销回款"), strings(detail.getJSONArray("affectedAccounts")).toSet())
        assertTrue(detail.getInt("affectedEntityCount") >= 5)
        assertFalse(strings(summary.getJSONArray("missing")).any { it.contains("缺原件") || it.contains("附件原件") })
        val rows = balances(summary)
        for (name in listOf("报销支出", "报销回款")) {
            assertEquals("UNVERIFIABLE", rows.getValue(name).getString("status"))
            assertFalse(rows.getValue(name).has("projectedBalanceCents"))
        }
        assertEquals("VERIFIED", rows.getValue("无关账户").getString("status"))
        assertEquals(112L, rows.getValue("无关账户").getLong("projectedBalanceCents"))
        val difference = balances(summary(110)).getValue("无关账户")
        assertEquals("UNVERIFIABLE", difference.getString("status"))
        assertEquals(122L, difference.getLong("projectedBalanceCents"))
    }

    @Test fun repaymentWithoutLinkedIncomeDoesNotInventAnAffectedRecord() {
        fun uid(n: Int) = "00000000-0000-0000-0000-${n.toString().padStart(12, '0')}"
        val json = fixture(8).put("records", JSONArray().put(JSONObject().put("uid", uid(4)).put("amount", 12)
            .put("direction", "EXPENSE").put("state", "POSTED").put("source", "IMAGE")
            .put("origin", "share").put("text", "").put("receivedAt", 4).put("occurredAt", 4)
            .put("category", "其他").put("merchant", "合成支出").put("reliable", true).put("reason", "")
            .put("timeExplicit", false).put("note", "").put("tags", JSONArray())
            .put("requiresReimbursement", true).put("accountUid", uid(1)).put("accountEffect", -12)))
        val reimbursement = JSONObject().put("version", 1)
            .put("expenses", JSONArray().put(JSONObject().put("recordUid", uid(4)).put("requestedCents", 12)
                .put("purpose", "").put("differenceReason", "").put("unitRequirements", "").put("materialsReviewed", false)))
            .put("claims", JSONArray().put(JSONObject().put("uid", uid(8)).put("title", "合成报销单")
                .put("claimant", "合成姓名").put("company", "合成单位").put("reason", "合成用途").put("department", "")
                .put("project", "").put("costCenter", "").put("createdAt", 1).put("submittedAt", JSONObject.NULL)
                .put("workflowStatus", "draft")))
            .put("items", JSONArray().put(JSONObject().put("recordUid", uid(4)).put("claimUid", uid(8))))
            .put("attachments", JSONArray().put(JSONObject().put("uid", uid(7)).put("name", "合成附件.pdf")
                .put("mime", "application/pdf").put("kind", "explanation").put("sha256", "a".repeat(64))
                .put("size", 32).put("invoiceNumber", "").put("issueDate", "").put("buyer", "").put("taxId", "")
                .put("amountCents", JSONObject.NULL).put("reviewed", false)))
            .put("links", JSONArray().put(JSONObject().put("attachmentUid", uid(7)).put("recordUid", uid(4))))
            .put("repayments", JSONArray().put(JSONObject().put("uid", uid(9)).put("sourceRecordUid", JSONObject.NULL)
                .put("claimUid", uid(8)).put("amountCents", 12).put("receivedAt", 5).put("note", "")))
        val source = preview(json.put("reimbursement", reimbursement).put("accounts", JSONArray()
            .put(JSONObject().put("uid", uid(1)).put("name", "支出账户").put("description", "").put("kind", "custom")
                .put("type", "ASSET").put("amountCents", 88).put("includedInAssets", true))))
        val detail = source.summary().getJSONArray("reimbursementOriginals").getJSONObject(0)
        assertEquals(setOf("支出账户"), strings(detail.getJSONArray("affectedAccounts")).toSet())
        assertEquals(6, detail.getInt("affectedEntityCount"))
    }

    private fun preview(json: JSONObject) = LegacyJsonPreview.read(json.toString().byteInputStream(), media = testMedia())
    private fun testMedia() = LegacyJsonMedia(bounds = { ImageSize(1, 1) }, decode = { _, _ -> })
    private fun strings(array: JSONArray) = List(array.length(), array::getString)

    private fun decode(json: JSONObject) = LedgerBackup.decode(json.toString().byteInputStream())

    companion object {
        fun fixture(version: Int): JSONObject = JSONObject().put("format", "simple-ledger").put("version", version)
            .put("records", JSONArray()).put("channels", JSONObject().put("ocr", false)).apply {
                if (version >= 2) {
                    put("accounts", JSONArray())
                    put("customCategories", JSONObject().put("expense", JSONArray()).put("income", JSONArray()))
                }
                if (version >= 8) put("transfers", JSONArray())
            }
    }
}
