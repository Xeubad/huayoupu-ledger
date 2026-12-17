package net.ankio.ledger.data

import android.graphics.BitmapFactory
import net.ankio.ledger.core.Money
import net.ankio.ledger.ui.LeasedBackupPreview
import net.ankio.ledger.ui.MigrationPreviewFailure
import net.ankio.ledger.ui.canMergeLegacyJson
import net.ankio.ledger.ui.leaseBackupPreview
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.Base64

internal data class LegacyJsonCapabilities(val version: Int) {
    val accounts get() = version >= 2
    val accountLinks get() = version >= 6
    val channelDefaults get() = version >= 7
    val transfers get() = version >= 8
}

internal data class LegacyJsonDocument(val root: JSONObject, val capabilities: LegacyJsonCapabilities, val sha256: String)
internal data class ImageSize(val width: Int, val height: Int)

internal class LegacyJsonMedia(
    private val bounds: (ByteArray) -> ImageSize = { bytes ->
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        ImageSize(options.outWidth, options.outHeight)
    },
    private val decode: (ByteArray, ImageSize) -> Unit = { bytes, size ->
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: throw IllegalArgumentException("历史截图无法解码")
        try {
            require(bitmap.width == size.width && bitmap.height == size.height) { "历史截图尺寸不一致" }
        } finally {
            bitmap.recycle()
        }
    }
) {
    private var totalBytes = 0L
    private var totalPixels = 0L

    fun check(encoded: String): ByteArray {
        require(encoded.length in 1..7_000_000) { "历史截图 Base64 长度超限" }
        val padding = if (encoded.endsWith("==")) 2 else if (encoded.endsWith('=')) 1 else 0
        val body = encoded.length - padding
        require(body % 4 != 1 && (padding == 0 || encoded.length % 4 == 0)) { "历史截图 Base64 无效" }
        val length = body.toLong() * 6 / 8
        require(length in 1..LedgerArchive.MAX_IMAGE_BYTES.toLong() && totalBytes + length <= 12L * 1024 * 1024) {
            "历史截图压缩字节超限"
        }
        val bytes = try {
            Base64.getDecoder().decode(encoded)
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("历史截图 Base64 无效")
        }
        fun matches(vararg signature: Int) = bytes.size >= signature.size &&
            signature.indices.all { (bytes[it].toInt() and 0xff) == signature[it] }
        require(matches(0xff, 0xd8, 0xff) || matches(0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)) {
            "历史截图仅支持 JPEG 或 PNG"
        }
        val size = bounds(bytes)
        val pixels = size.width.toLong() * size.height
        require(size.width in 1..4096 && size.height in 1..4096 && pixels <= 4_194_304L &&
            totalPixels + pixels <= 16_777_216L) { "历史截图尺寸或累计像素超限" }
        decode(bytes, size)
        totalBytes += bytes.size
        totalPixels += pixels
        return bytes
    }
}

internal data class LegacyJsonBalance(val label: String, val balanceCents: Long?, val status: String,
                                      val projectedBalanceCents: Long? = null)
internal data class LegacyJsonOriginal(val ordinal: Int, val attachment: MigrationKey,
                                       val affectedEntities: Set<MigrationKey>, val affectedAccountUids: Set<String>)

