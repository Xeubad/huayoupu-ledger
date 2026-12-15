package net.ankio.ledger.ui

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.awaitCancellation
import com.google.gson.Gson
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.Base64

class UpdateManifestTest {
    private val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val channel = UpdateChannel("Xeubad/huayoupu-ledger")
    private val now = Instant.parse("2026-12-15T00:00:00Z")
    private val assetPath = "/github-production-release-asset/12345/opaque_Object-2026.12"
    private fun details(pathJson: String = Gson().toJson(assetPath), notesJson: String = Gson().toJson("修复更新\n拾账")) =
        ",\"assetPath\":$pathJson,\"releaseNotes\":$notesJson"
    private fun payload(sequence: Long = 21, version: Long = 20100000, signedDetails: String = details()) =
        """{"schemaVersion":1,"channel":"shizhang-stable","packageName":"asia.xeu.shizhang","sequence":$sequence,"versionCode":$version,"versionName":"2.1.0","tag":"v2.1.0","assetUrl":"${channel.assetPrefix}v2.1.0/Shizhang-2.1.0.apk","sizeBytes":123,"sha256":"${"a".repeat(64)}","expiresAt":"2026-12-30T00:00:00Z"$signedDetails}"""

    private fun envelope(payload: String, signed: String = payload): ByteArray {
        val signer = Signature.getInstance("SHA256withECDSA").apply {
            initSign(keys.private)
            update(signed.toByteArray())
        }
        val base64 = Base64.getEncoder()
        return """{"payload":"${base64.encodeToString(payload.toByteArray())}","signature":"${base64.encodeToString(signer.sign())}"}""".toByteArray()
    }

    @Test fun verifiesExactBytesAndRejectsChangedBytes() {
        val verifier = UpdateManifestVerifier(channel, keys.public.encoded)
        assertEquals(21L, verifier.verify(envelope(payload() + "\n"), now).manifest.sequence)
        assertThrows(UpdateTrustFailure::class.java) { verifier.verify(envelope(payload() + "\n", payload()), now) }
    }

    @Test fun rejectsDuplicateUnknownAndWrongTypeFields() {
        val verifier = UpdateManifestVerifier(channel, keys.public.encoded)
        for (invalid in listOf(payload().replace("\"sequence\":21", "\"sequence\":21,\"sequence\":21"),
            payload().replace("\"sequence\":21", "\"sequence\":\"21\""), payload().replace("\"sequence\":21", "\"sequence\":21,\"extra\":1"),
            payload().replace("\"sequence\":21", "\"sequence\":2.1e1"), payload().replace("/v2.1.0/", "/v2.0.0/"))) {
            assertThrows(UpdateTrustFailure::class.java) { verifier.verify(envelope(invalid), now) }
        }
    }

    @Test fun requiresSignedAssetPathAndPlainTextNotes() {
        val verifier = UpdateManifestVerifier(channel, keys.public.encoded)
        fun verify(fields: String) = verifier.verify(envelope(payload(signedDetails = fields)), now).manifest

        val valid = verify(details())
        assertEquals(assetPath, valid.assetPath)
        assertEquals("修复更新\n拾账", valid.releaseNotes)
        assertEquals(2000, verify(details(notesJson = Gson().toJson("🧾".repeat(1000)))).releaseNotes.length)
        for (invalid in listOf("", ",\"assetPath\":${Gson().toJson(assetPath)}", ",\"releaseNotes\":\"新版\"",
            details(pathJson = "123"), details(notesJson = "[]"), details(notesJson = "\"\\t\\n\""),
            details(notesJson = "\"\\uD800\""), details(notesJson = "\"a\\u0085\""),
            details(notesJson = Gson().toJson("🧾".repeat(1000) + "a"))) +
            listOf("https://release-assets.githubusercontent.com$assetPath", "${assetPath}?token=fixture", "$assetPath#x",
                assetPath.drop(1), assetPath.replaceAfterLast('/', ".."), assetPath.replaceAfterLast('/', "%61"),
                assetPath.replaceAfterLast('/', "a/b")).map { details(pathJson = Gson().toJson(it)) }) {
            assertThrows(UpdateTrustFailure::class.java) { verify(invalid) }
        }
    }

