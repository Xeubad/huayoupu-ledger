package net.ankio.ledger.ui

import kotlinx.coroutines.CancellationException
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
    private val sources = UpdateSources("https://github.com/example/ledger/releases")
    private val release = ForkRelease("0.5.118-v6", 125, "update.apk", "a".repeat(64))

    @Test fun directDecidesWhenAvailable() = runBlocking {
        val checked = sources.check(126) { source, address ->
            assertEquals("github.com", source.host)
            assertEquals("https://github.com/example/ledger/releases/latest/download/build-info.json", address)
            release
        }
        assertEquals(UpdateCheck.Latest, checked)
    }

    @Test fun failedDirectUsesHighestVersionFromMirrors() = runBlocking {
        val checked = sources.check(124) { source, _ ->
            when (source.host) {
                "github.com" -> throw SocketTimeoutException()
                "gh-proxy.org" -> release
                else -> release.copy(version = "0.5.119-v6", code = 126)
            }
        }
        assertEquals(UpdateCheck.Available(release.copy(version = "0.5.119-v6", code = 126)), checked)
    }

    @Test fun staleMirrorAndInvalidResponsesCannotConfirmLatest() = runBlocking {
        val checked = sources.check(125) { source, _ ->
            when (source.host) {
                "github.com" -> throw IOException()
                "gh-proxy.org" -> release
                else -> throw IllegalArgumentException("invalid release information")
            }
        }
        assertEquals(UpdateCheck.Unconfirmed, checked)
    }

    @Test fun downloadsSwitchSourcesAfterTimeoutAndFailedVerification() = runBlocking {
        val tried = mutableListOf<String>()
        val downloaded = sources.download(release) { source, address ->
            tried.add(source.host)
            when (source.host) {
                "github.com" -> address
                "gh-proxy.com" -> throw IllegalArgumentException("checksum mismatch")
                else -> throw SocketTimeoutException()
            }
        }
        assertEquals(listOf("ghfast.top", "gh.3w.pm", "cors.isteed.cc",
            "gh-proxy.org", "gh-proxy.com", "github.com"), tried)
        assertEquals("https://github.com/example/ledger/releases/download/v0.5.118-v6/update.apk", downloaded)
    }

    @Test fun cancellationStopsDownloadWithoutTryingOtherSources() = runBlocking {
        val tried = mutableListOf<String>()
        val failure = runCatching {
            sources.download(release) { source, _ ->
                tried.add(source.host)
                throw CancellationException()
            }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(listOf("ghfast.top"), tried)
    }

    @Test fun mirrorPathsAndRedirectsUseOnlyExpectedHttpsHosts() = runBlocking {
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
        assertEquals("https://ghfast.top/https://github.com/example/ledger/releases/download/v0.5.118-v6/update.apk", mirrorAddress)
    }
}
