package net.ankio.ledger.ui

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant

class UpdateDownloadTest {
    private val now = Instant.parse("2026-12-15T00:00:00Z")
    private val channel = UpdateChannel("Xeubad/huayoupu-ledger")
    private val apk = "synthetic apk data".toByteArray()
    private val manifest = UpdateManifest(1, 20100000, "2.1.0", "v2.1.0",
        "${channel.assetPrefix}v2.1.0/Shizhang.apk", "/github-production-release-asset/1/synthetic", "Shizhang.apk", apk.size.toLong(),
        sha256Hex(MessageDigest.getInstance("SHA-256").digest(apk)), now.plusSeconds(600), "拾账更新")

    @Test fun downloadEstimateExcludesPriorBytesAndExpiresWhenStalled() {
        val rate = UpdateDownloadRate(10_000)
        rate.record(100, 4_000, restarted = true)
        assertNull(rate.estimate(100))
        rate.record(600, 4_500, restarted = false)
        assertNull(rate.estimate(600))
        rate.record(1_100, 5_000, restarted = false)
        assertEquals(UpdateDownloadEstimate(1_000, 5), rate.estimate(4_099))
        assertNull(rate.estimate(4_100))

        rate.record(4_200, 5_000, restarted = true)
        assertNull(rate.estimate(4_200))
        rate.record(5_200, 5_600, restarted = false)
        assertEquals(UpdateDownloadEstimate(600, 8), rate.estimate(5_200))
        rate.record(5_300, 0, restarted = false)
        assertNull(rate.estimate(5_300))
        rate.record(6_300, 10_000, restarted = false)
        assertNull(rate.estimate(6_300))
    }

    @Test fun resumesOnlyWithMatchingStrongValidatorAndFullRange() {
        val checkpoint = PartialUpdate(5, "\"asset\"")
        assertEquals(ResumeDecision.APPEND, resumeDecision(checkpoint, 206, "\"asset\"", "bytes 5-17/18", 18))
        assertEquals(ResumeDecision.RESTART_BODY, resumeDecision(checkpoint, 200, "\"other\"", null, 18))
        for ((tag, range) in listOf(null to "bytes 5-17/18", "W/\"asset\"" to "bytes 5-17/18",
            "\"other\"" to "bytes 5-17/18", "\"asset\"" to "bytes 4-17/18", "\"asset\"" to "bytes 5-16/18",
            "\"asset\"" to "bytes 5-17/19")) {
            assertEquals(ResumeDecision.REOPEN, resumeDecision(checkpoint, 206, tag, range, 18))
        }
    }

    @Test fun transferRestartsFromZeroOnInvalidRangeAndVerifiesCompleteHash() = runBlocking {
        val transfer = mutableListOf<Triple<UpdateSource, Long, String?>>()
        val transport = object : UpdateTransport {
            override suspend fun <T> read(request: UpdateRequest, block: suspend (UpdateResponse) -> T): T {
                transfer.add(Triple(request.source, request.offset, request.ifRange))
                val response = when {
                    request.probe -> FakeUpdateResponse(206, apk, range = "bytes 0-${apk.lastIndex}/${apk.size}")
                    request.source == UpdateSource.GITHUB -> FakeUpdateResponse(200, apk, "\"asset\"", breakAfter = 5)
                    request.offset > 0 -> FakeUpdateResponse(206, apk, "\"other\"", "bytes 5-17/18")
                    else -> FakeUpdateResponse(200, apk, "\"other\"")
                }
                return block(response)
            }
        }
        val file = File.createTempFile("unit-update", ".apk")
        val sources = UpdateSources({ UpdatePreference.ACCELERATE }, { 1L }, { now })
        val result = UpdateDownload(sources, transport, { 1L }, { now }).download(manifest, file, null, { false })
        assertEquals(file, result)
        assertArrayEquals(apk, file.readBytes())
        assertEquals(UpdateSource.GITHUB, transfer.first().first)
        assertTrue(transfer.any { it.second == 5L && it.third == "\"asset\"" })
        assertEquals(0L, transfer.last().second)
    }