    @Test fun rejectsExpiredAndUnavailableKeys() {
        val bytes = envelope(payload())
        assertThrows(UpdateExpired::class.java) { UpdateManifestVerifier(channel, keys.public.encoded).verify(bytes, Instant.parse("2026-12-30T00:00:00Z")) }
        val missing = UpdateManifestVerifier(channel, null)
        assertFalse(missing.available)
        assertThrows(UpdateTrustFailure::class.java) { missing.verify(bytes, now) }
    }

    @Test fun checkpointRejectsRollbackAndEquivocation() {
        val verifier = UpdateManifestVerifier(channel, keys.public.encoded)
        val signed = verifier.verify(envelope(payload()), now)
        val checkpoint = signed.acceptAfter(null)
        assertEquals(checkpoint, verifier.verify(envelope(payload()), now).acceptAfter(checkpoint))
        for (rejected in listOf(payload(20), payload(22, 20000000), payload() + "\n")) {
            assertThrows(UpdateTrustFailure::class.java) { verifier.verify(envelope(rejected), now).acceptAfter(checkpoint) }
        }
    }

    @Test fun agreesWithReleaseSigningFixtures() {
        fun fixture(name: String) = checkNotNull(javaClass.getResourceAsStream("/update-manifest/$name")) {
            "缺少签发样例 $name"
        }.use { it.readBytes() }

        val fixtureNow = Instant.parse("2030-01-01T00:00:00Z")
        val verifier = UpdateManifestVerifier(UpdateChannel("ExampleOrg/synthetic-ledger"), fixture("test-public.der"))
        val verified = verifier.verify(fixture("valid.json"), fixtureNow)
        assertEquals("2.9.0", verified.manifest.versionName)
        assertEquals(11L, verified.manifest.sequence)
        assertEquals("/github-production-release-asset-2e65be/12345678/429bbafe-a72f-4dc4-821c-f1b4c77c69a5", verified.manifest.assetPath)
        assertEquals("合成发布说明\n修复示例问题。", verified.manifest.releaseNotes)
        val raw = fixture("payload.json")
        assertEquals(sha256Hex(java.security.MessageDigest.getInstance("SHA-256").digest(raw)), verified.payloadSha256)
        val checkpoint = verified.acceptAfter(null)
        for (name in listOf("tampered", "wrong-key", "invalid-der")) {
            assertThrows(name, UpdateTrustFailure::class.java) { verifier.verify(fixture("$name.json"), fixtureNow) }
        }
        assertThrows(UpdateExpired::class.java) { verifier.verify(fixture("expired.json"), fixtureNow) }
        for (name in listOf("sequence-rollback", "version-rollback", "same-sequence")) {
            assertThrows(name, UpdateTrustFailure::class.java) {
                verifier.verify(fixture("$name.json"), fixtureNow).acceptAfter(checkpoint)
            }
        }
    }

    @Test fun installationMustStillMatchTheLatestAcceptedManifest() {
        val verifier = UpdateManifestVerifier(channel, keys.public.encoded)
        val pending = verifier.verify(envelope(payload()), now)
        val newer = verifier.verify(envelope(payload(sequence = 22)), now).acceptAfter(pending.acceptAfter(null))
        pending.requireCurrent(pending.acceptAfter(null), now)
        assertThrows(UpdateTrustFailure::class.java) { pending.requireCurrent(newer, now) }
        assertThrows(UpdateTrustFailure::class.java) { pending.requireCurrent(null, now) }
        assertThrows(UpdateExpired::class.java) { pending.requireCurrent(pending.acceptAfter(null), pending.manifest.expiresAt) }
    }

