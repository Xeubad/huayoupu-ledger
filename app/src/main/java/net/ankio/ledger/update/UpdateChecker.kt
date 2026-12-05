package net.ankio.ledger.update

import android.content.Context
import net.ankio.ledger.BuildConfig
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 联网检查更新。只有在 ONLINE_UPDATE 构建里才会被调用，默认产物连 INTERNET 权限都没有。
 *
 * 读的是 release 旁边的静态 update.json（`releases/latest/download/update.json`），
 * 不是 api.github.com：同一个地址永远指向最新一版，不消耗接口配额，也不需要 token。
 */
class UpdateChecker(private val context: Context) {
    private val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)

    val lastCheckAt: Long get() = prefs.getLong(KEY_LAST_CHECK, 0L)
    val skippedVersionCode: Int get() = prefs.getInt(KEY_SKIPPED, 0)

    fun lastCheckLabel(): String = if (lastCheckAt <= 0L) "尚未检查" else
        SimpleDateFormat("M月d日 HH:mm", Locale.SIMPLIFIED_CHINESE).format(Date(lastCheckAt))

    fun skip(versionCode: Int) {
        prefs.edit().putInt(KEY_SKIPPED, versionCode).apply()
    }

    /** 返回 null 表示已经是最新；失败抛 IOException，由界面翻译成人话。 */
    fun check(): UpdateManifest? {
        val manifest = loadManifest()
        prefs.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
        // 用户点过「跳过这个版本」就不再提示，直到清单里出现更高的 versionCode。
        if (manifest.versionCode == skippedVersionCode) return null
        return manifest.takeIf { it.newerThan(BuildConfig.VERSION_CODE) }
    }

    /**
     * 主地址失败才算失败：先试 GitHub，再逐个试 `ledgerUpdateMirrors` 里的镜像。
     * 只保留第一个错误往外抛，因为主地址的错误才是用户最需要看到的（镜像挂了不说明问题）。
     */
    private fun loadManifest(): UpdateManifest {
        var failure: IOException? = null
        for (url in feedUrls()) {
            try {
                return fetch(url)
            } catch (error: IOException) {
                failure = failure ?: error
            }
        }
        throw failure ?: IOException("没有可用的更新地址")
    }

    private fun feedUrls(): List<String> = buildList {
        add(BuildConfig.UPDATE_FEED)
        BuildConfig.UPDATE_MIRRORS.split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { add(it) }
    }.distinct()

    private fun fetch(url: String): UpdateManifest {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 12_000
            readTimeout = 12_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "huayoupu/${BuildConfig.VERSION_NAME} (+${BuildConfig.UPDATE_PAGE})")
            setRequestProperty("Accept", "application/json")
        }
        try {
            val status = connection.responseCode
            if (status != HttpURLConnection.HTTP_OK) throw IOException("服务器返回 $status")
            val body = connection.inputStream.use { input ->
                val buffer = ByteArray(8 * 1024)
                val out = StringBuilder()
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    total += read
                    if (total > 64 * 1024) throw IOException("更新信息过大")
                    out.append(String(buffer, 0, read, Charsets.UTF_8))
                }
                out.toString()
            }
            val manifest = try {
                UpdateManifest.parse(body)
            } catch (error: IllegalArgumentException) {
                throw IOException(error.message ?: "更新信息格式无效")
            }
            return manifest
        } catch (error: IOException) {
            throw error
        } catch (error: Exception) {
            throw IOException(error.message ?: "网络请求失败", error)
        } finally {
            connection.disconnect()
        }
    }


    private companion object {
        const val KEY_LAST_CHECK = "last_check_at"
        const val KEY_SKIPPED = "skipped_version_code"
    }
}
