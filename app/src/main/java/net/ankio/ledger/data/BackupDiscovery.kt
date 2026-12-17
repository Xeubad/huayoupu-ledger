package net.ankio.ledger.data

import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.DataInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException
import java.util.zip.CRC32
import java.util.zip.ZipFile

/** 内容粗验结果。格式可识别的备份还需经过完整的迁移校验。 */
enum class BackupContent { ZIP, LEGACY_JSON, UNSUPPORTED, DAMAGED_ZIP }

internal const val MAX_DISCOVERY_ITEMS_PER_SOURCE = 150
private const val MAX_DISCOVERY_ROWS = 30
private const val MAX_DISCOVERY_TREE_DEPTH = 3

internal data class DiscoveryEntry<I>(
    val id: I,
    val displayName: String?,
    val mimeType: String?,
    val modifiedAt: Long?,
    val size: Long?,
    val source: DiscoverySource,
    val directory: Boolean = false
)

enum class DiscoverySource { DOWNLOADS, SAF_TREE }

internal data class DiscoveryScan<I>(
    val oldAppVisible: Boolean,
    val rows: List<DiscoveryEntry<I>>,
    val unavailableSources: Set<DiscoverySource>
)

/** 包括无效和非候选行。到达限额时也不移动到下一行。 */
internal fun <I> readDiscoveryPage(
    limit: Int,
    checkCanceled: () -> Unit,
    moveNext: () -> Boolean,
    readRow: () -> DiscoveryEntry<I>?
): List<DiscoveryEntry<I>?> = buildList {
    repeat(limit) {
        checkCanceled()
        if (!moveNext()) return@buildList
        add(readRow())
    }
}

internal fun <I> scanDiscoveryTree(
    root: I,
    checkCanceled: () -> Unit,
    checkReadAccess: () -> Unit,
    readChildren: (directory: I, limit: Int) -> List<DiscoveryEntry<I>?>
): List<DiscoveryEntry<I>> {
    val directories = ArrayDeque<Pair<I, Int>>()
    val visited = hashSetOf(root)
    directories.addLast(root to 0)
    var remaining = MAX_DISCOVERY_ITEMS_PER_SOURCE
    val files = mutableListOf<DiscoveryEntry<I>>()
    while (remaining > 0 && directories.isNotEmpty()) {
        checkCanceled()
        checkReadAccess()
        val (id, depth) = directories.removeFirst()
        val children = readChildren(id, remaining)
        remaining -= children.size
        for (child in children.filterNotNull()) {
            if (!child.directory) files += child
            else if (depth + 1 < MAX_DISCOVERY_TREE_DEPTH && visited.add(child.id)) {
                directories.addLast(child.id to (depth + 1))
            }
        }
    }
    checkCanceled()
    checkReadAccess()
    return files
}

internal fun <I> scanBackupMetadata(
    checkCanceled: () -> Unit,
    isLegacyPackageVisible: () -> Boolean,
    readDownloads: (limit: Int) -> List<DiscoveryEntry<I>?>,
    readTree: (() -> List<DiscoveryEntry<I>>)?,
    onSourceError: (RuntimeException) -> Unit = {}
): DiscoveryScan<I> {
    val unavailable = linkedSetOf<DiscoverySource>()
    fun read(source: DiscoverySource, query: () -> List<DiscoveryEntry<I>?>): List<DiscoveryEntry<I>> {
        checkCanceled()
        val entries = try {
            query()
        } catch (error: CancellationException) {
            throw error
        } catch (error: RuntimeException) {
            onSourceError(error)
            unavailable += source
            emptyList()
        }
        checkCanceled()
        return entries.filterNotNull()
    }

    checkCanceled()
    val oldAppVisible = try {
        isLegacyPackageVisible()
    } catch (_: SecurityException) {
        false
    }
    val downloads = read(DiscoverySource.DOWNLOADS) { readDownloads(MAX_DISCOVERY_ITEMS_PER_SOURCE) }
    val tree = readTree?.let { read(DiscoverySource.SAF_TREE, it) }.orEmpty()
    val rows = (downloads + tree).asSequence()
        .filter { !it.directory && !it.displayName.isNullOrBlank() && isBackupName(it.displayName, it.mimeType) }
        .distinctBy { it.id }
        .sortedWith(compareByDescending<DiscoveryEntry<I>> { it.modifiedAt }
            .thenBy { it.displayName }.thenBy { it.id.toString() })
        .take(MAX_DISCOVERY_ROWS)
        .toList()
    checkCanceled()
    return DiscoveryScan(oldAppVisible, rows, unavailable)
}

