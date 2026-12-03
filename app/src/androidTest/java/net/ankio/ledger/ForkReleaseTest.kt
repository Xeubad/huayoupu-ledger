package net.ankio.ledger

import net.ankio.ledger.ui.ForkRelease
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ForkReleaseTest {
    private fun release() = JSONObject()
        .put("package", "net.ankio.ledger")
        .put("abi", "arm64-v8a")
        .put("signed", true)
        .put("version", "0.5.115-v6")
        .put("versionCode", 122)
        .put("filename", "huayoupu-0.5.115-v6-arm64-v8a.apk")
        .put("sha256", "a".repeat(64))

    @Test fun acceptsMatchingSignedForkRelease() {
        val update = ForkRelease.parse(release(), "net.ankio.ledger")
        assertEquals(122L, update.code)
        assertEquals("huayoupu-0.5.115-v6-arm64-v8a.apk", update.filename)
    }

    @Test fun rejectsOfficialUnsignedAndUnexpectedAssets() {
        for ((field, value) in mapOf(
            "version" to "0.5.115-v6-fork", "signed" to false, "abi" to "x86_64",
            "package" to "different.app", "filename" to "../elsewhere.apk", "sha256" to "abc"
        )) {
            assertTrue(field, runCatching {
                ForkRelease.parse(release().put(field, value), "net.ankio.ledger")
            }.isFailure)
        }
    }

    @Test fun releaseNotesAreBestEffort() {
        val parsed = ForkRelease.parse(
            release().put("notes", JSONArray().put("第一条").put(2).put(" ").put("第二条")),
            "net.ankio.ledger"
        )
        assertEquals(listOf("第一条", "第二条"), parsed.notes)

        // 缺字段、类型不对都不能影响更新本身。
        assertEquals(emptyList<String>(), ForkRelease.parse(release(), "net.ankio.ledger").notes)
        assertEquals(emptyList<String>(), ForkRelease.parse(release().put("notes", "纯文本"), "net.ankio.ledger").notes)

        val capped = ForkRelease.parse(
            release().put("notes", JSONArray().apply { repeat(8) { put("第${it + 1}条") } }),
            "net.ankio.ledger"
        )
        assertEquals(6, capped.notes.size)
    }
}