    @Test fun invalidApkIdentityIsRejected() {
        val installed = ApkIdentity(UPDATE_PACKAGE, "2.0.0", 20000000, setOf("test-cert"))
        val updated = ApkIdentity(UPDATE_PACKAGE, "2.1.0", 20100000, setOf("test-cert"))
        assertTrue(matchesUpdateApk(manifest, installed, updated))
        assertFalse(matchesUpdateApk(manifest, installed, updated.copy(signers = setOf("other-cert"))))
        assertFalse(matchesUpdateApk(manifest, installed, updated.copy(packageName = "$UPDATE_PACKAGE.deviceqa")))
        assertFalse(matchesUpdateApk(manifest, installed, updated.copy(versionName = "2.0.0")))
        assertFalse(matchesUpdateApk(manifest, updated, updated))
    }

    @Test fun slowDirectDownloadKeepsReceivingBytesWhileWaitingForConsent() = runBlocking {
        var elapsed = 0L
        val asked = CompletableDeferred<Unit>()
        val transport = object : UpdateTransport {
            override suspend fun <T> read(request: UpdateRequest, block: suspend (UpdateResponse) -> T): T {
                assertEquals(UpdateSource.GITHUB, request.source)
                val fixture = FakeUpdateResponse(200, apk, "\"asset\"")
                return block(object : UpdateResponse by fixture {
                    override suspend fun read(buffer: ByteArray, limit: Int): Int {
                        if (elapsed == 10_000L) asked.await()
                        elapsed += 5_000
                        return fixture.read(buffer, minOf(limit, 1))
                    }
                })
            }
        }
        val sources = UpdateSources({ UpdatePreference.UNDECIDED }, { elapsed }, { now })
        val file = File.createTempFile("unit-update", ".apk")
        UpdateDownload(sources, transport, { elapsed }, { now }).download(manifest, file, null, {
            asked.complete(Unit)
            awaitCancellation()
        }, budgetMs = 500)
        assertArrayEquals(apk, file.readBytes())
    }

    @Test fun grantingAccelerationDuringTheDownloadAllowsANewLowSpeedProbe() = runBlocking {
        var elapsed = 0L
        var preference = UpdatePreference.DIRECT_ONLY
        val probed = CompletableDeferred<Unit>()
        val requests = mutableListOf<UpdateRequest>()
        val transport = object : UpdateTransport {
            override suspend fun <T> read(request: UpdateRequest, block: suspend (UpdateResponse) -> T): T {
                requests += request
                if (request.probe) return try {
                    block(FakeUpdateResponse(206, apk.copyOf(apk.size - 1), range = "bytes 0-${apk.lastIndex}/${apk.size}"))
                } finally {
                    probed.complete(Unit)
                }
                assertEquals(UpdateSource.GITHUB, request.source)
                val fixture = FakeUpdateResponse(200, apk, "\"asset\"")
                return block(object : UpdateResponse by fixture {
                    override suspend fun read(buffer: ByteArray, limit: Int): Int {
                        if (elapsed == 10_000L) {
                            kotlinx.coroutines.yield()
                            assertTrue(requests.none { it.probe })
                            preference = UpdatePreference.ACCELERATE
                        }
                        if (elapsed == 15_000L) probed.await()
                        elapsed += 5_000
                        return fixture.read(buffer, minOf(limit, 1))
                    }
                })
            }
        }
        val sources = UpdateSources({ preference }, { elapsed }, { now })
        val file = File.createTempFile("unit-update", ".apk")
        UpdateDownload(sources, transport, { elapsed }, { now }).download(manifest, file, null,
            { error("用户已明确设置线路偏好") }, budgetMs = 500)
        assertTrue(requests.any { it.probe })
        assertArrayEquals(apk, file.readBytes())
    }