    @Test fun signedEnvelopeRemainsAvailableForActivityStateWithoutSharingMutableBytes() {
        val verifier = UpdateManifestVerifier(channel, keys.public.encoded)
        val raw = envelope(payload())
        val verified = verifier.verify(raw.copyOf(), now)
        val recovered = verified.signedEnvelope()
        assertArrayEquals(raw, recovered)
        recovered.fill(0)
        assertArrayEquals(raw, verified.signedEnvelope())
    }

    @Test fun recoveredInstallRequiresSignedEnvelopeCheckpointHashAndSameNewApkIdentity() = runBlocking {
        val apk = "offline fixture".toByteArray()
        val directory = java.nio.file.Files.createTempDirectory("unit-install").toFile()
        val file = File.createTempFile("verified-", ".apk", directory).apply { writeBytes(apk) }
        val verifier = UpdateManifestVerifier(channel, keys.public.encoded)
        val raw = payload().replace("123", apk.size.toString())
            .replace("a".repeat(64), sha256Hex(MessageDigest.getInstance("SHA-256").digest(apk)))
        val signed = envelope(raw)
        val checkpoint = verifier.verify(signed, now).acceptAfter(null)
        val installed = ApkIdentity(UPDATE_PACKAGE, "2.0.0", 20000000, setOf("fixture-cert"))
        val replacement = ApkIdentity(UPDATE_PACKAGE, "2.1.0", 20100000, installed.signers)
        suspend fun restore(name: String = file.name, bytes: ByteArray = signed, previous: UpdateCheckpoint? = checkpoint,
            time: Instant = now, candidate: ApkIdentity = replacement, current: ApkIdentity = installed): UpdateInstallTarget {
            val pending = PendingUpdateInstall.from(name, bytes) ?: throw UpdateTrustFailure("待安装记录无效")
            return pending.restore(directory, verifier, { previous }, { time }, { current }, { candidate })
        }
        assertEquals(file.canonicalFile, restore().file)
        val invalid = listOf<suspend () -> UpdateInstallTarget>(
            { restore("../${file.name}") }, { restore(file.absolutePath) }, { restore("verified-missing.apk") },
            { restore(bytes = envelope(raw + "\n", raw)) }, { restore(previous = null) },
            { restore(previous = checkpoint.copy(sequence = checkpoint.sequence + 1)) },
            { restore(time = Instant.parse("2026-12-30T00:00:00Z")) },
            { restore(candidate = replacement.copy(signers = setOf("other-cert"))) },
            { restore(candidate = replacement.copy(versionCode = 20100001)) },
            { restore(current = replacement) }
        )
        for (attempt in invalid) assertTrue(runCatching { attempt() }.exceptionOrNull() is UpdateTrustFailure)
        file.writeBytes(ByteArray(apk.size))
        assertTrue(runCatching { restore() }.exceptionOrNull() is UpdateTrustFailure)
    }

    @Test fun recreatedActivityConsumesOnlyOnePermissionReturnAndCanClearThePendingInstall() {
        val pending = requireNotNull(PendingUpdateInstall.from("verified-123.apk", envelope(payload())))
        val original = UpdateInstallPermission().apply { begin(pending) }
        val saved = requireNotNull(original.snapshot())
        val recreated = UpdateInstallPermission().apply { restore(saved) }
        assertNull(recreated.takeIfReturned())
        recreated.returned()
        val secondRecreation = UpdateInstallPermission().apply { restore(requireNotNull(recreated.snapshot())) }
        assertSame(pending, secondRecreation.takeIfReturned())
        secondRecreation.returned()
        assertNull(secondRecreation.takeIfReturned())
        assertNull(secondRecreation.snapshot())
        recreated.clear()
        assertNull(recreated.takeIfReturned())
    }