internal class LegacyJsonPreview private constructor(
    val source: ImportPreview,
    private val backup: ValidatedBackup,
    val missing: List<String>,
    val notApplicable: List<String>,
    val screenshots: List<MigrationMedia>,
    val reimbursementMarked: Int,
    val originals: List<LegacyJsonOriginal>,
    val mergeBackup: ValidatedBackup?
) {
    val kind = SourceKind.LEGACY_JSON_READ_ONLY
    val reimbursementDeclarations get() = originals.size
    private val accountNames = backup.accounts.associate { it.uid to it.name }
    private val accountsMissingOriginals = originals.flatMapTo(hashSetOf()) { it.affectedAccountUids }
    private val entitiesMissingOriginals = originals.flatMapTo(hashSetOf()) { it.affectedEntities }

    private val missingAttachments = originals.mapTo(hashSetOf()) { it.attachment }

    fun lacksOriginal(key: MigrationKey): Boolean = key in missingAttachments || key in entitiesMissingOriginals ||
        (key.kind == "account" && key.uid in accountsMissingOriginals)

    fun affectedAccounts(original: LegacyJsonOriginal): List<String> =
        original.affectedAccountUids.mapNotNull(accountNames::get)

    fun balances(plan: ImportPlan?): List<LegacyJsonBalance> {
        val trial = plan?.takeIf { it.kind == kind && it.sourceHash == source.sourceHash }
        val targetUids = trial?.entities.orEmpty().filter { it.kind == "account" }.associate { it.sourceUid to it.targetUid }
        val deltas = trial?.accountPlans.orEmpty().filter { it.basis == "DELTA" }.associateBy { it.uid }
        val uncertain = trial?.entities.orEmpty().filter { it.action in setOf("CONFLICT", "REVIEW", "BLOCKED", "SKIP") }
            .mapTo(hashSetOf()) { MigrationKey(it.kind, it.sourceUid) }
        val uncertainAccounts = hashSetOf<String>()
        for (record in backup.records) if (MigrationKey("record", record.uid) in uncertain) {
            record.accountUid?.let(uncertainAccounts::add)
        }
        for (transfer in backup.transfers) if (MigrationKey("transfer", transfer.uid) in uncertain) {
            uncertainAccounts.add(transfer.fromUid)
            uncertainAccounts.add(transfer.toUid)
        }
        return backup.accounts.map { account ->
            // SNAPSHOT 直接复用来源余额，只有基于本地余额的净变化才是独立试算。
            val projected = targetUids[account.uid]?.takeIf {
                source.version >= 6 && account.uid !in accountsMissingOriginals && account.uid !in uncertainAccounts
            }?.let(deltas::get)?.afterCents?.takeIf { it in -Money.MAX_CENTS..Money.MAX_CENTS }
            LegacyJsonBalance(account.name, account.amountCents,
                if (projected != null && projected == account.amountCents) "VERIFIED" else "UNVERIFIABLE", projected)
        }
    }

    fun summary(plan: ImportPlan? = null): JSONObject = JSONObject().put("version", source.version)
        .put("accountBalances", JSONArray(balances(plan).map { balance -> JSONObject().put("label", balance.label)
            .put("balanceCents", balance.balanceCents ?: JSONObject.NULL).put("status", balance.status)
            .put("projectedBalanceCents", balance.projectedBalanceCents) }))
        .put("conflicts", JSONArray(plan?.entities.orEmpty().filter { it.action in setOf("CONFLICT", "REVIEW", "BLOCKED") }
            .groupingBy { it.action }.eachCount().map { (action, count) ->
                "${when (action) { "CONFLICT" -> "内容冲突"; "REVIEW" -> "疑似重复"; else -> "不可试算" }} $count 项"
            }))
        .put("missing", JSONArray(missing)).put("notApplicable", JSONArray(notApplicable))
        .put("embeddedScreenshotCount", screenshots.size).put("reimbursementMarkedCount", reimbursementMarked)
        .put("reimbursementDeclarationCount", reimbursementDeclarations)
        .put("reimbursementMissingOriginalCount", reimbursementDeclarations).put("reimbursementVerifiedOriginalCount", 0)
        .put("reimbursementOriginals", JSONArray(originals.map { original ->
            JSONObject().put("ordinal", original.ordinal).put("status", "MISSING")
                .put("affectedEntityCount", original.affectedEntities.size)
                .put("affectedAccounts", JSONArray(affectedAccounts(original)))
        }))

    companion object {
        fun read(stream: InputStream, media: LegacyJsonMedia = LegacyJsonMedia(),
                 forRestore: Boolean = false): LegacyJsonPreview {
            val input = stream.buffered()
            val prefix = ByteArray(4096)
            input.mark(prefix.size)
            var length = 0
            while (length < prefix.size) {
                val count = input.read(prefix, length, prefix.size - length)
                if (count < 0) break
                length += count
            }
            input.reset()
            rejectNonBackupFormats(prefix.copyOf(length))
            val document = try {
                LedgerBackup.readLegacyJson(input)
            } catch (failure: IllegalArgumentException) {
                if (failure.message == "备份含无效或截断的 UTF-8 字节") {
                    throw MigrationPreviewFailure(MigrationErrorCode.E_BAD_UTF8, failure.message.orEmpty())
                        .apply { initCause(failure) }
                }
                throw failure
            }
            val ledger = document.root
            val caps = document.capabilities
            // 仅把旧格式的合法分区交给通用规划器，未知扩展不得成为迁移实体。
            val keys = setOf("format", "version", "records", "channels", "accounts", "customCategories",
                "defaultAccountUid", "channelDefaultAccounts", "transfers", "histories", "reimbursement",
                "categoryNames", "categoryIcons", "merchantProfiles")
            ledger.keys().asSequence().toList().filterNot { it in keys }.forEach { ledger.remove(it) }
            if (!caps.accounts) { ledger.remove("accounts"); ledger.remove("customCategories") }
            if (!caps.transfers) ledger.remove("transfers")
            if (!caps.channelDefaults) ledger.remove("channelDefaultAccounts")
            if (!caps.accountLinks) {
                ledger.remove("defaultAccountUid")
                ledger.rows("records").forEach { if (it.has("accountEffect")) it.put("accountEffect", 0) }
            }
            if (ledger.isNull("histories")) ledger.remove("histories")
            val count = LegacyMigration.prepare(ledger).duplicates
            val screenshots = mutableListOf<MigrationMedia>()
            // 只有旧版普通合并才需要保留历史图，迁移预览在核验后立即释放正文。
            val mergeable = forRestore && ledger.rows("accounts").isEmpty() && ledger.rows("transfers").isEmpty() &&
                ledger.isNull("defaultAccountUid") && (ledger.optJSONObject("channelDefaultAccounts")?.length() ?: 0) == 0
            val backup = LedgerBackup.decodeLegacyJson(document) { encoded ->
                val bytes = try {
                    media.check(encoded)
                } catch (failure: IllegalArgumentException) {
                    throw MigrationPreviewFailure(MigrationErrorCode.E_BAD_IMAGE, failure.message.orEmpty())
                        .apply { initCause(failure) }
                }
                screenshots += MigrationMedia("", bytes.migrationHash(), bytes.size.toLong(), 1)
                bytes.takeIf { mergeable }
            }
            ledger.optJSONObject("histories")?.let { histories ->
                histories.keys().forEach { uid -> histories.rows(uid).forEach { event ->
                    require(event.isNull("asset")) { "旧 JSON 不支持外部历史截图引用" }
                    event.remove("image")
                } }
            }
            require(backup.accounts.all { it.amountCents in -Money.MAX_CENTS..Money.MAX_CENTS })
            val originals = missingReimbursementOriginals(backup)
            val sections = linkedMapOf<String, String>()
            val missing = mutableListOf<String>()
            val notApplicable = mutableListOf<String>()
            fun section(key: String, label: String, supported: Boolean = true, provided: Boolean = !ledger.isNull(key)) {
                sections[key] = when {
                    !supported -> "NOT_APPLICABLE".also { notApplicable += label }
                    !provided -> "MISSING".also { missing += label }
                    else -> "PRESENT"
                }
            }
            section("records", "账单")
            section("accounts", "账户余额", caps.accounts)
            section("accountLinks", "流水账户关联", caps.accountLinks, caps.accountLinks)
            section("defaultAccountUid", "默认账户", caps.accountLinks, ledger.has("defaultAccountUid"))
            section("channelDefaultAccounts", "渠道默认账户", caps.channelDefaults)
            section("transfers", "转账", caps.transfers)
            section("histories", "识别历史")
            section("reimbursement", "报销资料")
            section("merchantProfiles", "商户档案")
            val manifest = JSONObject().put("ledger", ledger).put("merchantIcons", JSONObject())
            val records = ledger.rows("records")
            val source = ImportPreview("simple-ledger", caps.version, document.sha256, sections, emptyList(),
                assets = backup.accounts.groupBy { it.type.name }.mapValues { (_, rows) -> rows.sumOf { it.amountCents } },
                counts = recordTotals(records), refunds = refundTotals(records),
                transfers = if (caps.transfers) transferTotals(ledger.rows("transfers")) else emptyMap(),
                duplicateRecords = count, verified = manifest.toString())
            return LegacyJsonPreview(source, backup.copy(histories = emptyMap()), missing, notApplicable, screenshots,
                backup.records.count { it.requiresReimbursement }, originals,
                backup.takeIf { mergeable && originals.isEmpty() && it.canMergeLegacyJson() })
        }
    }
}