    @Test fun malformedProbeCannotCancelSlowWorkingDirectDownload() = runBlocking {
        var elapsed = 0L
        val probed = CompletableDeferred<Unit>()
        val requests = mutableListOf<UpdateRequest>()
        val transport = object : UpdateTransport {
            override suspend fun <T> read(request: UpdateRequest, block: suspend (UpdateResponse) -> T): T {
                requests += request
                if (request.probe) {
                    val fixture = if (request.source == UpdateSource.MIRROR_3W) {
                        FakeUpdateResponse(206, apk.copyOf(apk.size - 1), range = "bytes 0-${apk.lastIndex}/${apk.size}")
                    } else {
                        FakeUpdateResponse(206, apk, range = "bytes 1-${apk.size}/${apk.size + 1}")
                    }
                    // 即使更快收到部分内容，探测也必须先核对整个采样区间。
                    return try { block(fixture) } finally {
                        if (request.source == UpdateSource.MIRROR_ORG) probed.complete(Unit)
                    }
                }
                check(request.source == UpdateSource.GITHUB) { "无效样本触发了切线" }
                val direct = FakeUpdateResponse(200, apk, "\"asset\"")
                return block(object : UpdateResponse by direct {
                    override suspend fun read(buffer: ByteArray, limit: Int): Int {
                        if (elapsed == 10_000L) { probed.await(); kotlinx.coroutines.yield() }
                        elapsed += 5_000
                        return direct.read(buffer, minOf(limit, 1))
                    }
                })
            }
        }
        val sources = UpdateSources({ UpdatePreference.ACCELERATE }, { elapsed }, { now })
        val file = File.createTempFile("unit-update", ".apk")
        UpdateDownload(sources, transport, { elapsed }, { now }).download(manifest, file, null, { false }, budgetMs = 1000)
        assertEquals(2, requests.count { it.probe })
        assertEquals(listOf(UpdateSource.GITHUB), requests.filterNot { it.probe }.map { it.source })
        assertArrayEquals(apk, file.readBytes())
    }

    @Test fun revokingAccelerationAfterProbesDoesNotInterruptWorkingDirectDownload() = runBlocking {
        var elapsed = 0L
        var probesFinished = 0
        var selectionChecks = 0
        var preference = UpdatePreference.ACCELERATE
        val revoked = CompletableDeferred<Unit>()
        val requests = mutableListOf<UpdateRequest>()
        val transport = object : UpdateTransport {
            override suspend fun <T> read(request: UpdateRequest, block: suspend (UpdateResponse) -> T): T {
                requests += request
                if (request.probe) {
                    return try {
                        block(FakeUpdateResponse(206, apk, range = "bytes 0-${apk.lastIndex}/${apk.size}"))
                    } finally {
                        probesFinished++
                    }
                }
                val direct = FakeUpdateResponse(200, apk, "\"asset\"")
                return block(object : UpdateResponse by direct {
                    override suspend fun read(buffer: ByteArray, limit: Int): Int {
                        if (elapsed == 10_000L) revoked.await()
                        elapsed += 5_000
                        return direct.read(buffer, minOf(limit, 1))
                    }
                })
            }
        }
        val sources = UpdateSources({
            if (probesFinished == 2 && ++selectionChecks == 2) launch {
                // 模拟探测完成后、下载协程消费切线结果前，用户切回仅直连。
                preference = UpdatePreference.DIRECT_ONLY
                revoked.complete(Unit)
            }
            preference
        }, { elapsed }, { now })
        val file = File.createTempFile("unit-update", ".apk")
        UpdateDownload(sources, transport, { elapsed }, { now }).download(manifest, file, null, { false }, budgetMs = 1000)
        assertEquals(2, probesFinished)
        assertEquals(listOf(UpdateSource.GITHUB), requests.filterNot { it.probe }.map { it.source })
        assertArrayEquals(apk, file.readBytes())
    }

    @Test fun apkProbeRequiresExactSignedRangeAndACompleteBody() = runBlocking {
        val size = UPDATE_PROBE_LIMIT + 100L
        val sample = ByteArray(UPDATE_PROBE_LIMIT)
        val exactRange = "bytes 0-${sample.lastIndex}/$size"
        val requests = mutableListOf<UpdateRequest>()
        val resource = UpdateResource.Apk(manifest.assetUrl, manifest.assetPath)
        suspend fun probe(status: Int, bytes: ByteArray, range: String?, length: String?): RouteSample {
            val transport = object : UpdateTransport {
                override suspend fun <T> read(request: UpdateRequest, block: suspend (UpdateResponse) -> T): T {
                    requests += request
                    return block(FakeUpdateResponse(status, bytes, range = range, contentLength = length))
                }
            }
            return probeUpdate(transport, UpdateSource.MIRROR_3W, resource, 0, size) { 10L }
        }
        assertTrue(probe(206, sample, exactRange, sample.size.toString()).bytesPerSecond > 0)
        assertTrue(probe(206, sample, exactRange, null).bytesPerSecond > 0)
        val invalid = listOf<suspend () -> RouteSample>(
            { probe(200, sample, exactRange, null) },
            { probe(206, sample, null, null) },
            { probe(206, sample, "bytes 0-${sample.lastIndex}/${size + 1}", null) },
            { probe(206, sample, exactRange, (sample.size + 1).toString()) },
            { probe(206, sample.copyOf(sample.size - 1), exactRange, sample.size.toString()) },
            { probe(206, sample.copyOf(sample.size + 1), exactRange, null) }
        )
        for (request in invalid) assertTrue(runCatching { request() }.exceptionOrNull() is IOException)
        assertEquals(setOf(UPDATE_PROBE_LIMIT), requests.map { it.probeBytes }.toSet())
    }

