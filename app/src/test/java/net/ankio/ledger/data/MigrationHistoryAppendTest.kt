package net.ankio.ledger.data

import net.ankio.ledger.core.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile

class MigrationHistoryAppendTest {
    private val from = syntheticUid("refund")
    private val second = syntheticUid("expense")
    private val to = "00000000-0000-0000-0000-000000000088"
    private val other = "00000000-0000-0000-0000-000000000089"
    private val base = MigrationFixtures.preview("candidate10")
    private val root = base.manifest()
    private val ledger = root.getJSONObject("ledger")
    private val incoming = ledger.rows("records").single { it.getString("uid") == from }
    private val extra = ledger.rows("records").single { it.getString("uid") == second }
    private val prefix = JSONObject(ledger.getJSONObject("histories").getJSONArray(from).getJSONObject(0).toString())
        .put("amountCents", 12345).put("rawText", "本地识别")
    private val local = JSONObject(incoming.toString()).apply {
        put("uid", to).put("amount", 12345).put("merchant", "本地商户").put("category", "购物")
        put("note", "本地备注").put("accountEffect", -12345)
        remove("refund")
    }
    private val target = JSONObject().put("records", JSONArray().put(local))
        .put("histories", JSONObject().put(to, JSONArray().put(prefix)))
        .put("accounts", ledger.getJSONArray("accounts"))
        .put("defaultAccountUid", ledger.get("defaultAccountUid"))
    private val choice = Resolution("record", from, "APPEND_HISTORY", to)

    init {
        ledger.put("records", JSONArray().put(incoming)).put("transfers", JSONArray())
        ledger.put("histories", JSONObject().put(from, ledger.getJSONObject("histories").getJSONArray(from)))
        ledger.put("reimbursement", JSONObject().put("version", 1).apply {
            for (section in listOf("expenses", "claims", "items", "attachments", "links", "repayments")) {
                put(section, JSONArray())
            }
        }).put("merchantChoices", JSONArray())
    }

    private fun plan(vararg decisions: Resolution, against: JSONObject = target): ImportPlan {
        val json = root.toString()
        val preview = ImportPreview(base.format, base.version, json.toByteArray().migrationHash(),
            base.sections, emptyList(), attachmentManifest = base.attachmentManifest, verified = json)
        return MigrationPlanner.planImport(preview, TargetSnapshot(1, against), decisions.toList())
    }

    @Test fun keepsLocalRecordAndBalanceAndAppendsTheOldEvents() {
        val plan = plan(choice)
        assertTrue(plan.blockers.toString(), plan.canApply)
        assertEquals(to, plan.entities.single { it.kind == "record" && it.action == "APPEND_HISTORY" }.targetUid)
        assertEquals(to, plan.entities.single { it.kind == "histories" && it.action == "UPDATE" }.targetUid)
        assertEquals(canonicalJson(local), plan.expected[MigrationKey("record", to)])
        assertEquals(canonicalJson(target.getJSONArray("accounts")), canonicalJson(JSONArray(ledger.rows("accounts").map {
            JSONObject(plan.expected.getValue(MigrationKey("account", it.getString("uid"))))
        })))
        assertTrue(plan.accountPlans.all { it.deltaCents == 0L })
        val history = JSONArray(plan.expected.getValue(MigrationKey("histories", to)))
        assertEquals(listOf(1, 2, 3), (0 until history.length()).map { history.getJSONObject(it).getInt("sequence") })
        assertEquals(canonicalJson(prefix), canonicalJson(history.getJSONObject(0)))
        assertEquals(3000L, history.getJSONObject(2).integer("refundedCents"))
        assertEquals(ledger.getJSONObject("histories").getJSONArray(from).getJSONObject(1).getString("asset"),
            history.getJSONObject(2).getString("asset"))
    }

