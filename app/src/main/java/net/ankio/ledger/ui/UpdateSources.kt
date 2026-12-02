package net.ankio.ledger.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.net.URL

internal enum class UpdateSource(val host: String) {
    GITHUB("github.com"),
    // 顺序即下载尝试顺序：先走国内镜像，慢源会在下载阶段被速度门槛踢掉
    MIRROR_FAST("ghfast.top"),
    MIRROR_3W("gh.3w.pm"),
    MIRROR_ISTEED("cors.isteed.cc"),
    MIRROR_ORG("gh-proxy.org"),
    MIRROR_COM("gh-proxy.com");

    fun address(original: String): String = if (this == GITHUB) original else "https://$host/$original"

    // 每路只接受自己的代理域名和 GitHub 附件域名，拒绝代理跳转到其他站点。
    fun allows(url: URL): Boolean = url.protocol == "https" && url.userInfo == null &&
        (url.port == -1 || url.port == 443) && (url.host == host || url.host in GITHUB_ASSET_HOSTS)

    private companion object {
        val GITHUB_ASSET_HOSTS = setOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")
    }
}

internal sealed interface UpdateCheck {
    data class Available(val release: ForkRelease) : UpdateCheck
    data object Latest : UpdateCheck
    data object Unconfirmed : UpdateCheck
}

internal class UpdateSources(private val releases: String) {
    private val mirrors = UpdateSource.values().filter { it != UpdateSource.GITHUB }

    suspend fun check(currentCode: Long, fetch: suspend (UpdateSource, String) -> ForkRelease): UpdateCheck {
        val manifestUrl = "$releases/latest/download/build-info.json"
        suspend fun fetchFrom(source: UpdateSource) = attempt { fetch(source, source.address(manifestUrl)) }

        // 原站能确认最新版本时直接采用；镜像可能缓存旧清单，不能用来确认已是最新。
        fetchFrom(UpdateSource.GITHUB)?.let {
            return if (it.code > currentCode) UpdateCheck.Available(it) else UpdateCheck.Latest
        }
        val newest = coroutineScope {
            mirrors.map { source -> async { fetchFrom(source) } }.awaitAll().filterNotNull().maxByOrNull { it.code }
        }
        return if (newest != null && newest.code > currentCode) UpdateCheck.Available(newest) else UpdateCheck.Unconfirmed
    }

    suspend fun <T : Any> download(release: ForkRelease, fetchAndVerify: suspend (UpdateSource, String) -> T): T {
        val apkUrl = "$releases/download/v${release.version}/${release.filename}"
        for (source in mirrors + UpdateSource.GITHUB) {
            // 下载和校验都成功才结束轮询，不能把 HTTP 200 当作收到正确的 APK。
            attempt { fetchAndVerify(source, source.address(apkUrl)) }?.let { return it }
        }
        throw IOException("No update source returned a verified APK")
    }

    private suspend fun <T : Any> attempt(fetch: suspend () -> T): T? {
        currentCoroutineContext().ensureActive()
        return try {
            fetch().also { currentCoroutineContext().ensureActive() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            null
        }
    }
}