private fun rejectNonBackupFormats(prefix: ByteArray) {
    val sqlite = "SQLite format 3\u0000".toByteArray()
    if (prefix.size >= sqlite.size && sqlite.indices.all { prefix[it] == sqlite[it] }) {
        throw MigrationPreviewFailure(MigrationErrorCode.E_RAW_DB, "裸 SQLite 数据库不是完整备份")
    }
    val headerEnd = prefix.indexOf('\n'.code.toByte()).takeIf { it >= 0 } ?: prefix.size
    val header = try {
        prefix.decodeToString(0, headerEnd, throwOnInvalidSequence = true).removePrefix("\uFEFF").trim()
    } catch (_: java.nio.charset.CharacterCodingException) {
        return
    }
    if (!header.startsWith('{') && !header.startsWith('[')) {
        val columns = header.split(',').map { it.trim().trim('"') }
        if (columns.size >= 2 && columns.any { it in setOf("金额", "交易金额", "金额(元)", "amount", "amountCents") }) {
            throw MigrationPreviewFailure(MigrationErrorCode.E_CSV, "CSV 账单汇总不是完整备份")
        }
    }
}

private fun missingReimbursementOriginals(backup: ValidatedBackup): List<LegacyJsonOriginal> {
    val reimbursement = backup.reimbursement ?: return emptyList()
    val links = reimbursement.rows("links").groupBy { it.getString("attachmentUid") }
    val expenses = reimbursement.rows("expenses").mapTo(hashSetOf()) { it.getString("recordUid") }
    val items = reimbursement.rows("items")
    val claimByRecord = items.associate { it.getString("recordUid") to it.getString("claimUid") }
    val recordsByClaim = items.groupBy({ it.getString("claimUid") }, { it.getString("recordUid") })
    val repayments = reimbursement.rows("repayments").groupBy { it.getString("claimUid") }
    val accounts = backup.records.associate { it.uid to it.accountUid }
    return reimbursement.rows("attachments").mapIndexed { index, row ->
        val uid = row.getString("uid")
        val linked = links[uid].orEmpty().map { it.getString("recordUid") }
        val claims = linked.mapNotNull(claimByRecord::get).toSet()
        val affectedRecords = linked.toMutableSet()
        val affected = buildSet {
            for (record in linked) add(MigrationKey("links", "$uid:$record"))
            for (claim in claims) {
                add(MigrationKey("claims", claim))
                affectedRecords.addAll(recordsByClaim[claim].orEmpty())
                for (repayment in repayments[claim].orEmpty()) {
                    add(MigrationKey("repayments", repayment.getString("uid")))
                    if (!repayment.isNull("sourceRecordUid")) {
                        affectedRecords.add(repayment.getString("sourceRecordUid"))
                    }
                }
            }
            for (record in affectedRecords) {
                add(MigrationKey("record", record))
                if (record in expenses) add(MigrationKey("expenses", record))
                if (record in claimByRecord) add(MigrationKey("items", record))
            }
        }
        LegacyJsonOriginal(index + 1, MigrationKey("attachments", uid), affected,
            affectedRecords.mapNotNullTo(linkedSetOf(), accounts::get))
    }
}

