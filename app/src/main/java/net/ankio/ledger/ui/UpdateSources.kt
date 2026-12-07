package net.ankio.ledger.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.URL

/** 记住上次真正下载成功的源，下次先试它，省掉按固定顺序试错的时间。 */
internal interface SourceHealth {
    fun last(): String?
    fun remember(host: String)
}

internal enum class UpdateSource(val host: String) {
    GITHUB("github.com"),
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

internal class UpdateSources(private val releases: String, private val health: SourceHealth? = null) {
    companion object {
        // 实测健康度：gh.3w.pm / gh-proxy.org / gh-proxy.com 能连，cors.isteed.cc 常回 429，
        // ghfast.top 在两条网络下都连不上，所以排到最后再试。
        internal val MIRROR_ORDER = listOf(
            UpdateSource.MIRROR_3W, UpdateSource.MIRROR_ORG, UpdateSource.MIRROR_COM,
            UpdateSource.MIRROR_ISTEED, UpdateSource.MIRROR_FAST
        )
        // 检查阶段整体预算：以前是「GitHub 3 秒 + 等最慢的镜像」，实测 9.8 秒。
        internal const val CHECK_TIMEOUT_MS = 3_000L
    }

    private val manifestUrl = "$releases/latest/download/build-info.json"

    private fun order(): List<UpdateSource> {
        val remembered = health?.last()?.let { host -> UpdateSource.values().firstOrNull { it.host == host } }
        return listOfNotNull(remembered) + (MIRROR_ORDER + UpdateSource.GITHUB).filter { it != remembered }
    }

    /**
     * 所有源同时发起，谁先给出**可判定**的结果就采用：
     * GitHub 能确认「已是最新」，镜像只能确认「有新版本」（可能缓存旧清单）。
     * 之前是 GitHub 串行 3 秒、再等全部镜像的栅栏，实测 9.8 秒才收尾。
     */
    suspend fun check(currentCode: Long, fetch: suspend (UpdateSource, String) -> ForkRelease): UpdateCheck =
        coroutineScope {
            val candidates = UpdateSource.values().toList()
            val arrivals = Channel<Pair<UpdateSource, ForkRelease>>(Channel.UNLIMITED)
            val workers = candidates.map { source ->
                launch {
                    attempt { fetch(source, source.address(manifestUrl)) }?.let { arrivals.send(source to it) }
                }
            }
            val decided = withTimeoutOrNull(CHECK_TIMEOUT_MS) {
                repeat(candidates.size) {
                    val (source, release) = arrivals.receive()
                    if (source == UpdateSource.GITHUB) {
                        return@withTimeoutOrNull if (release.code > currentCode) UpdateCheck.Available(release) else UpdateCheck.Latest
                    }
                    if (release.code > currentCode) return@withTimeoutOrNull UpdateCheck.Available(release)
                }
                null
            }
            // 决定之后立刻收掉还在跑的任务，避免被慢源拖住（实测最慢 6.3 秒）。
            workers.forEach { it.cancel() }
            // 镜像能给出新版本也算证据；GitHub 失败且没有任何新版本时才落到「无法确认」。
            decided ?: UpdateCheck.Unconfirmed
        }

    suspend fun <T : Any> download(
        release: ForkRelease,
        onAttempt: (UpdateSource, Int, Int) -> Unit = { _, _, _ -> },
        fetchAndVerify: suspend (UpdateSource, String) -> T
    ): T {
        val apkUrl = "$releases/download/v${release.version}/${release.filename}"
        val candidates = order()
        candidates.forEachIndexed { index, source ->
            onAttempt(source, index + 1, candidates.size)
            // 下载和校验都成功才结束轮询，不能把 HTTP 200 当作收到正确的 APK。
            attempt { fetchAndVerify(source, source.address(apkUrl)) }?.let {
                health?.remember(source.host)
                return it
            }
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
