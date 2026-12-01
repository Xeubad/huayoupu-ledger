package net.ankio.ledger.ui

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.ankio.ledger.BuildConfig
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

internal data class ForkRelease(val version: String, val code: Long, val filename: String, val sha256: String) {
    companion object {
        fun parse(json: JSONObject, packageName: String): ForkRelease {
            require(json.getString("package") == packageName && json.getString("abi") == "arm64-v8a" && json.getBoolean("signed"))
            val version = json.getString("version")
            require(Regex("[0-9]+\\.[0-9]+\\.[0-9]+(?:-v[0-9]+)?-fork").matches(version))
            val code = json.getLong("versionCode")
            require(code in 1L..Int.MAX_VALUE.toLong())
            val filename = json.getString("filename")
            require(filename == "huayoupu-$version-arm64-v8a.apk")
            val sha256 = json.getString("sha256")
            require(Regex("[0-9a-f]{64}").matches(sha256))
            return ForkRelease(version, code, filename, sha256)
        }
    }
}

internal class ForkUpdate(private val activity: MainActivity) {
    private val releases = "https://github.com/${BuildConfig.UPDATE_REPOSITORY}/releases"
    private var job: Job? = null
    private var sheet: MintDialog? = null
    private var pendingInstall: File? = null
    private var readyApk: Pair<ForkRelease, File>? = null
    private var foreground = false

