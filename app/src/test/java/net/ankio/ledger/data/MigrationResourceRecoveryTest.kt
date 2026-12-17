package net.ankio.ledger.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MigrationResourceRecoveryTest {
    @get:Rule val folder = TemporaryFolder()

    private class Crash : Error()

    @Test fun lockedScreenshotGateSkipsPreferenceTablesAndImageCleanup() {
        val gate = MigrationGate()
        val image = folder.newFile().apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val refs = mutableSetOf("owner")
        val assets = mutableSetOf("asset")
        var days = 30
        gate.lock()
        assertNull(withScreenshotWrite(gate) {
            days = 7
            refs.clear()
            assets.clear()
            image.writeBytes(byteArrayOf(0))
        })
        assertEquals(30, days)
        assertEquals(setOf("owner"), refs)
        assertEquals(setOf("asset"), assets)
        assertArrayEquals(byteArrayOf(1, 2, 3), image.readBytes())
    }

    @Test fun configurationFaultPointSeparatesTheTwoDurableWrites() {
        var budget = false
        var popup = false
        val seen = mutableListOf<String>()
        assertThrows(Crash::class.java) {
            saveMigrationPreferences({ budget = true; true }, { popup = true; true }) {
                seen.add(it)
                if (it == "afterBudgetSaved") throw Crash()
            }
        }
        assertTrue(budget)
        assertFalse(popup)
        assertEquals(listOf("beforeBudgetSave", "afterBudgetSaved"), seen)
        saveMigrationPreferences({ budget = true; true }, { popup = true; true }, seen::add)
        assertTrue(popup)
        assertEquals(listOf("beforeBudgetSave", "afterBudgetSaved", "beforePopupSave", "afterPopupSaved"), seen.takeLast(4))
    }

    @Test fun ownersPublicationIsAtomic() {
        val batch = "a".repeat(64)
        val hash = "b".repeat(64)
        val intent = MigrationOwnerIntent("ledger:ledger.db:4:history:2", hash, true)
        for (phase in listOf("afterOwnerIntentCreated", "duringOwnerIntentWrite", "afterOwnerIntentSync", "afterOwnerIntentPublished")) {
            val root = folder.newFolder()
            val journal = MigrationJournal(root, "ledger.db", syncDirectory = {}, checkpoint = {
                if (it == phase) throw Crash()
            })
            assertThrows(Crash::class.java) { journal.publishOwner(batch, 4, 2, intent) }
            val published = phase == "afterOwnerIntentPublished"
            assertEquals(if (published) listOf(intent) else emptyList<MigrationOwnerIntent>(), journal.owners(batch))
            if (published) {
                val official = root.resolve("$batch/owners/4-2.intent")
                official.writeText(official.readText().replace(hash, "c".repeat(64)))
                assertThrows(Exception::class.java) { journal.owners(batch) }
                assertTrue(official.isFile)
                official.writeText(migrationSeal(JSONObject().put("batch", "c".repeat(64))
                    .put("owner", intent.owner).put("hash", hash).put("created", true)))
                assertThrows(Exception::class.java) { journal.owners(batch) }
            }
        }
    }

    @Test fun rollbackWithoutOwnerStillRemovesOwnedAsset() {
        val previous = MigrationScreenshotState(null, emptyMap(), null)
        val reference = MigrationScreenshotRef(123L, "HISTORY")
        val owner = "ledger:ledger.db:4"
        for (phase in listOf("afterScreenshotOwnerRemoved", "afterScreenshotFileRemoved", "afterScreenshotAssetRemoved")) {
            var actual = MigrationScreenshotState(3L, mapOf(owner to reference), 3L)
            fun cleanup(checkpoint: (String) -> Unit) = compensateMigrationScreenshot(
                previous, setOf(owner), { actual },
                { actual = actual.copy(refs = actual.refs - it) },
                { actual = actual.copy(fileBytes = null) },
                { actual = actual.copy(assetBytes = null) }, checkpoint)
            assertThrows(Crash::class.java) { cleanup { if (it == phase) throw Crash() } }
            assertFalse(actual.refs.containsKey(owner))
            cleanup {}
            assertEquals(previous, actual)
            cleanup { fail("重试不应重复删除") }
        }
    }

    @Test fun sharedScreenshotAndUnexpectedResourcesAreProtected() {
        val ref = MigrationScreenshotRef(123L, "HISTORY")
        val before = MigrationScreenshotState(3L, mapOf("task:existing" to ref), 3L)
        val newOwner = "ledger:ledger.db:4"
        var actual = before.copy(refs = before.refs + (newOwner to ref))
        fun cleanup() = compensateMigrationScreenshot(before, setOf(newOwner), { actual },
            { actual = actual.copy(refs = actual.refs - it) }, { fail("共享 JPEG 不得移除") },
            { fail("共享 assets 行不得移除") }) {}
        cleanup()
        assertEquals(before, actual)
        actual = before.copy(refs = before.refs + (newOwner to ref), assetBytes = null)
        assertThrows(IllegalStateException::class.java) { cleanup() }
        assertTrue(actual.refs.containsKey(newOwner))
        actual = before.copy(refs = before.refs + ("unknown" to ref))
        assertThrows(IllegalStateException::class.java) { cleanup() }
        assertTrue(actual.refs.containsKey("unknown"))
    }

    @Test fun inputSnapshotsUsePrivateNamespaceSeparateFromOrdinaryRestore() {
        val root = folder.newFolder()
        val ordinary = root.resolve("ordinary.zip").apply { writeText("synthetic ordinary restore") }
        val bytes = byteArrayOf(80, 75, 3, 4)
        val snapshot = ArchiveManifest.withArchive(bytes.inputStream(), root) {
            assertNotEquals(root.canonicalFile, checkNotNull(it.parentFile).canonicalFile)
            assertArrayEquals(bytes, it.readBytes())
            it
        }
        assertFalse(snapshot.exists())
        assertEquals("synthetic ordinary restore", ordinary.readText())
    }

    @Test fun orphanInputReapDoesNotTouchLiveLease() {
        val root = folder.newFolder()
        val bytes = byteArrayOf(80, 75, 3, 4)
        val batch = "a".repeat(64)
        for (phase in listOf("afterInputTempCreated", "duringInputWrite", "afterInputSync", "afterInputPublished")) {
            val cache = MigrationInputCache(root, checkpoint = { if (it == phase) throw Crash() })
            assertThrows(Crash::class.java) { cache.capture(bytes.inputStream(), SourceKind.ZIP) }
        }
        val cache = MigrationInputCache(root)
        val live = cache.capture(bytes.inputStream(), SourceKind.ZIP)
        val persisted = cache.capture(bytes.inputStream(), SourceKind.ZIP)
        persisted.bind(batch)
        persisted.close()
        val directory = live.file.parentFile!!
        val ordinary = directory.resolve("ordinary.zip").apply { writeText("synthetic") }
        cache.reap(setOf(persisted.attemptId))
        assertEquals(setOf(live.file.name, persisted.file.name, ordinary.name), directory.list()!!.toSet())
        cache.finish(persisted.attemptId, batch)
        cache.finish(persisted.attemptId, batch)
        assertFalse(persisted.file.exists())
        assertArrayEquals(bytes, live.file.readBytes())
        live.close()
        assertEquals(setOf(ordinary.name), directory.list()!!.toSet())
    }

    @Test fun failedPendingPrepareReleasesItsProvisionalInputBinding() {
        val cache = MigrationInputCache(folder.newFolder())
        val bytes = byteArrayOf(80, 75, 3, 4)
        val live = cache.capture(bytes.inputStream(), SourceKind.ZIP)
        live.bind("a".repeat(64))
        // prepare 失败，恢复没有读到持久化 pending，但选件仍被调用者持有。
        cache.reap(emptySet())
        assertArrayEquals(bytes, live.file.readBytes())
        live.close()
        assertFalse(live.file.exists())
    }
}