internal class SelectedBackupAccessFailure(cause: Exception) : IOException("无法读取所选备份", cause)

internal fun Throwable.backupContentErrorCode() = when (this) {
    is SelectedBackupAccessFailure -> MigrationErrorCode.E_REVOKED
    is MigrationPreviewFailure -> errorCode
    else -> MigrationErrorCode.E_INVALID
}

/** 提供程序只开一次原始流。仅源流的访问异常触发候选作废。 */
internal fun readSelectedBackupPreview(
    open: ((InputStream) -> LeasedBackupPreview) -> LeasedBackupPreview,
    cacheDir: File,
    forRestore: Boolean,
    checkCancelled: () -> Unit = {},
    imageCheck: (ByteArray) -> Unit = ArchiveManifest::checkImage,
    classifySnapshot: ((File) -> BackupContent)? = null
): LeasedBackupPreview {
    var entered = false
    var previewReady = false
    var pendingLease: InputLease? = null
    try {
        return open { raw ->
            entered = true
            val input = object : FilterInputStream(raw) {
                override fun read(): Int = selectedBackupAccess { raw.read() }
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                    selectedBackupAccess { raw.read(bytes, offset, length) }
            }.buffered()
            // 分类回调在租约层对同一份私有快照执行，只开一次原流。
            val result = leaseBackupPreview(input, cacheDir, forRestore, checkCancelled, imageCheck,
                classifySnapshot = classifySnapshot)
            result.also {
                previewReady = true
                if (it is LeasedBackupPreview.Zip) pendingLease = it.lease
            }
        }.also { pendingLease = null }
    } catch (failure: Exception) {
        // 回调成功后若关闭源流失败，ZIP 租约仍由本层持有。
        if ((!entered || previewReady) && (failure is SecurityException || failure is FileNotFoundException)) {
            throw SelectedBackupAccessFailure(failure)
        }
        throw failure
    } finally {
        pendingLease?.close()
    }
}

private inline fun <T> selectedBackupAccess(read: () -> T): T = try {
    read()
} catch (failure: SecurityException) {
    throw SelectedBackupAccessFailure(failure)
} catch (failure: FileNotFoundException) {
    throw SelectedBackupAccessFailure(failure)
}