    fun resume() {
        foreground = true
        if (BuildConfig.UPDATE_REPOSITORY.isEmpty() || BuildConfig.DEBUG || job?.isActive == true) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now < nextAutoCheckAt) return
        nextAutoCheckAt = now + 30 * 60_000L
        check(manual = false)
    }

    fun pause() { foreground = false }

    fun destroy() { sheet?.dismiss() }

    fun check(manual: Boolean = true) {
        if (BuildConfig.UPDATE_REPOSITORY.isEmpty()) return
        if (job?.isActive == true) {
            if (manual) activity.message("正在处理更新，请稍候")
            return
        }
        if (manual) activity.message("正在检查更新")
        job = activity.uiScope.launch {
            try {
                val release = withContext(Dispatchers.IO) {
                    read("$releases/latest/download/build-info.json") { input ->
                        val data = ByteArray(16_385)
                        var count = 0
                        while (count < data.size) {
                            val read = input.read(data, count, data.size - count)
                            if (read < 0) break
                            count += read
                        }
                        require(count < data.size)
                        ForkRelease.parse(JSONObject(String(data, 0, count, Charsets.UTF_8)), activity.packageName)
                    }
                }
                if (!foreground) {
                    if (release.code > BuildConfig.VERSION_CODE) nextAutoCheckAt = 0
                    return@launch
                }
                if (release.code > BuildConfig.VERSION_CODE) showRelease(release)
                else if (manual) activity.message("当前已是最新版本")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (manual && foreground) activity.message("暂时无法确认更新，请稍后重试")
            }
        }
    }

    private fun showRelease(release: ForkRelease) {
        sheet?.dismiss()
        sheet = MintDialog(activity, "发现新版本", release.version).apply {
            content.addView(text("下载并安装新版会保留本地账本。", 14, MintDialog.MUTED))
            action("下载并安装", true) { dismiss(); download(release) }
            action("稍后") { dismiss() }
            show()
        }
    }

    private fun download(release: ForkRelease) {
        if (job?.isActive == true) return
        activity.message("正在下载更新")
        job = activity.uiScope.launch {
            try {
                val apk = readyApk?.takeIf { it.first == release && it.second.isFile }?.second ?: withContext(Dispatchers.IO) {
                    val directory = File(activity.cacheDir, "updates")
                    if (!directory.isDirectory && !directory.mkdirs()) throw IOException("updates cache unavailable")
                    val target = File(directory, release.filename)
                    val temporary = File.createTempFile("download-", ".apk", directory)
                    try {
                        val checksum = MessageDigest.getInstance("SHA-256")
                        read("$releases/download/v${release.version}/${release.filename}") { input ->
                            temporary.outputStream().use { output ->
                                val buffer = ByteArray(64 * 1024)
                                var total = 0L
                                while (true) {
                                    ensureActive()
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    total += count
                                    require(total <= 128L * 1024 * 1024)
                                    checksum.update(buffer, 0, count)
                                    output.write(buffer, 0, count)
                                }
                            }
                        }
                        require(checksum.digest().joinToString("") { "%02x".format(it) } == release.sha256)
                        verifyApk(temporary, release)
                        if (!temporary.renameTo(target)) throw IOException("update cache rename failed")
                        directory.listFiles()?.filter { it != target && it.name.endsWith(".apk") }?.forEach { it.delete() }
                        target
                    } finally { temporary.delete() }
                }
                readyApk = release to apk
                if (foreground) requestInstall(apk) else nextAutoCheckAt = 0
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (foreground) activity.message("下载或校验失败，请重新检查更新")
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun verifyApk(apk: File, release: ForkRelease) {
        val manager = activity.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val candidate = requireNotNull(manager.getPackageArchiveInfo(apk.absolutePath, flags))
        val installedSigners = requireNotNull(manager.getPackageInfo(activity.packageName, flags).signingInfo).apkContentsSigners.toSet()
        // 校验和只负责发现内容错误，能否替换当前应用还必须核对 Android 签名和版本。
        require(candidate.packageName == activity.packageName && candidate.longVersionCode == release.code && candidate.versionName == release.version)
        require(installedSigners.isNotEmpty() && candidate.signingInfo?.apkContentsSigners?.toSet() == installedSigners)
    }

    @Suppress("DEPRECATION")
    private fun requestInstall(apk: File) {
        if (activity.packageManager.canRequestPackageInstalls()) {
            install(apk)
            return
        }
        sheet?.dismiss()
        sheet = MintDialog(activity, "允许安装更新").apply {
            content.addView(text("Android 需要允许花有谱安装更新包。开启后返回，系统会显示安装确认。", 14, MintDialog.MUTED))
            action("前往系统设置", true) {
                dismiss()
                pendingInstall = apk
                runCatching {
                    activity.startActivityForResult(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}")), INSTALL_PERMISSION_REQUEST)
                }.onFailure {
                    pendingInstall = null
                    activity.message("无法打开安装授权设置")
                }
            }
            action("取消") { dismiss() }
            show()
        }
    }

    fun permissionReturned() {
        val apk = pendingInstall ?: return
        pendingInstall = null
        if (activity.packageManager.canRequestPackageInstalls()) install(apk)
        else activity.message("尚未允许安装，已下载的更新可稍后重试")
    }

    private fun install(apk: File) {
        runCatching {
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.updates", apk)
            activity.startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        }.onFailure { activity.message("无法打开系统安装器，请在发行页面手动下载安装") }
    }

    private fun <T> read(address: String, body: (InputStream) -> T): T {
        var url = URL(address)
        // GitHub 下载会重定向到附件 CDN；只允许预期的 HTTPS 主机，且从不附带账本数据。
        repeat(5) {
            require(url.protocol == "https" && url.userInfo == null && url.port in listOf(-1, 443) &&
                url.host in setOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com"))
            val connection = url.openConnection() as HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 6_000
                connection.readTimeout = 10_000
                when (connection.responseCode) {
                    200 -> return connection.inputStream.use(body)
                    301, 302, 303, 307, 308 -> url = URL(url, connection.getHeaderField("Location") ?: throw IOException("missing redirect"))
                    else -> throw IOException("release unavailable")
                }
            } finally { connection.disconnect() }
        }
        throw IOException("too many release redirects")
    }

    companion object {
        const val INSTALL_PERMISSION_REQUEST = 17
        // 回前台时限频，避免切换权限页或短时间切换应用反复联网。
        private var nextAutoCheckAt = 0L
    }
}