    @Test fun skipsTransportForDisabledBuildOrMissingKeyAndTerminatesTrustFailures() = runBlocking {
        fun service(bytes: ByteArray, verified: (VerifiedUpdate) -> Unit = {}, key: ByteArray? = keys.public.encoded):
                Pair<UpdateCheckService, List<UpdateSource>> {
            val calls = mutableListOf<UpdateSource>()
            val transport = object : UpdateTransport {
                override suspend fun <T> read(request: UpdateRequest, block: suspend (UpdateResponse) -> T): T {
                    calls += request.source
                    return block(FakeUpdateResponse(200, bytes))
                }
            }
            return UpdateCheckService(UpdateSources({ UpdatePreference.ACCELERATE }, { 0L }, { now }), transport,
                UpdateManifestVerifier(channel, key), { now }, verified) to calls
        }

        val signed = envelope(payload())
        val (disabled, sandboxCalls) = service(signed)
        assertTrue(disabled.check(20000000, enabled = false, allowPrompt = true) is UpdateCheck.Unconfirmed)
        assertTrue(sandboxCalls.isEmpty())
        val (missingKey, noKeyCalls) = service(signed, key = null)
        assertTrue(missingKey.check(20000000, enabled = true, allowPrompt = true) is UpdateCheck.Unconfirmed)
        assertTrue(noKeyCalls.isEmpty())
        val (direct, directCalls) = service(signed)
        assertEquals(UpdateCheck.Latest, direct.check(20100000, enabled = true, allowPrompt = true))
        assertEquals(listOf(UpdateSource.GITHUB), directCalls)
        val (invalid, invalidCalls) = service(envelope(payload() + "\n", payload()))
        assertTrue(runCatching { invalid.check(20000000, true, true) }.exceptionOrNull() is UpdateTrustFailure)
        assertEquals(listOf(UpdateSource.GITHUB), invalidCalls)
        val (rollback, rollbackCalls) = service(signed, { it.acceptAfter(UpdateCheckpoint(22, "b".repeat(64), 20100000)) })
        assertTrue(runCatching { rollback.check(20000000, true, true) }.exceptionOrNull() is UpdateTrustFailure)
        assertEquals(listOf(UpdateSource.GITHUB), rollbackCalls)
    }

    @Test fun approvalContinuesSameCheckWithoutRepeatingFailedDirectRequest() = runBlocking {
        var route = UpdatePreference.UNDECIDED
        var prompts = 0
        val requests = mutableListOf<UpdateSource>()
        val signed = envelope(payload())
        val transport = object : UpdateTransport {
            override suspend fun <T> read(request: UpdateRequest, block: suspend (UpdateResponse) -> T): T {
                requests += request.source
                check(request.source == UpdateSource.GITHUB || route == UpdatePreference.ACCELERATE)
                return block(FakeUpdateResponse(if (request.source == UpdateSource.GITHUB) 503 else 200, signed))
            }
        }
        val service = UpdateCheckService(UpdateSources({ route }, { 0L }, { now }), transport,
            UpdateManifestVerifier(channel, keys.public.encoded), { now }, {})
        val result = service.check(20100000, enabled = true, allowPrompt = true, askAcceleration = {
            prompts++
            assertEquals(listOf(UpdateSource.GITHUB), requests)
            route = UpdatePreference.ACCELERATE
            true
        })
        assertEquals(1, prompts)
        assertTrue(result is UpdateCheck.Unconfirmed)
        assertEquals(UpdateSource.GITHUB, requests.first())
        assertFalse(UpdateSource.GITHUB in requests.drop(1))
        assertTrue(requests.drop(1).distinct().size in 1..2)
    }

    @Test fun missingOfficialChannelFinishesWithoutPromptProbeOrCheckpointWrite() = runBlocking {
        for (status in listOf(404, 410)) for (route in UpdatePreference.entries) {
            val requests = mutableListOf<UpdateSource>()
            val transport = object : UpdateTransport {
                override suspend fun <T> read(request: UpdateRequest, block: suspend (UpdateResponse) -> T): T {
                    requests += request.source
                    return block(FakeUpdateResponse(status, byteArrayOf()))
                }
            }
            val service = UpdateCheckService(UpdateSources({ route }, { 0L }, { now }), transport,
                UpdateManifestVerifier(channel, keys.public.encoded), { now }, { fail("不存在的清单不可推进检查点") })
            val result = service.check(20000000, true, true) { error("暂无渠道时不得请求授权") }
            assertEquals(UpdateCheck.NoChannel, result)
            assertEquals(listOf(UpdateSource.GITHUB), requests)
        }
    }

