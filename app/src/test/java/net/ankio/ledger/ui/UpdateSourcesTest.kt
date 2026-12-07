package net.ankio.ledger.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URL

class UpdateSourcesTest {
    private val release = ForkRelease("0.5.118-v6", 125, "update.apk", "a".repeat(64))

    private class Memory : SourceHealth {
        var host: String? = null
        var remembered = 0
        override fun last() = host
        override fun remember(host: String) { this.host = host; remembered++ }
    }

    @Test fun directReleaseDecidesLatest() = runBlocking {
        val sources = UpdateSources("https://github.com/example/ledger/releases")
        val checked = sources.check(126) { source, address ->
            if (source == UpdateSource.GITHUB) {
                assertEquals("https://github.com/example/ledger/releases/latest/download/build-info.json", address)
                release
            } else throw SocketTimeoutException()
        }
        assertEquals(UpdateCheck.Latest, checked)
    }

    /** 不再等「所有镜像里最大的版本」：任意一路报出新版本就先采用，其余取消。 */
    @Test fun firstMirrorWithNewerVersionWinsWithoutWaitingForSlowOnes() = runBlocking {
        val sources = UpdateSources("https://github.com/example/ledger/releases")
        val started = System.currentTimeMillis()
        val checked = sources.check(124) { source, _ ->
            when (source.host) {
                "github.com" -> throw IOException()
                "gh.3w.pm" -> { delay(50); release.copy(version = "0.5.119-v6", code = 126) }
                else -> { delay(30_000); release }   // 慢源不该拖住结果
            }
        }
        assertEquals(UpdateCheck.Available(release.copy(version = "0.5.119-v6", code = 126)), checked)
        assertTrue("应当远早于慢源超时", System.currentTimeMillis() - started < 2_000)
    }

    @Test fun staleMirrorsCannotConfirmLatest() = runBlocking {
        val sources = UpdateSources("https://github.com/example/ledger/releases")
        val checked = sources.check(125) { source, _ ->
            when (source.host) {
                "github.com" -> throw IOException()
                else -> release   // 等于当前版本，镜像不算证据
            }
        }
        assertEquals(UpdateCheck.Unconfirmed, checked)
    }

    @Test fun everySourceHangingFallsBackWithinBudget() = runBlocking {
        val sources = UpdateSources("https://github.com/example/ledger/releases")
        val started = System.currentTimeMillis()
        val checked = sources.check(124) { _, _ -> delay(30_000); release }
        assertEquals(UpdateCheck.Unconfirmed, checked)
        val elapsed = System.currentTimeMillis() - started
        assertTrue("检查应在 4 秒内收尾，实测 ${elapsed}ms", elapsed < 4_000)
    }

    @Test fun downloadStopsAtFirstHealthyMirrorAndRemembersIt() = runBlocking {
        val memory = Memory()
        val sources = UpdateSources("https://github.com/example/ledger/releases", memory)
        val tried = mutableListOf<String>()
        val downloaded = sources.download(release) { source, address ->
            tried.add(source.host)
            when (source.host) {
                "gh-proxy.com" -> address
                else -> throw SocketTimeoutException()
            }
        }
        // 健康源命中即停：前三路里 gh-proxy.com 成功，后面不再试。
        assertEquals(listOf("gh.3w.pm", "gh-proxy.org", "gh-proxy.com"), tried)
        assertEquals(
            "https://gh-proxy.com/https://github.com/example/ledger/releases/download/v0.5.118-v6/update.apk", downloaded)
        assertEquals("gh-proxy.com", memory.host)
    }

    @Test fun directIsLastResortWhenEveryMirrorFails() = runBlocking {
        val sources = UpdateSources("https://github.com/example/ledger/releases")
        val tried = mutableListOf<String>()
        val downloaded = sources.download(release) { source, address ->
            tried.add(source.host)
            if (source == UpdateSource.GITHUB) address else throw SocketTimeoutException()
        }
        assertEquals(
            listOf("gh.3w.pm", "gh-proxy.org", "gh-proxy.com", "cors.isteed.cc", "ghfast.top", "github.com"), tried)
        assertEquals("https://github.com/example/ledger/releases/download/v0.5.118-v6/update.apk", downloaded)
    }

    @Test fun rememberedSourceGoesFirst() = runBlocking {
        val memory = Memory().apply { host = "gh-proxy.org" }
        val sources = UpdateSources("https://github.com/example/ledger/releases", memory)
        val tried = mutableListOf<String>()
        sources.download(release) { source, address -> tried.add(source.host); address }
        assertEquals(listOf("gh-proxy.org"), tried)
    }

    @Test fun cancellationStopsDownloadWithoutTryingOtherSources() = runBlocking {
        val sources = UpdateSources("https://github.com/example/ledger/releases")
        val tried = mutableListOf<String>()
        val failure = runCatching {
            sources.download(release) { source, _ ->
                tried.add(source.host)
                throw CancellationException()
            }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(listOf("gh.3w.pm"), tried)
    }

    @Test fun mirrorPathsAndRedirectsUseOnlyExpectedHttpsHosts() = runBlocking {
        val sources = UpdateSources("https://github.com/example/ledger/releases")
        var mirrorAddress: String? = null
        sources.download(release) { source, address ->
            mirrorAddress = address
            assertTrue(source.allows(URL("https://release-assets.githubusercontent.com/asset")))
            assertTrue(source.allows(URL("https://${source.host}/asset")))
            assertFalse(source.allows(URL("http://${source.host}/asset")))
            assertFalse(source.allows(URL("https://${source.host}:444/asset")))
            assertFalse(source.allows(URL("https://user@${source.host}/asset")))
            assertFalse(source.allows(URL("https://evil.example/asset")))
            assertNull(URL(address).query)
            address
        }
        assertEquals("https://gh.3w.pm/https://github.com/example/ledger/releases/download/v0.5.118-v6/update.apk", mirrorAddress)
    }
}