private fun isBackupName(name: String, mimeType: String?): Boolean =
    name.endsWith(".zip", ignoreCase = true) || name.endsWith(".json", ignoreCase = true) ||
        when (mimeType?.lowercase()) {
            "application/zip", "application/x-zip-compressed", "application/json" -> true
            else -> false
        }

private val sharedDownloadPath = Regex("(?:/storage/(?:emulated/[0-9]+|[^/]+)|/sdcard)(?:/(.*))?")

/** 系统共享存储提供方已知的路径型 ID。其他提供方的文档 ID 视为不透明。 */
internal fun isAllowedDiscoveryDocument(authority: String?, id: String): Boolean {
    val path = when (authority) {
        "com.android.externalstorage.documents" -> id.substringAfter(':', "")
        "com.android.providers.downloads.documents" -> {
            if (id.equals("downloads", ignoreCase = true)) return false
            if (!id.startsWith("raw:")) return true
            val shared = sharedDownloadPath.matchEntire(id.removePrefix("raw:")) ?: return false
            shared.groupValues[1]
        }
        else -> return true
    }
    val segments = path.trim('/').split('/').map { it.lowercase() }
    return path.isNotBlank() && segments.none { it == "." || it == ".." } &&
        segments != listOf("download") && segments != listOf("downloads") &&
        isPublicDiscoveryPath(path)
}

internal fun isPublicDiscoveryPath(path: String?): Boolean {
    val segments = path.orEmpty().trim('/').split('/').take(2).map { it.lowercase() }
    return segments.first() != "android" ||
        (segments.size == 2 && segments[1] !in setOf("data", "obb", ""))
}

/** 只在用户选择之后调用，读取完成或失败均关闭源流。 */
internal fun <T> withSelectedBackupStream(open: () -> InputStream?, read: (InputStream) -> T): T =
    (open() ?: throw FileNotFoundException("无法读取所选备份")).use(read)

internal fun classifyBackupSnapshot(snapshot: File, maxManifestBytes: Int, maxJsonBytes: Int): BackupContent {
    val zipMagic = snapshot.inputStream().buffered().use { input ->
        if (input.read() != 0x50 || input.read() != 0x4b) {
            false
        } else {
            if (input.read() != 0x03 || input.read() != 0x04) return BackupContent.DAMAGED_ZIP
            true
        }
    }
    if (zipMagic) {
        return try {
            ZipFile(snapshot).use { zip ->
                val manifest = zip.getEntry("manifest.json") ?: return BackupContent.DAMAGED_ZIP
                if (manifest.size !in 1..maxManifestBytes.toLong()) return BackupContent.DAMAGED_ZIP
                val bytes = DataInputStream(zip.getInputStream(manifest)).use { input ->
                    ByteArray(manifest.size.toInt()).also {
                        input.readFully(it)
                        if (input.read() != -1) return BackupContent.DAMAGED_ZIP
                    }
                }
                if (CRC32().apply { update(bytes) }.value != manifest.crc) return BackupContent.DAMAGED_ZIP
                val json = backupObject(bytes)
                if (json?.opt("format") == "simple-ledger-archive" && json.opt("version") == 1 &&
                    json.optJSONObject("ledger") != null && json.optJSONObject("merchantIcons") != null
                ) BackupContent.ZIP else BackupContent.DAMAGED_ZIP
            }
        } catch (_: IOException) {
            BackupContent.DAMAGED_ZIP
        }
    }

    if (snapshot.length() > maxJsonBytes) return BackupContent.UNSUPPORTED
    val json = backupObject(snapshot.readBytes())
    val version = json?.opt("version")
    return if (json?.opt("format") == "simple-ledger" && version is Int && version in 1..9) {
        BackupContent.LEGACY_JSON
    } else BackupContent.UNSUPPORTED
}

private fun backupObject(bytes: ByteArray): JSONObject? = try {
    val text = bytes.decodeToString(throwOnInvalidSequence = true)
    if ('\u0000' in text || !text.trimStart().startsWith('{')) null
    else {
        val tokens = JSONTokener(text)
        val json = JSONObject(tokens)
        json.takeIf { tokens.nextClean() == '\u0000' }
    }
} catch (_: IOException) {
    null
} catch (_: JSONException) {
    null
}