    @Test fun rejectsUnknownUnrelatedDeletedOrHistorylessSelections() {
        assertFalse(plan(choice.copy(sourceUid = second)).canApply)
        assertFalse(plan(choice.copy(targetUid = second)).canApply)
        local.put("transactionId", "unrelated")
        assertFalse(plan(choice).canApply)
        local.put("transactionId", incoming.getString("transactionId"))
        assertFalse(plan(choice, against = JSONObject(target.toString()).apply { put("deletedRecords", remove("records")) }).canApply)
        ledger.remove("histories")
        assertFalse(plan(choice).canApply)
    }

    @Test fun appendsMultipleSourcesToOneTargetWithoutLocalHistory() {
        target.remove("histories")
        extra.put("transactionId", incoming.getString("transactionId"))
        ledger.getJSONArray("records").put(extra)
        val asset = ledger.getJSONObject("histories").getJSONArray(from).getJSONObject(1).getString("asset")
        ledger.getJSONObject("histories").put(second, JSONArray().put(JSONObject(prefix.toString()).put("asset", asset)))
        val plan = plan(choice, choice.copy(sourceUid = second))
        assertTrue(plan.blockers.toString(), plan.canApply)
        val history = JSONArray(plan.expected.getValue(MigrationKey("histories", to)))
        assertEquals(listOf(1, 2, 3), (0 until history.length()).map { history.getJSONObject(it).getInt("sequence") })
        assertEquals(asset, history.getJSONObject(1).getString("asset"))
        assertEquals(asset, history.getJSONObject(2).getString("asset"))
        assertEquals(2, plan.entities.count { it.kind == "histories" && it.action == "UPDATE" && it.targetUid == to })
    }

    @Test fun mergedEventsBecomeLegacyEvidenceWithoutChangingTheSource() {
        val plan = plan(choice)
        val history = JSONArray(plan.expected.getValue(MigrationKey("histories", to)))
        assertEquals("payment", history.getJSONObject(0).getString("kind"))
        assertEquals(listOf("legacy_payment", "legacy_partial_refund"),
            (1 until history.length()).map { history.getJSONObject(it).getString("kind") })
        assertEquals(listOf(1, 2, 3), (0 until history.length()).map { history.getJSONObject(it).getInt("sequence") })
        // 来源侧历史只作为证据合并，不在本机落库，也不产生来源历史实体。
        assertTrue(plan.expected.none { it.key.kind == "histories" && it.key.uid == from })
        assertTrue(plan.entities.none { it.kind == "histories" && it.targetUid == from })
    }

    @Test fun mergedHistoryOverTheLimitBlocksThePlan() {
        val events = ledger.getJSONObject("histories").getJSONArray(from)
        val payment = events.getJSONObject(0)
        val overflow = JSONArray().put(payment)
        for (index in 1 until 999) overflow.put(JSONObject(payment.toString())
            .put("kind", "payment_supplement").put("sequence", index + 1))
        overflow.put(JSONObject(events.getJSONObject(events.length() - 1).toString()).put("sequence", 1000))
        ledger.getJSONObject("histories").put(from, overflow)
        val plan = plan(choice)
        assertFalse(plan.canApply)
        assertTrue(plan.blockers.toString(), plan.blockers.any { it.contains("1000") })
    }