    @Test fun manifest429DoesNotSkipTheFirstApkDirectRequest() = runBlocking {
        val apk = "offline fixture".toByteArray()
        val verifier = UpdateManifestVerifier(channel, keys.public.encoded)
        val verified = verifier.verify(envelope(payload().replace("123", apk.size.toString())
            .replace("a".repeat(64), sha256Hex(MessageDigest.getInstance("SHA-256").digest(apk)))), now)
        var clock = 0L
        val sources = UpdateSources({ UpdatePreference.DIRECT_ONLY }, { clock }, { now })
        val requests = mutableListOf<UpdateRequest>()
        val transport = object : UpdateTransport {
            override suspend fun <T> read(request: UpdateRequest, block: suspend (UpdateResponse) -> T): T {
                requests += request
                if (request.resource == UpdateResource.Manifest) throw UpdateHttpFailure(429, "120")
                return block(FakeUpdateResponse(200, apk))
            }
        }
        val checks = UpdateCheckService(sources, transport, verifier, { now }, {})
        repeat(2) { assertTrue(checks.check(20000000, true, false) is UpdateCheck.Unconfirmed) }
        assertEquals(listOf(UpdateResource.Manifest), requests.map { it.resource })
        val file = File.createTempFile("unit-update", ".apk")
        UpdateDownload(sources, transport, { clock }, { now }).download(verified.manifest, file, null, { false })
        assertEquals(listOf(UpdateSource.GITHUB, UpdateSource.GITHUB), requests.map { it.source })
        assertArrayEquals(apk, file.readBytes())
        clock = 119_999
        checks.check(20000000, true, false)
        assertEquals(2, requests.size)
        clock++
        checks.check(20000000, true, false)
        assertEquals(3, requests.size)
    }

    @Test fun expiredAcceleratorManifestCannotConfirmLatestOrAdvanceCheckpoint() = runBlocking {
        val expired = envelope(payload().replace("2026-12-30", "2026-12-14"))
        val requests = mutableListOf<UpdateSource>()
        val transport = object : UpdateTransport {
            override suspend fun <T> read(request: UpdateRequest, block: suspend (UpdateResponse) -> T): T {
                requests += request.source
                return block(FakeUpdateResponse(if (request.source == UpdateSource.GITHUB) 503 else 200, expired))
            }
        }
        val service = UpdateCheckService(UpdateSources({ UpdatePreference.ACCELERATE }, { 0L }, { now }), transport,
            UpdateManifestVerifier(channel, keys.public.encoded), { now }, { fail("过期清单不可推进检查点") })
        val result = service.check(20100000, enabled = true, allowPrompt = false)
        assertTrue(result is UpdateCheck.Unconfirmed && result.reason.contains("已过期"))
        assertEquals(UpdateSource.GITHUB, requests.first())
        assertTrue(requests.drop(1).isNotEmpty())
    }

    @Test fun checkBudgetCancelsStalledTransferWithoutAnotherRequest() = runBlocking {
        val requests = mutableListOf<UpdateSource>()
        var closed = false
        val transport = object : UpdateTransport {
            override suspend fun <T> read(request: UpdateRequest, block: suspend (UpdateResponse) -> T): T {
                requests += request.source
                try { awaitCancellation() } finally { closed = true }
            }
        }
        val service = UpdateCheckService(UpdateSources({ UpdatePreference.ACCELERATE }, { 0L }, { now }), transport,
            UpdateManifestVerifier(channel, keys.public.encoded), { now }, { fail("未收到清单不可推进检查点") }, budgetMs = 50)
        val result = service.check(20000000, enabled = true, allowPrompt = false)
        assertTrue(result is UpdateCheck.Unconfirmed && result.reason.contains("超时"))
        assertEquals(listOf(UpdateSource.GITHUB), requests)
        assertTrue(closed)
    }
}
