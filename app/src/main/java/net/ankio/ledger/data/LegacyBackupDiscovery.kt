package net.ankio.ledger.data

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.Process
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.io.File
import java.io.InputStream

interface BackupDiscovery {
    /** 在后台扫描元数据。取消时抛出 [OperationCanceledException]。 */
    fun scan(tree: Uri?, cancel: CancellationSignal): DiscoveryState
}

data class BackupCandidate(
    val uri: Uri,
    val displayName: String,
    val modifiedAt: Long?,
    val size: Long?,
    val source: DiscoverySource
)

data class DiscoveryState(
    val oldAppVisible: Boolean,
    val rows: List<BackupCandidate>,
    val unavailableSources: Set<DiscoverySource>
)

class LegacyBackupDiscovery(private val context: Context) : BackupDiscovery {
    private val resolver = context.contentResolver

    override fun scan(tree: Uri?, cancel: CancellationSignal): DiscoveryState {
        val result = scanBackupMetadata(
            checkCanceled = cancel::throwIfCanceled,
            isLegacyPackageVisible = ::isLegacyAppVisible,
            readDownloads = { limit -> queryDownloads(limit, cancel) },
            readTree = tree?.let { { queryTree(it, cancel) } },
            onSourceError = { if (it is OperationCanceledException) throw it }
        )
        return DiscoveryState(result.oldAppVisible, result.rows.map {
            BackupCandidate(it.id, checkNotNull(it.displayName), it.modifiedAt, it.size, it.source)
        }, result.unavailableSources)
    }

    /** 用户选择后打开一次原始 URI。调用方在 [read] 内执行受限暂存，并处理过期授权。 */
    fun <T> readSelected(uri: Uri, read: (InputStream) -> T): T {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT)
        return withSelectedBackupStream({ resolver.openInputStream(uri) }, read)
    }

    /** 仅核验调用方已暂存的私有快照，不访问提供程序。 */
    fun classifySnapshot(snapshot: File): BackupContent =
        classifyBackupSnapshot(snapshot, LedgerArchive.MAX_MANIFEST_BYTES, LedgerBackup.MAX_BYTES)

    private fun isLegacyAppVisible(): Boolean = try {
        if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageInfo(LEGACY_PACKAGE, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(LEGACY_PACKAGE, 0)
        }
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    private fun queryDownloads(limit: Int, cancel: CancellationSignal): List<DiscoveryEntry<Uri>?> {
        val uri = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val args = Bundle().apply {
            putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
            putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS,
                arrayOf(MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns._ID))
            putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
        }
        return query(uri, DOWNLOADS_COLUMNS, args, cancel).use { cursor ->
            readDiscoveryPage(limit, cancel::throwIfCanceled, cursor::moveToNext) {
                val id = cursor.long(MediaStore.MediaColumns._ID)
                if (id == null || !isPublicDiscoveryPath(cursor.text(MediaStore.MediaColumns.RELATIVE_PATH))) {
                    null
                } else DiscoveryEntry(
                    id = ContentUris.withAppendedId(uri, id),
                    displayName = cursor.text(MediaStore.MediaColumns.DISPLAY_NAME),
                    mimeType = cursor.text(MediaStore.MediaColumns.MIME_TYPE),
                    modifiedAt = cursor.long(MediaStore.MediaColumns.DATE_MODIFIED)
                        ?.takeIf { it in 1..Long.MAX_VALUE / 1000 }?.times(1000),
                    size = cursor.long(MediaStore.MediaColumns.SIZE)?.takeIf { it >= 0 },
                    source = DiscoverySource.DOWNLOADS
                )
            }
        }
    }

    private fun queryTree(tree: Uri, cancel: CancellationSignal): List<DiscoveryEntry<Uri>> {
        require(tree.scheme == ContentResolver.SCHEME_CONTENT && DocumentsContract.isTreeUri(tree))
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val authority = requireNotNull(tree.authority)
        require(isAllowedDiscoveryDocument(authority, rootId))
        val grantUri = DocumentsContract.buildTreeDocumentUri(authority, rootId)
        val root = DocumentsContract.buildDocumentUriUsingTree(grantUri, rootId)
        return scanDiscoveryTree(root, cancel::throwIfCanceled, { requireTreeReadAccess(grantUri) }) { parent, limit ->
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(grantUri, DocumentsContract.getDocumentId(parent))
            query(children, TREE_COLUMNS, null, cancel).use { cursor ->
                readDiscoveryPage(limit, cancel::throwIfCanceled, cursor::moveToNext) {
                    val id = cursor.text(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    if (id.isNullOrBlank() || !isAllowedDiscoveryDocument(authority, id)) {
                        null
                    } else {
                        val mime = cursor.text(DocumentsContract.Document.COLUMN_MIME_TYPE)
                        DiscoveryEntry(
                            id = DocumentsContract.buildDocumentUriUsingTree(grantUri, id),
                            displayName = cursor.text(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                            mimeType = mime,
                            modifiedAt = cursor.long(DocumentsContract.Document.COLUMN_LAST_MODIFIED)?.takeIf { it > 0 },
                            size = cursor.long(DocumentsContract.Document.COLUMN_SIZE)?.takeIf { it >= 0 },
                            source = DiscoverySource.SAF_TREE,
                            directory = mime == DocumentsContract.Document.MIME_TYPE_DIR
                        )
                    }
                }
            }
        }
    }

    private fun requireTreeReadAccess(tree: Uri) {
        if (context.checkUriPermission(tree, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) !=
            PackageManager.PERMISSION_GRANTED
        ) throw SecurityException("备份目录读取授权不可用")
    }

    private fun query(uri: Uri, columns: Array<String>, args: Bundle?, cancel: CancellationSignal): Cursor =
        resolver.query(uri, columns, args, cancel) ?: error("内容提供程序未返回查询结果")

    private fun Cursor.text(column: String): String? {
        val index = getColumnIndex(column)
        return if (index >= 0 && !isNull(index)) getString(index) else null
    }

    private fun Cursor.long(column: String): Long? {
        val index = getColumnIndex(column)
        return if (index >= 0 && !isNull(index)) getLong(index) else null
    }

    private companion object {
        const val LEGACY_PACKAGE = "net.ankio.ledger"
        val DOWNLOADS_COLUMNS = arrayOf(
            MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.RELATIVE_PATH
        )
        val TREE_COLUMNS = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
    }
}
