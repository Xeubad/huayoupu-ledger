package net.ankio.ledger.update

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import java.io.File

/**
 * 下载与校验。DownloadManager 负责断点和通知，下载完再自己算一遍 sha256：
 * 搬运过程中任何一段被换掉，都不会把文件递到安装器手里。
 */
class UpdateInstaller(private val context: Context) {
    private val manager: DownloadManager
        get() = context.getSystemService(DownloadManager::class.java)

    fun request(manifest: UpdateManifest): Long {
        val request = DownloadManager.Request(Uri.parse(manifest.apkUrl)).apply {
            setTitle("花有谱 ${manifest.versionName}")
            setDescription("正在下载更新包")
            setMimeType("application/vnd.android.package-archive")
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, "huayoupu-${manifest.versionCode}.apk")
            setAllowedOverMetered(true)
            setAllowedOverRoaming(false)
        }
        return manager.enqueue(request)
    }

    /** 下载完成后调用：取出文件、复核 sha256、返回可安装的本地副本。 */
    fun finish(downloadId: Long, manifest: UpdateManifest): Result<File> {
        val query = DownloadManager.Query().setFilterById(downloadId)
        val cursor = manager.query(query) ?: return Result.failure(IllegalStateException("查不到下载任务"))
        cursor.use {
            if (!it.moveToFirst()) return Result.failure(IllegalStateException("下载任务已经不存在"))
            val status = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            if (status != DownloadManager.STATUS_SUCCESSFUL) {
                val reason = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                return Result.failure(IllegalStateException(if (status == DownloadManager.STATUS_FAILED) "下载失败（$reason）" else "下载还没有结束"))
            }
            val uri = manager.getUriForDownloadedFile(downloadId)
                ?: return Result.failure(IllegalStateException("下载文件已被移除"))
            val target = File(context.cacheDir, "updates").apply { mkdirs() }
                .resolve("downloaded-${manifest.versionCode}.apk")
            context.contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            } ?: return Result.failure(IllegalStateException("无法读取下载文件"))
            val actual = UpdatePackage(context).sha256(target)
            if (actual != manifest.apkSha256) {
                target.delete()
                return Result.failure(IllegalStateException("校验失败：下载内容与更新清单不一致"))
            }
            manager.remove(downloadId)
            return Result.success(target)
        }
    }

    fun discard(downloadId: Long) {
        runCatching { manager.remove(downloadId) }
    }
}