    @Test fun manualRetryHonorsApkCooldownWhenSwitchingBackToTheRateLimitedNetwork() = runBlocking {
        var elapsed = 0L
        val sources = UpdateSources({ UpdatePreference.DIRECT_ONLY }, { elapsed }, { now })
        sources.resetNetwork("network-a")
        val rateLimitedNetwork = sources.generation()
        val requests = mutableListOf<UpdateRequest>()
        val transport = object : UpdateTransport {
            override suspend fun <T> read(request: UpdateRequest, block: suspend (UpdateResponse) -> T): T {
                requests += request
                if (request.network == rateLimitedNetwork) throw UpdateHttpFailure(429, "120")
                return block(FakeUpdateResponse(200, apk))
            }
        }
        val download = UpdateDownload(sources, transport, { elapsed }, { now })
        val file = File.createTempFile("unit-update", ".apk")
        suspend fun retry() = runCatching { download.download(manifest, file, null, { error("仅直连不询问授权") }) }
        assertTrue(retry().exceptionOrNull() is UpdateHttpFailure)
        assertTrue(sources.available(UpdatePhase.MANIFEST, UpdateSource.GITHUB, rateLimitedNetwork))
        assertTrue(sources.available(UpdatePhase.APK, UpdateSource.MIRROR_3W, rateLimitedNetwork))
        assertTrue(retry().exceptionOrNull() is UpdateUnavailable)
        sources.resetNetwork("network-b")
        assertTrue(retry().isSuccess)
        sources.resetNetwork("network-a")
        elapsed = 119_999
        assertTrue(retry().exceptionOrNull() is UpdateUnavailable)
        elapsed++
        assertTrue(retry().isSuccess)
        assertEquals(listOf(1L, 2L, 3L), requests.map { it.network })
        assertTrue(requests.all { it.source == UpdateSource.GITHUB && !it.probe })
    }

    @Test fun switchingNetworksRetriesGithubWithSafeRange() = runBlocking {
        val sources = UpdateSources({ UpdatePreference.ACCELERATE }, { 1 }, { now })
        val requests = mutableListOf<UpdateRequest>()
        val transport = object : UpdateTransport {
            override suspend fun <T> read(request: UpdateRequest, block: suspend (UpdateResponse) -> T): T {
                requests += request
                if (sources.generation() != 0L) return block(FakeUpdateResponse(206, apk.copyOfRange(5, apk.size), "\"asset\"",
                    "bytes 5-${apk.lastIndex}/${apk.size}"))
                val fixture = FakeUpdateResponse(200, apk, "\"asset\"", breakAfter = 5)
                return block(object : UpdateResponse by fixture {
                    override suspend fun read(buffer: ByteArray, limit: Int): Int = try {
                        fixture.read(buffer, limit)
                    } catch (failure: IOException) {
                        sources.resetNetwork("network-b")
                        throw UpdateNetworkChanged()
                    }
                })
            }
        }
        val file = File.createTempFile("unit-update", ".apk")
        UpdateDownload(sources, transport, { 1 }, { now }).download(manifest, file, null, { false })
        assertEquals(listOf(UpdateSource.GITHUB, UpdateSource.GITHUB), requests.map { it.source })
        assertEquals(5L, requests.last().offset)
        assertEquals("\"asset\"", requests.last().ifRange)
        assertArrayEquals(apk, file.readBytes())
    }