    @Test fun registrationsBlockSecondPackageChangedContentAndAnotherTarget() {
        val first = plan(choice)
        assertTrue(first.blockers.toString(), first.canApply)
        val registered = JSONObject(target.toString()).put("appendRegistrations", JSONObject()
            .put(from, JSONObject().put("sourceUid", from).put("targetUid", to)))
        assertEquals(appendRegistration(from, to), first.expected[MigrationKey("appendRegistration", from)])
        assertNotEquals(first.target.hash, TargetSnapshot(1, registered).hash)
        ledger.getJSONObject("histories").getJSONArray(from).getJSONObject(0).put("rawText", "另一份备份中的内容")
        val otherTarget = choice.copy(targetUid = other)
        val another = JSONObject(target.toString()).apply {
            getJSONArray("records").put(JSONObject(local.toString()).put("uid", other))
        }
        val changed = plan(otherTarget, against = another)
        assertTrue(changed.blockers.toString(), changed.canApply)
        assertNotEquals(first.sourceHash, changed.sourceHash)
        val again = plan(choice, against = registered)
        assertFalse(again.canApply)
        assertTrue(again.entities.any { it.kind == "record" && it.action == "BLOCKED" })
        val elsewhere = plan(choice, against = JSONObject(registered.toString()).apply {
            getJSONObject("appendRegistrations").getJSONObject(from).put("targetUid", other)
        })
        assertFalse(elsewhere.canApply)
        another.put("appendRegistrations", registered.getJSONObject("appendRegistrations"))
        assertFalse(plan(otherTarget, against = another).canApply)
    }

    @Test fun explicitHistorySkipConflictsWithAppendingIt() {
        assertFalse(plan(choice, Resolution("histories", from, "SKIP")).canApply)
    }

    @Test fun formalRefundUpdateAndAppendCannotBothChangeTheTarget() {
        val refundHistory = ledger.getJSONObject("histories").getJSONArray(from)
        val updateRow = JSONObject(incoming.toString()).put("uid", to)
        val refund = updateRow.getJSONObject("refund")
        val original = refund.integer("originalAmountCents")
        ledger.getJSONArray("records").put(updateRow)
        ledger.getJSONObject("histories").put(to, refundHistory)
        val target = JSONObject(target.toString())
            .put("records", JSONArray().put(JSONObject(updateRow.toString()).apply {
                put("amount", original).put("accountEffect", -original).remove("refund")
            }))
            .put("histories", JSONObject().put(to, JSONArray().put(
                JSONObject(refundHistory.getJSONObject(0).toString()).put("image", JSONObject.NULL).apply { remove("asset") })))
        val update = Resolution("record", to, "UPDATE")
        val balance = Resolution("account", updateRow.getString("accountUid"), "DELTA", cents = refund.integer("refundedCents"))
        val skip = Resolution("record", from, "SKIP")
        // 余额确认必须排在最后：任何非账户决策都会清空已收集的确认。
        val standalone = plan(update, skip, balance, against = target)
        assertTrue(standalone.blockers.toString(), standalone.canApply)
        val both = plan(update, choice, balance, against = target)
        assertFalse(both.canApply)
        assertTrue(both.blockers.toString(), both.blockers.any { it.contains("同时追加") })
        target.remove("histories")
        val withoutLocalHistory = plan(update, skip, balance, against = target)
        assertTrue(withoutLocalHistory.blockers.toString(), withoutLocalHistory.canApply)
        val conflictWithoutLocalHistory = plan(update, choice, balance, against = target)
        assertFalse(conflictWithoutLocalHistory.canApply)
        assertTrue(conflictWithoutLocalHistory.blockers.toString(),
            conflictWithoutLocalHistory.blockers.any { it.contains("同时追加") })
    }

    @Test fun sourceBackupCarryingRegistrationsIsRejected() {
        val json = root.toString()
        ledger.put("appendRegistrations", JSONObject().put(from, JSONObject().put("sourceUid", from).put("targetUid", to)))
        val dirty = root.toString()
        ledger.remove("appendRegistrations")
        val preview = ImportPreview(base.format, base.version, dirty.toByteArray().migrationHash(),
            base.sections, emptyList(), verified = dirty)
        val plan = MigrationPlanner.planImport(preview, TargetSnapshot(1, target), listOf(choice))
        assertFalse(plan.canApply)
        assertTrue(plan.blockers.any { it.contains("追加登记") })
        assertNotEquals(json, dirty)
    }

