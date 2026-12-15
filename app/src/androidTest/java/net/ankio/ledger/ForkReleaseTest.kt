package net.ankio.ledger

import net.ankio.ledger.ui.UpdateChannel
import net.ankio.ledger.ui.UpdateManifestVerifier
import net.ankio.ledger.ui.UpdateTrustFailure
import org.json.JSONObject
import org.junit.Assert.assertThrows
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.time.Instant

class ForkReleaseTest {
    private fun release() = JSONObject()
        .put("package", "net.ankio.ledger")
        .put("abi", "arm64-v8a")
        .put("signed", true)
        .put("version", "0.5.115-v6")
        .put("versionCode", 122)
        .put("filename", "huayoupu-0.5.115-v6-arm64-v8a.apk")
        .put("sha256", "a".repeat(64))

    @Test fun legacyMetadataCannotReachTheSignedChannel() {
        val key = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair().public.encoded
        val verifier = UpdateManifestVerifier(UpdateChannel("test-owner/test-repo"), key)
        assertThrows(UpdateTrustFailure::class.java) {
            verifier.verify(release().toString().toByteArray(), Instant.now())
        }
    }
}