    @Test fun changingToDirectOnlyDuringMirrorTransferResumesViaGithub() = runBlocking {
        var preference = UpdatePreference.ACCELERATE
        val requests = mutableListOf<UpdateRequest>()
        val transport = object : UpdateTransport {
            override suspend fun <T> read(request: UpdateRequest, block: suspend (UpdateResponse) -> T): T {
                requests += request
                return when {
                    request.source == UpdateSource.GITHUB && request.offset == 0L -> throw IOException("模拟直连断流")
                    request.probe -> block(FakeUpdateResponse(206, apk, range = "bytes 0-${apk.lastIndex}/${apk.size}"))
                    request.source == UpdateSource.GITHUB -> block(FakeUpdateResponse(206, apk.copyOfRange(5, apk.size),
                        "\"asset\"", "bytes 5-${apk.lastIndex}/${apk.size}"))
                    else -> {
                        val response = FakeUpdateResponse(200, apk, "\"asset\"", breakAfter = 5)
                        block(object : UpdateResponse by response {
                            override suspend fun read(buffer: ByteArray, limit: Int): Int = try {
                                response.read(buffer, limit)
                            } catch (failure: IOException) {
                                preference = UpdatePreference.DIRECT_ONLY
                                throw failure
                            }
                        })
                    }
                }
            }
        }
        val file = File.createTempFile("unit-update", ".apk")
        val sources = UpdateSources({ preference }, { 1 }, { now })
        UpdateDownload(sources, transport, { 1 }, { now }).download(manifest, file, null, { error("不应重新请求授权") })
        assertEquals(UpdateSource.GITHUB, requests.last().source)
        assertEquals(5L, requests.last().offset)
        assertEquals("\"asset\"", requests.last().ifRange)
        assertArrayEquals(apk, file.readBytes())
    }

    @Test fun cancelStopsTransportAndPreservesOnlyWrittenBytes() = runBlocking {
        val suspended = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        val transfer = object : UpdateTransport {
            override suspend fun <T> read(request: UpdateRequest, block: suspend (UpdateResponse) -> T): T {
                val response = FakeUpdateResponse(200, apk, "\"asset\"")
                var first = true
                try {
                    return block(object : UpdateResponse by response {
                        override suspend fun read(buffer: ByteArray, limit: Int): Int {
                            if (first) {
                                first = false
                                return response.read(buffer, 5)
                            }
                            suspended.complete(Unit)
                            awaitCancellation()
                        }
                    })
                } finally {
                    closed.complete(Unit)
                }
            }
        }
        val file = File.createTempFile("unit-update", ".apk")
        val sources = UpdateSources({ UpdatePreference.DIRECT_ONLY }, { 1 }, { now })
        var checkpoint: PartialUpdate? = null
        val job = launch {
            UpdateDownload(sources, transfer, { 1 }, { now }).download(manifest, file, null, { false }, save = { checkpoint = it })
        }
        suspended.await()
        job.cancelAndJoin()
        assertTrue(closed.isCompleted)
        assertEquals(PartialUpdate(5, "\"asset\""), checkpoint)
        assertArrayEquals(apk.copyOfRange(0, 5), file.readBytes())
    }

    @Test fun wrongHashIsTerminalAndClearsThePartial() = runBlocking {
        val attempts = mutableListOf<UpdateSource>()
        val transport = object : UpdateTransport {
            override suspend fun <T> read(request: UpdateRequest, block: suspend (UpdateResponse) -> T): T {
                attempts += request.source
                return block(FakeUpdateResponse(200, ByteArray(apk.size), "\"asset\""))
            }
        }
        val file = File.createTempFile("unit-update", ".apk")
        val sources = UpdateSources({ UpdatePreference.ACCELERATE }, { 1 }, { now })
        val result = runCatching { UpdateDownload(sources, transport, { 1 }, { now }).download(manifest, file, null, { false }) }
        assertTrue(result.exceptionOrNull() is UpdateTrustFailure)
        assertEquals(0L, file.length())
        assertEquals(listOf(UpdateSource.GITHUB), attempts)
    }
}

internal class FakeUpdateResponse(
    override val status: Int,
    private val bytes: ByteArray,
    private val etag: String? = null,
    private val range: String? = null,
    private val breakAfter: Int? = null,
    private val contentLength: String? = null
) : UpdateResponse {
    private var at = 0
    override val firstByteMs = 5L
    override fun header(name: String): String? = when (name) {
        "ETag" -> etag
        "Content-Range" -> range
        "Content-Length" -> contentLength
        else -> null
    }
    override suspend fun read(buffer: ByteArray, limit: Int): Int {
        if (breakAfter != null && at >= breakAfter) throw IOException("synthetic disconnect")
        if (at == bytes.size) return -1
        val size = minOf(limit, bytes.size - at, (breakAfter ?: bytes.size) - at)
        bytes.copyInto(buffer, endIndex = at + size, startIndex = at)
        at += size
        return size
    }
}
