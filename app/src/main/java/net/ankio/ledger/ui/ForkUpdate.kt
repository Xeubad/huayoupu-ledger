package net.ankio.ledger.ui

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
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
import java.util.Locale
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
    private val preferences = activity.getSharedPreferences("fork_update", android.content.Context.MODE_PRIVATE)
    private val sources = UpdateSources("https://github.com/${BuildConfig.UPDATE_REPOSITORY}/releases",
        object : SourceHealth {
            override fun last(): String? = preferences.getString(KEY_LAST_SOURCE, null)
            override fun remember(host: String) { preferences.edit().putString(KEY_LAST_SOURCE, host).apply() }
        })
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
        job = activity.uiScope.launch {
            val progress = DownloadProgress(release)
            progress.open()
            try {
                val apk = readyApk?.takeIf { it.first == release && it.second.isFile }?.second ?: withContext(Dispatchers.IO) {
                    val directory = File(activity.cacheDir, "updates")
                    if (!directory.isDirectory && !directory.mkdirs()) throw IOException("updates cache unavailable")
                    val target = File(directory, release.filename)
                    sources.download(release, progress::connecting) { source, address ->
                        val temporary = File.createTempFile("download-", ".apk", directory)
                        try {
                            val checksum = MessageDigest.getInstance("SHA-256")
                            val firstByteDeadline = System.nanoTime() + FIRST_BYTE_TIMEOUT_MS * 1_000_000L
                            read(source, address, firstByteDeadline, onConnected = progress::expect, idleReadTimeoutMs = STREAM_IDLE_TIMEOUT_MS) { input ->
                                temporary.outputStream().use { output ->
                                    val buffer = ByteArray(64 * 1024)
                                    var total = 0L
                                    // 20 秒还拿不到 1MB（约 50KB/s）说明这一路基本没流量，换源比继续等更快
                                    val gateStart = System.currentTimeMillis()
                                    val gateDeadline = gateStart + SPEED_GATE_MS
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
                                        progress.report(total, source.host)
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
                progress.close()
                readyApk = release to apk
                if (foreground) requestInstall(apk) else nextAutoCheckAt = 0
            } catch (cancelled: CancellationException) {
                progress.close()
                throw cancelled
            } catch (_: Exception) {
                progress.close()
                if (foreground) activity.message("下载或校验失败，请重新检查更新")
            }
        }
    }

    /**
     * 下载进度面板：把「正在下载更新」这条只有通知栏能看的信息挪到眼前。
     * 进度回调节流到 200ms，速度用两次采样的指数平滑，避免读数抖动。
     */
    private inner class DownloadProgress(private val release: ForkRelease) {
        private val sheet = MintDialog(activity, "正在下载更新", release.version, closable = false)
        private val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 1_000
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, sheet.dp(10))
            setPadding(0, sheet.dp(6), 0, sheet.dp(4))
            progressTintList = android.content.res.ColorStateList.valueOf(0xFF3FA98B.toInt())
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0xFFE6ECEA.toInt())
        }
        private val label = sheet.text("准备连接…", 13, MintDialog.MUTED)
        private val sourceLabel = sheet.text("", 12, MintDialog.MUTED)

        @Volatile private var total = 0L
        @Volatile private var lastAt = 0L
        @Volatile private var lastBytes = 0L
        @Volatile private var reported = -1L

        fun open() {
            sheet.content.addView(bar)
            sheet.content.addView(label)
            sheet.content.addView(sourceLabel)
            sheet.action("取消") { job?.cancel() }
            sheet.show()
        }

        fun connecting(source: UpdateSource, index: Int, total: Int) {
            activity.runOnUiThread {
                bar.isIndeterminate = true
                label.text = "正在连接 ${source.host}…（$index/$total）"
                sourceLabel.text = ""
            }
        }

        fun expect(length: Long) {
            if (length <= 0) return
            total = length
            activity.runOnUiThread {
                label.text = "正在接收安装包…"
                bar.isIndeterminate = false
                bar.progress = 0
            }
        }

        fun report(bytes: Long, host: String) {
            val now = System.currentTimeMillis()
            val previousAt = lastAt
            val previousBytes = lastBytes
            if (previousAt != 0L && now - previousAt < REPORT_INTERVAL_MS) return
            if (bytes == reported) return
            val elapsed = if (previousAt == 0L) 0L else now - previousAt
            val speed = when {
                elapsed <= 0L -> 0.0
                previousAt == 0L -> bytes.toDouble()
                else -> (bytes - previousBytes) * 1000.0 / elapsed
            }
            lastAt = now
            lastBytes = bytes
            reported = bytes
            val known = total
            activity.runOnUiThread {
                if (known > 0) {
                    bar.progress = ((bytes * 1_000) / known).toInt().coerceIn(0, 1_000)
                    label.text = "已下载 ${size(bytes)} / ${size(known)} · ${speed(speed)}${eta(bytes, known, speed)}"
                } else {
                    label.text = "已下载 ${size(bytes)} · ${speed(speed)}"
                }
                sourceLabel.text = "来源 $host"
            }
        }

        fun close() {
            runCatching { sheet.dismiss() }
        }

        private fun size(bytes: Long): String = when {
            bytes >= 1024L * 1024 * 1024 -> String.format(Locale.US, "%.2f GB", bytes / 1024.0 / 1024 / 1024)
            bytes >= 1024L * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024)
            else -> String.format(Locale.US, "%d KB", bytes / 1024)
        }

        private fun eta(done: Long, known: Long, bytesPerSecond: Double): String {
            if (known <= done || bytesPerSecond < 1024) return ""
            val seconds = ((known - done) / bytesPerSecond).toLong().coerceIn(0, 5_999)
            return if (seconds >= 60) " · 剩余 ${seconds / 60} 分 ${seconds % 60} 秒" else " · 剩余 $seconds 秒"
        }

        private fun speed(bytesPerSecond: Double): String = when {
            bytesPerSecond >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB/s", bytesPerSecond / 1024 / 1024)
            bytesPerSecond >= 1024 -> String.format(Locale.US, "%.0f KB/s", bytesPerSecond / 1024)
            else -> "0 KB/s"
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
        val uri = runCatching { FileProvider.getUriForFile(activity, "${activity.packageName}.updates", apk) }
            .getOrElse { error ->
                android.util.Log.w("ForkUpdate", "update uri failed", error)
                activity.message("更新包路径不可用，请在发行页面手动下载安装")
                return
            }
        val mime = "application/vnd.android.package-archive"
        // 先按标准意图拉安装器；部分 ROM 只认老的 ACTION_INSTALL_PACKAGE，再兜一次。
        val viewers = listOf(Intent.ACTION_VIEW, Intent.ACTION_INSTALL_PACKAGE)
        viewers.forEachIndexed { index, action ->
            val intent = Intent(action).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val handled = runCatching { activity.startActivity(intent) }
            if (handled.isSuccess) return
            android.util.Log.w("ForkUpdate", "install intent $action failed", handled.exceptionOrNull())
            if (index == viewers.lastIndex) {
                activity.message("系统安装器没有响应，请在发行页面手动下载安装")
            }
        }
    }

    private suspend inline fun <T> read(
        source: UpdateSource,
        address: String,
        deadline: Long? = null,
        onConnected: ((Long) -> Unit) = {},
        // 拿到 200 之后把读超时放宽到流式空闲阈值：首字节预算只管「连上并开始传输」。
        idleReadTimeoutMs: Int = 0,
        body: (InputStream) -> T
    ): T {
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
                    200 -> {
                        if (idleReadTimeoutMs > 0) connection.readTimeout = idleReadTimeoutMs
                        onConnected(connection.contentLengthLong)
                        return connection.inputStream.use(body)
                    }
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
        private const val REPORT_INTERVAL_MS = 200L
        const val INSTALL_PERMISSION_REQUEST = 17
        // 自动检查开关存在这里，和更新相关的其它状态分开，便于用户删数据时一并清掉。
        private const val KEY_AUTO_CHECK = "auto_check"
        // 清单很小，直连 3 秒拿不到就交给镜像，避免国内网络每次检查都白等
        private const val MANIFEST_TIMEOUT_MS = 3_000L
        // 下载单源预算：8 秒内连不上并拿到首字节就换下一个源。
        private const val FIRST_BYTE_TIMEOUT_MS = 8_000L
        private const val KEY_LAST_SOURCE = "last_source"
        // 已经开始传输后，单次 read 最多等 15 秒；整包速度由 20 秒/1MB 的门槛兜底。
        private const val STREAM_IDLE_TIMEOUT_MS = 15_000
        // 只拦「连不上/基本没流量」的源：20 秒拿不到 1MB（约 50KB/s）才换下一个，
        // 之前 5 秒的阈值在 300KB/s 的家宽上会误杀，镜像轮询三轮全挂就报失败。
        private const val SPEED_GATE_MS = 20_000L
        private const val SPEED_GATE_MIN_BYTES = 1L shl 20
        // 回前台时限频，避免切换权限页或短时间切换应用反复联网。
        private var nextAutoCheckAt = 0L
    }
}