    @Test fun appendedTailIsCutFromTheVerifiedStoredPrefix() {
        val plan = plan(choice)
        val full = JSONArray(plan.expected.getValue(MigrationKey("histories", to)))
        val stored = listOf(JSONObject(full.getJSONObject(0).toString()))
        val tail = JSONArray(appendHistoryTail(to, stored, full))
        assertEquals(listOf(2, 3), (0 until tail.length()).map { tail.getJSONObject(it).getInt("sequence") })
        assertEquals("legacy_partial_refund", tail.getJSONObject(1).getString("kind"))
    }

    @Test fun existingLegacyEventsRemainPartOfTheLocalPrefix() {
        val existingLegacy = JSONObject(prefix.toString()).put("sequence", 2).put("kind", "legacy_payment")
        target.getJSONObject("histories").getJSONArray(to).put(existingLegacy)
        val plan = plan(choice)
        assertTrue(plan.blockers.toString(), plan.canApply)
        val full = JSONArray(plan.expected.getValue(MigrationKey("histories", to)))
        val tail = JSONArray(appendHistoryTail(to, listOf(prefix, existingLegacy), full))
        assertEquals(2, tail.length())
        assertEquals(3, tail.getJSONObject(0).getInt("sequence"))
        assertEquals(4, tail.getJSONObject(1).getInt("sequence"))
    }

    @Test fun missingStoredRowCannotBeWrittenBackAsAnAppendedEvent() {
        val history = JSONArray(plan(choice).expected.getValue(MigrationKey("histories", to)))
        val prefix = history.getJSONObject(0)
        val tail = JSONArray(appendHistoryTail(to, listOf(prefix), history))
        assertEquals(2, tail.getJSONObject(0).getInt("sequence"))
        assertFails("本地历史前缀条数已变化") { appendHistoryTail(to, emptyList(), history) }
    }

    @Test fun tamperedPrefixOrEmptyTailStopsTheAppend() {
        val plan = plan(choice)
        val full = JSONArray(plan.expected.getValue(MigrationKey("histories", to)))
        val stored = JSONObject(full.getJSONObject(0).toString())
        assertFails("目标历史前缀已变化") {
            appendHistoryTail(to, listOf(JSONObject(stored.toString()).put("rawText", "篡改")), full)
        }
        assertFails("目标历史前缀已变化") {
            appendHistoryTail(to, listOf(JSONObject(stored.toString()).put("asset", "b".repeat(64))), full)
        }
        assertFails("本地历史比计划前缀更长") {
            appendHistoryTail(to, List(full.length() + 1) { JSONObject(full.getJSONObject(0).toString()) }, full)
        }
        assertFails("追加历史没有可写入的尾部") {
            appendHistoryTail(to, List(full.length()) { JSONObject(full.getJSONObject(it).toString()) }, full)
        }
    }

    @Test fun missingAssetOnEitherSideStillMatchesTheStoredPrefix() {
        val plan = plan(choice)
        val full = JSONArray(plan.expected.getValue(MigrationKey("histories", to)))
        val expected = JSONObject(full.getJSONObject(0).toString()).put("asset", JSONObject.NULL)
        full.put(0, expected)
        val stored = JSONObject(full.getJSONObject(0).toString()).apply { remove("asset"); remove("image") }
        assertEquals(2, JSONArray(appendHistoryTail(to, listOf(stored), full)).length())
    }

    private fun assertFails(message: String, block: () -> Unit) {
        val error = runCatching(block).exceptionOrNull()
        assertTrue("应当失败：$message，实际 $error", error is IllegalStateException)
        assertTrue(error!!.message.orEmpty().contains(message))
    }

