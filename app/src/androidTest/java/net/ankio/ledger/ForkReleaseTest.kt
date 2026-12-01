package net.ankio.ledger

import net.ankio.ledger.ui.ForkRelease
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ForkReleaseTest {
    private fun release() = JSONObject()
        .put("package", "net.ankio.ledger")
        .put("abi", "arm64-v8a")
        .put("signed", true)
        .put("version", "0.5.116-v6-fork")
        .put("versionCode", 122)
        .put("filename", "huayoupu-0.5.116-v6-fork-arm64-v8a.apk")
        .put("sha256", "a".repeat(64))

    @Test fun acceptsMatchingSignedForkRelease() {
        val update = ForkRelease.parse(release(), "net.ankio.ledger")
        assertEquals(122L, update.code)
        assertEquals("huayoupu-0.5.116-v6-fork-arm64-v8a.apk", update.filename)
    }

    @Test fun rejectsOfficialUnsignedAndUnexpectedAssets() {
        for ((field, value) in mapOf(
            "version" to "0.5.116-v6", "signed" to false, "abi" to "x86_64",
            "package" to "different.app", "filename" to "../elsewhere.apk", "sha256" to "abc"
        )) {
            assertTrue(field, runCatching {
                ForkRelease.parse(release().put(field, value), "net.ankio.ledger")
            }.isFailure)
        }
    }
}
