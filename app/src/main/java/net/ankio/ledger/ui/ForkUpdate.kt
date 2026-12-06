package net.ankio.ledger.ui

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.ankio.ledger.BuildConfig
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

internal data class ForkRelease(
    val version: String,
    val code: Long,
    val filename: String,
    val sha256: String,
    val notes: List<String> = emptyList()
) {
    companion object {
        fun parse(json: JSONObject, packageName: String): ForkRelease {
            require(json.getString("package") == packageName && json.getString("abi") == "arm64-v8a" && json.getBoolean("signed"))
            val version = json.getString("version")
            // 本仓版号形如 0.5.114-xeu-V1.0.2（上游 0.5.142），两种都要能识别。
            require(Regex("[0-9]+\\.[0-9]+\\.[0-9]+(?:-[0-9A-Za-z.\\-]+)?").matches(version))
            val code = json.getLong("versionCode")
            require(code in 1L..Int.MAX_VALUE.toLong())
            val filename = json.getString("filename")
            require(filename == "huayoupu-$version-arm64-v8a.apk" || filename == "Huayoupu-Ledger-$version-arm64-v8a.apk")
            val sha256 = json.getString("sha256")
            require(Regex("[0-9a-f]{64}").matches(sha256))
            // 日志只是说明文字，格式异常时丢弃条目，不能因此让整个更新不可用。
            val notes = json.optJSONArray("notes")?.let { array ->
                ReleaseNotes.sanitize((0 until array.length()).mapNotNull { array.opt(it) as? String })
            }.orEmpty()
            return ForkRelease(version, code, filename, sha256, notes)
        }
    }
}

internal class ForkUpdate(private val activity: MainActivity) {
    private val sources = UpdateSources("https://github.com/${BuildConfig.UPDATE_REPOSITORY}/releases")
    private var job: Job? = null
    private var sheet: MintDialog? = null
    private var pendingInstall: File? = null
    private var readyApk: Pair<ForkRelease, File>? = null
    private var foreground = false
    private val prefs = activity.getSharedPreferences("fork_update", android.content.Context.MODE_PRIVATE)

    /** 用户可见的自动检查开关：关掉之后只保留手动「检查更新」。 */
    var autoCheckEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CHECK, true)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_CHECK, value).apply()
            if (!value) nextAutoCheckAt = 0
        }

    fun resume() {
        foreground = true
        if (!autoCheckEnabled) return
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
                val result = withContext(Dispatchers.IO) {
                    sources.check(BuildConfig.VERSION_CODE.toLong()) { source, address ->
                        val deadline = System.nanoTime() + MANIFEST_TIMEOUT_MS * 1_000_000L
                        read(source, address, deadline) { input ->
                            val data = ByteArray(16_385)
                            var count = 0
                            while (count < data.size) {
                                currentCoroutineContext().ensureActive()
                                remainingMillis(deadline)
                                val read = input.read(data, count, data.size - count)
                                remainingMillis(deadline)
                                if (read < 0) break
                                count += read
                            }
                            require(count < data.size)
                            ForkRelease.parse(JSONObject(String(data, 0, count, Charsets.UTF_8)), activity.packageName)
                        }
                    }
                }
                if (!foreground) {
                    if (result is UpdateCheck.Available) nextAutoCheckAt = 0
                    return@launch
                }
                when (result) {
                    is UpdateCheck.Available -> showRelease(result.release)
                    UpdateCheck.Latest -> if (manual) activity.message("当前已是最新版本")
                    UpdateCheck.Unconfirmed -> if (manual) activity.message("暂时无法确认更新，请稍后重试")
                }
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
            notes(release.notes)
            content.addView(text("下载并安装新版会保留本地账本。", 14, MintDialog.MUTED).apply {
                setPadding(0, if (release.notes.isEmpty()) 0 else dp(12), 0, 0)
            })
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
                    sources.download(release) { source, address ->
                        val temporary = File.createTempFile("download-", ".apk", directory)
                        try {
                            val checksum = MessageDigest.getInstance("SHA-256")
                            read(source, address) { input ->
                                temporary.outputStream().use { output ->
                                    val buffer = ByteArray(64 * 1024)
                                    var total = 0L
                                    // 5 秒还拿不到 1MB 说明这一路太慢，换源比继续等更快
                                    val gateDeadline = System.currentTimeMillis() + SPEED_GATE_MS
                                    while (true) {
                                        ensureActive()
                                        val count = input.read(buffer)
                                        if (count < 0) break
                                        total += count
                                        require(total <= 128L * 1024 * 1024)
                                        if (total < SPEED_GATE_MIN_BYTES && System.currentTimeMillis() > gateDeadline) {
                                            throw IOException("update source too slow")
                                        }
                                        checksum.update(buffer, 0, count)
                                        output.write(buffer, 0, count)
                                    }
                                }
                            }
                            require(checksum.digest().joinToString("") { "%02x".format(it) } == release.sha256)
                            verifyApk(temporary, release)
                            ensureActive()
                            if (!temporary.renameTo(target)) throw IOException("update cache rename failed")
                            directory.listFiles()?.filter { it != target && it.name.endsWith(".apk") }?.forEach { it.delete() }
                            target
                        } finally { temporary.delete() }
                    }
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

    private suspend inline fun <T> read(source: UpdateSource, address: String, deadline: Long? = null, body: (InputStream) -> T): T {
        var url = URL(address)
        repeat(5) {
            currentCoroutineContext().ensureActive()
            require(source.allows(url))
            val connection = url.openConnection() as HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                // 清单很小，跳转期间继续扣减同一路的时间预算。APK 只限制连接和读空闲。
                val remaining = deadline?.let(::remainingMillis) ?: Int.MAX_VALUE
                connection.connectTimeout = minOf(6_000, remaining)
                connection.readTimeout = minOf(10_000, remaining)
                val status = connection.responseCode
                currentCoroutineContext().ensureActive()
                deadline?.let(::remainingMillis)
                when (status) {
                    200 -> return connection.inputStream.use(body)
                    301, 302, 303, 307, 308 -> url = URL(url, connection.getHeaderField("Location") ?: throw IOException("missing redirect"))
                    else -> throw IOException("release unavailable")
                }
            } finally { connection.disconnect() }
        }
        throw IOException("too many release redirects")
    }

    private fun remainingMillis(deadline: Long): Int {
        val nanos = deadline - System.nanoTime()
        if (nanos <= 0) throw SocketTimeoutException("update manifest deadline exceeded")
        return TimeUnit.NANOSECONDS.toMillis(nanos).toInt().coerceAtLeast(1)
    }

    companion object {
        const val INSTALL_PERMISSION_REQUEST = 17
        // 自动检查开关存在这里，和更新相关的其它状态分开，便于用户删数据时一并清掉。
        private const val KEY_AUTO_CHECK = "auto_check"
        // 清单很小，直连 3 秒拿不到就交给镜像，避免国内网络每次检查都白等
        private const val MANIFEST_TIMEOUT_MS = 3_000L
        private const val SPEED_GATE_MS = 5_000L
        private const val SPEED_GATE_MIN_BYTES = 1L shl 20
        // 回前台时限频，避免切换权限页或短时间切换应用反复联网。
        private var nextAutoCheckAt = 0L
    }
}
