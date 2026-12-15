package net.ankio.ledger.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile

internal object MigrationFixtures {
    private fun resource(name: String) = requireNotNull(javaClass.getResourceAsStream("/migration-fixtures/$name")) {
        "缺少迁移测试资源 $name"
    }

    private val zipDirectory by lazy {
        Files.createTempDirectory("ledger-migration-fixtures").toFile().apply { deleteOnExit() }
    }
    private val archives = mutableMapOf<String, File>()
    val cases = resource("acceptance.json").bufferedReader().use { JSONObject(it.readText()) }
    val targets = resource("targets.json").bufferedReader().use { JSONObject(it.readText()) }

    @Synchronized
    fun zip(name: String): File = archives.getOrPut(name) {
        resource("zip/$name.zip").use { input ->
            zipDirectory.resolve("$name.zip").apply {
                deleteOnExit()
                outputStream().use { input.copyTo(it) }
            }
        }
    }

    fun preview(name: String, space: Long = Long.MAX_VALUE) = inspect(zip(name), space)
    fun inspect(file: File, space: Long = Long.MAX_VALUE) = ArchiveManifest.inspectZip(file, space) {
        requireNotNull(javax.imageio.ImageIO.read(it.inputStream()))
    }
    fun source(name: String) = ZipFile(zip(name)).use { zip ->
        JSONObject(zip.getInputStream(zip.getEntry("manifest.json")).reader().readText()).getJSONObject("ledger")
    }
}

class ArchiveManifestTest {
    @Test(expected = IllegalArgumentException::class)
    fun rejectUnknownNestedField() {
        val ledger = MigrationFixtures.source("candidate10")
        ledger.rows("records").first().put("unrecognizedSetting", true)
        ArchiveManifest.validateV10Fields(ledger)
    }

    @Test fun roundTripV10() {
        val source = MigrationFixtures.preview("candidate10")
        assertEquals(emptyList<String>(), source.issues)
        val file = File.createTempFile("synthetic-v10", ".zip")
        ZipFile(MigrationFixtures.zip("candidate10")).use { input ->
            file.outputStream().use { out ->
                ArchiveManifest.writeV10(source, out) { input.getInputStream(input.getEntry(it)).readBytes() }
            }
        }
        val decoded = MigrationFixtures.inspect(file)
        assertEquals(emptyList<String>(), decoded.issues)
        assertEquals(canonicalJson(source.manifest()), canonicalJson(decoded.manifest()))
    }

    @Test fun allArchives() {
        for (case in MigrationFixtures.cases.rows("inspect")) {
            val id = case.getString("id")
            val expected = case.getJSONObject("expect")
            val actual = MigrationFixtures.preview(case.getString("source"), case.getJSONObject("inputs").optLong("freeBytes", Long.MAX_VALUE))
            assertEquals("$id ${actual.issues}", expected.optBoolean("blocked"), actual.issues.isNotEmpty())
            if (expected.has("field")) assertEquals(id, expected.getString("issue"), actual.sections[expected.getString("field")])
            if (actual.issues.isNotEmpty()) continue
            for ((key, status) in mapOf("missing" to "MISSING", "present" to "PRESENT")) {
                val names = expected.optJSONArray(key) ?: continue
                for (i in 0 until names.length()) assertEquals(id, status, actual.sections[names.getString(i)])
            }
            expected.optJSONObject("recordTotals")?.let { totals ->
                assertEquals(id, totals.namesSet(), actual.counts.keys)
                for (key in totals.keys()) {
                    val pair = totals.getJSONArray(key)
                    assertEquals(id, MigrationTotal(pair.getInt(0), pair.getLong(1)), actual.counts[key])
                }
            }
            if (expected.has("assetCents")) assertEquals(id, expected.opt("assetCents").takeUnless { it == JSONObject.NULL }?.toString(), actual.assets["ASSET"]?.toString())
            if (expected.has("media")) {
                assertEquals(2, actual.attachmentManifest.size)
                assertEquals(3, actual.attachmentManifest.sumOf { it.references })
                assertEquals(7000L, actual.refunds["net"])
                assertEquals(-4000L, actual.transfers["to"])
            }
            assertEquals(id, expected.optInt("duplicateRecords"), actual.duplicateRecords)
            assertTrue(actual.sourceHash.length == 64)
        }
    }
}
