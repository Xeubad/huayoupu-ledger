package net.ankio.ledger.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.util.concurrent.CancellationException
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BackupDiscoveryTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test fun accessLimitsIncludeInvalidRowsAndDirectories() {
        val downloads = RowProbe(listOf(null, file("ignored.csv")) + List(160) { file("download-$it.zip", time = it.toLong()) })
        val root = RowProbe(listOf(directory("inner"), null) + List(118) { file("root-$it.zip", DiscoverySource.SAF_TREE) })
        val inner = RowProbe(List(120) { file("inner-$it.zip", DiscoverySource.SAF_TREE) })
        val result = scanBackupMetadata({}, { true }, downloads::read, {
            scanDiscoveryTree("root", {}, {}) { id, limit ->
                mapOf("root" to root, "inner" to inner).getValue(id).read(limit)
            }
        })

        assertTrue(result.oldAppVisible)
        assertEquals(150, downloads.moves)
        assertEquals(120, root.rowsRead)
        assertEquals(30, inner.moves)
        assertEquals(150, root.rowsRead + inner.rowsRead)
        assertEquals(300, downloads.rowsRead + root.rowsRead + inner.rowsRead)
        assertEquals(30, result.rows.size)
        assertEquals("download-147.zip", result.rows.first().displayName)
        assertEquals(emptySet<DiscoverySource>(), result.unavailableSources)
    }

    @Test fun treeDepthThreeDirectoriesAreNotOpenedAndCyclesAreSkipped() {
        val tree = mapOf(
            "root" to listOf(directory("d1"), directory("d1")),
            "d1" to listOf(directory("d2"), directory("root")),
            "d2" to listOf(directory("d3"), file("at-depth-3.zip", DiscoverySource.SAF_TREE))
        )
        val visited = mutableListOf<String>()
        val found = scanDiscoveryTree("root", {}, {}) { directory, limit ->
            visited += directory
            RowProbe(tree.getValue(directory)).read(limit)
        }

        assertEquals(listOf("root", "d1", "d2"), visited)
        assertEquals(listOf("at-depth-3.zip"), found.map { it.displayName })
    }

    @Test fun deduplicatesByUriAndSortsKnownTimesThenNamesAndUris() {
        val download = file("same.ZIP", time = 12, id = "content://example/z")
        val tree = listOf(
            download.copy(source = DiscoverySource.SAF_TREE, modifiedAt = 100),
            file("same.ZIP", DiscoverySource.SAF_TREE, 12, "content://example/a"),
            file("a.json", DiscoverySource.SAF_TREE, 12),
            file("renamed.bin", DiscoverySource.SAF_TREE, 25).copy(mimeType = "application/zip"),
            file("a.zip", DiscoverySource.SAF_TREE),
            file("legacy.csv", DiscoverySource.SAF_TREE),
            file("unknown", DiscoverySource.SAF_TREE).copy(displayName = null)
        )
        val result = scanBackupMetadata({}, { true }, { listOf(download) }, { tree })

        assertEquals(listOf("renamed.bin", "a.json", "same.ZIP", "same.ZIP", "a.zip"), result.rows.map { it.displayName })
        assertEquals(listOf("content://example/a", "content://example/z"), result.rows.filter { it.displayName == "same.ZIP" }.map { it.id })
        assertEquals(download, result.rows.single { it.id == download.id })
    }

    @Test fun revokedTreeDiscardsPreviouslyReadRowsAndKeepsDownloads() {
        var authorized = true
        val visited = mutableListOf<String>()
        val download = file("download.zip")
        val result = scanBackupMetadata({}, { true }, { listOf(download) }, {
            scanDiscoveryTree("root", {}, { if (!authorized) throw SecurityException("revoked") }) { id, _ ->
                visited += id
                authorized = false
                listOf(file("stale.zip", DiscoverySource.SAF_TREE), directory("unread-child"))
            }
        })

        assertEquals(listOf("root"), visited)
        assertEquals(setOf(DiscoverySource.SAF_TREE), result.unavailableSources)
        assertEquals(listOf(download), result.rows)
    }

    @Test fun checksAuthorizationAfterLastDirectory() {
        var authorized = true
        val result = scanBackupMetadata({}, { true }, { emptyList() }, {
            scanDiscoveryTree("root", {}, { if (!authorized) throw SecurityException("revoked") }) { _, _ ->
                authorized = false
                listOf(file("stale.zip", DiscoverySource.SAF_TREE))
            }
        })

        assertTrue(result.rows.isEmpty())
        assertEquals(setOf(DiscoverySource.SAF_TREE), result.unavailableSources)
    }

    @Test fun packageLookupFailureAndMissingPackageShareSameFallback() {
        val failures = scanBackupMetadata<String>({}, { throw SecurityException("hidden") }, { error("offline provider") }, null)
        val missing = scanBackupMetadata<String>({}, { false }, { error("offline provider") }, null)

        assertEquals(missing, failures)
        assertFalse(missing.oldAppVisible)
        assertTrue(missing.rows.isEmpty())
        assertEquals(setOf(DiscoverySource.DOWNLOADS), missing.unavailableSources)
    }

    @Test fun cancellationPreventsPublishingRowsOrQueryingNextSource() {
        val cancellation = CancellationException("obsolete scan")
        var canceled = false
        var treeVisited = false
        val error = assertThrows(CancellationException::class.java) {
            scanBackupMetadata({ if (canceled) throw cancellation }, { true }, {
                canceled = true
                listOf(file("late.zip"))
            }, {
                treeVisited = true
                emptyList()
            })
        }

        assertSame(cancellation, error)
        assertFalse(treeVisited)
    }

    @Test fun standardStorageProviderRejectsBlockedRootsAndPrivatePaths() {
        val external = "com.android.externalstorage.documents"
        val downloads = "com.android.providers.downloads.documents"
        assertFalse(isAllowedDiscoveryDocument(external, "primary:"))
        assertFalse(isAllowedDiscoveryDocument(external, "primary:Download"))
        assertFalse(isAllowedDiscoveryDocument(external, "primary:Android/DATA/net.ankio.ledger"))
        assertFalse(isAllowedDiscoveryDocument(external, "primary:Android/obb/net.ankio.ledger"))
        assertFalse(isAllowedDiscoveryDocument(downloads, "downloads"))
        assertFalse(isAllowedDiscoveryDocument(downloads, "raw:/data/user/0/net.ankio.ledger"))
        assertFalse(isAllowedDiscoveryDocument(downloads, "raw:/storage/emulated/0/Download"))
        assertFalse(isAllowedDiscoveryDocument(external, "primary:Download/../Android/data"))
        assertTrue(isAllowedDiscoveryDocument(external, "primary:Download/Backups"))
        assertTrue(isAllowedDiscoveryDocument(downloads, "raw:/storage/emulated/0/Download/Backups"))
        assertTrue(isAllowedDiscoveryDocument("test.provider", "opaque-id"))
    }

    @Test fun opensSelectedBodyOnceIncludingUnsupportedOrDamagedInputs() {
        val validZip = zipWithManifest(validManifest)
        val inputs = listOf(
            Triple("renamed.dat", validZip, BackupContent.ZIP),
            Triple("truncated.zip", validZip.copyOf(validZip.size - 10), BackupContent.DAMAGED_ZIP),
            Triple("bad.zip", zipWithManifest("{}"), BackupContent.DAMAGED_ZIP),
            Triple("bad-crc.zip", corruptManifestCrc(validZip), BackupContent.DAMAGED_ZIP),
            Triple("no-manifest.zip", zipWithManifest(validManifest, "wrong-name.json"), BackupContent.DAMAGED_ZIP),
            Triple("fake.zip", "foo".toByteArray(), BackupContent.UNSUPPORTED),
            Triple("report.csv", "a,b,c".toByteArray(), BackupContent.UNSUPPORTED),
            Triple("ledger.db", "SQLite format 3\u0000".toByteArray(), BackupContent.UNSUPPORTED),
            Triple("old-bills.dat", """{"format":"simple-ledger","version":9}""".toByteArray(), BackupContent.LEGACY_JSON),
            Triple("bare-v10.json", """{"format":"simple-ledger","version":10}""".toByteArray(), BackupContent.UNSUPPORTED)
        )
        var opens = 0
        var closes = 0
        val scan = scanBackupMetadata({}, { true }, { listOf(file("candidate.zip")) }, null)
        assertEquals(1, scan.rows.size)
        assertEquals(0, opens)

        for ((name, bytes, expected) in inputs) {
            val snapshot = temporaryFolder.newFile(name)
            val result = withSelectedBackupStream({
                opens++
                object : ByteArrayInputStream(bytes) {
                    override fun close() { closes++ }
                }
            }) { input ->
                snapshot.outputStream().use { input.copyTo(it) }
                classifyBackupSnapshot(snapshot, 1024, 1024)
            }
            assertEquals(name, expected, result)
        }
        assertEquals(inputs.size, opens)
        assertEquals(opens, closes)
    }

    @Test fun lostSelectedUriIsNotRetriedAndLeavesReadCallbackUnused() {
        var opens = 0
        var reads = 0
        assertThrows(SecurityException::class.java) {
            withSelectedBackupStream({ opens++; throw SecurityException("revoked") }) { reads++ }
        }
        assertThrows(FileNotFoundException::class.java) {
            withSelectedBackupStream({ opens++; null }) { reads++ }
        }
        assertEquals(2, opens)
        assertEquals(0, reads)
    }

    @Test fun sizeLimitsAndInvalidUtf8AreRejected() {
        val snapshot = temporaryFolder.newFile()
        snapshot.writeBytes(zipWithManifest(validManifest))
        assertEquals(BackupContent.DAMAGED_ZIP, classifyBackupSnapshot(snapshot, validManifest.length - 1, 1024))
        snapshot.writeText("""{"format":"simple-ledger","version":9}""")
        assertEquals(BackupContent.UNSUPPORTED, classifyBackupSnapshot(snapshot, 1024, snapshot.length().toInt() - 1))
        snapshot.writeBytes("""{"format":"simple-ledger","version":9,"invalid":""".toByteArray() + byteArrayOf(0xc3.toByte()) + "\"}".toByteArray())
        assertEquals(BackupContent.UNSUPPORTED, classifyBackupSnapshot(snapshot, 1024, 1024))
    }

    private class RowProbe(private val rows: List<DiscoveryEntry<String>?>) {
        var moves = 0
            private set
        var rowsRead = 0
            private set

        fun read(limit: Int): List<DiscoveryEntry<String>?> {
            val iterator = rows.iterator()
            return readDiscoveryPage(limit, {}, { moves++; iterator.hasNext() }, {
                rowsRead++
                iterator.next()
            })
        }
    }

    private fun file(name: String, source: DiscoverySource = DiscoverySource.DOWNLOADS, time: Long? = null, id: String = name) =
        DiscoveryEntry(id, name, null, time, null, source)

    private fun directory(id: String) = DiscoveryEntry(id, id, null, null, null, DiscoverySource.SAF_TREE, directory = true)

    private fun zipWithManifest(text: String, name: String = "manifest.json"): ByteArray {
        val bytes = text.toByteArray()
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry(name).apply {
                method = ZipEntry.STORED
                size = bytes.size.toLong()
                crc = CRC32().apply { update(bytes) }.value
            })
            zip.write(bytes)
            zip.closeEntry()
        }
        return output.toByteArray()
    }

    private fun corruptManifestCrc(zip: ByteArray): ByteArray = zip.copyOf().apply {
        val offset = 30 + "manifest.json".length
        check(this[offset] == '{'.code.toByte())
        this[offset] = ' '.code.toByte()
    }

    private companion object {
        const val validManifest = """{"format":"simple-ledger-archive","version":1,"ledger":{},"merchantIcons":{}}"""
    }
}