    /** 旧事件保留原文与单号，但不参与正式退款单号去重，也不占用正式口径。 */
    @Test fun legacyRefundIdDoesNotBlockLaterFormalRefundWithTheSameId() {
        val record = LedgerRecord(
            capture = Capture(Source.OCR, "com.tencent.mm", "微信退款"),
            bill = ParsedBill(700, Direction.EXPENSE, "商户", "购物", 1L, "T1", true, "",
                refund = RefundInfo("wechat", 1000, 300, "single", "R1")),
            state = RecordState.POSTED,
        )
        fun entry(sequence: Int, kind: String, refunded: Long, refundAmount: Long?) = RestoredCaptureHistory(
            RecordCaptureHistory(sequence, sequence.toLong(), kind, 700, refunded, "原文", false,
                refundMode = "single", refundId = "R1", refundAmountCents = refundAmount))

        val legacyThenFormal = listOf(entry(1, "legacy_partial_refund", 900, 900),
            RestoredCaptureHistory(RecordCaptureHistory(2, 2, "payment", 1000, 0, "本地付款", false)),
            entry(3, "partial_refund", 300, 300))
        LedgerBackup.validateHistory(record, legacyThenFormal)

        val noFormalPayment = listOf(entry(1, "legacy_partial_refund", 100, 100),
            entry(2, "partial_refund", 300, 200))
        assertTrue("旧退款不能充当正式单次退款的累计起点", runCatching {
            LedgerBackup.validateHistory(record, noFormalPayment)
        }.exceptionOrNull() is IllegalArgumentException)

        val changedBySupplement = listOf(legacyThenFormal[0], legacyThenFormal[1],
            RestoredCaptureHistory(RecordCaptureHistory(3, 3, "refund_supplement", 700, 300, "补图", false)))
        assertTrue("正式补图不能增加累计退款", runCatching {
            LedgerBackup.validateHistory(record, changedBySupplement)
        }.exceptionOrNull() is IllegalArgumentException)

        val duplicatedFormal = listOf(
            legacyThenFormal[0], legacyThenFormal[1],
            entry(3, "partial_refund", 200, 200),
            entry(4, "partial_refund", 300, 100),
        )
        val error = runCatching { LedgerBackup.validateHistory(record, duplicatedFormal) }.exceptionOrNull()
        assertTrue("正式退款单号应去重：$error", error is IllegalArgumentException)
    }

    @Test fun mergedHistoryAndItsScreenshotRoundTripThroughV10Zip() {
        val plan = plan(choice)
        assertTrue(plan.blockers.toString(), plan.canApply)
        val expected = JSONArray(plan.expected.getValue(MigrationKey("histories", to)))
        val ledger = root.getJSONObject("ledger")
        ledger.put("records", JSONArray().put(local))
        ledger.put("histories", JSONObject().put(to, expected))
        root.put("merchantIcons", JSONObject())
        val assets = (0 until expected.length()).mapNotNull { expected.getJSONObject(it).textOrNull("asset") }.toSet()
        val media = base.attachmentManifest.filter { it.sha256 in assets }
        ledger.put("attachmentManifest", JSONArray(media.map {
            JSONObject().put("path", it.path).put("length", it.length).put("sha256", it.sha256)
        }))
        val json = root.toString()
        val preview = ImportPreview(base.format, 10, json.toByteArray().migrationHash(), base.sections, emptyList(),
            attachmentManifest = media, verified = json)
        val out = File.createTempFile("history-append-roundtrip", ".zip").apply { deleteOnExit() }
        ZipFile(MigrationFixtures.zip("candidate10")).use { input ->
            out.outputStream().use { output ->
                ArchiveManifest.writeV10(preview, output) { input.getInputStream(input.getEntry(it)).readBytes() }
            }
        }
        val restored = MigrationFixtures.inspect(out)
        assertEquals(emptyList<String>(), restored.issues)
        val restoredLedger = restored.manifest().getJSONObject("ledger")
        assertEquals(canonicalJson(expected), canonicalJson(restoredLedger.getJSONObject("histories").getJSONArray(to)))
        assertTrue(restoredLedger.rows("records").single().isNull("refund"))
        assertEquals(assets, restored.attachmentManifest.map { it.sha256 }.toSet())
    }
}
