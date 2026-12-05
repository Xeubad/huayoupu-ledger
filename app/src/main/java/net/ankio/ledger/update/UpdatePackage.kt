package net.ankio.ledger.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File
import java.security.MessageDigest

/**
 * 离线更新包：把用户自己拿到的 APK 校验到"可以装"的程度。
 *
 * 四道检查，缺一不可：包名相同、签名与当前安装包一致（否则系统也不让覆盖）、
 * versionCode 更高、minSdk 满足。签名不硬编码常量，而是和**当前已装版本自己**比，
 * 这样换过证书的旧包会被准确拒绝，也不会因为我们忘记更新常量而误判。
 */
class UpdatePackage(private val context: Context) {
    data class Candidate(
        val versionName: String,
        val versionCode: Int,
        val minSdk: Int,
        val size: Long,
        val sha256: String,
        val file: File,
    )

    sealed interface Verdict {
        data class Ready(val candidate: Candidate) : Verdict
        data class Rejected(val reason: String) : Verdict
    }

    val currentVersionName: String
        get() = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()
            ?: "未知"
    val currentVersionCode: Long
        get() = runCatching {
            val info = if (Build.VERSION.SDK_INT >= 33) {
                context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION") context.packageManager.getPackageInfo(context.packageName, 0)
            }
            if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
        }.getOrDefault(0L)

    fun importFrom(uri: Uri): Verdict = try {
        inspect(copyToCache(uri))
    } catch (error: Exception) {
        Verdict.Rejected("读不到这个安装包：${error.message ?: "未知错误"}")
    }

    fun inspect(file: File): Verdict {
        if (!file.isFile || file.length() == 0L) return Verdict.Rejected("安装包是空的")
        if (file.length() > MAX_BYTES) return Verdict.Rejected("安装包超过 200MB，不像花有谱的更新")
        val digest = sha256(file)
        val info = archiveInfo(file) ?: return Verdict.Rejected("这不是可安装的 APK，或者文件已经损坏")
        if (info.packageName != context.packageName) {
            return Verdict.Rejected("这个包属于 ${info.packageName}，不是花有谱")
        }
        val versionCode = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
        if (versionCode <= currentVersionCode) {
            return Verdict.Rejected("版本 ${info.versionName} 不高于当前的 $currentVersionName，不需要更新")
        }
        val minSdk = info.applicationInfo?.minSdkVersion ?: 0
        if (minSdk > Build.VERSION.SDK_INT) {
            return Verdict.Rejected("这个版本需要 Android $minSdk 以上，当前系统是 Android ${Build.VERSION.SDK_INT}")
        }
        if (signatures(info) != ownSignatures()) {
            return Verdict.Rejected("签名与当前版本不一致，系统不允许覆盖安装")
        }
        return Verdict.Ready(
            Candidate(
                versionName = info.versionName ?: versionCode.toString(),
                versionCode = versionCode.toInt(),
                minSdk = minSdk,
                size = file.length(),
                sha256 = digest,
                file = file,
            ),
        )
    }

    /** 拉起系统安装器。装的仍然是系统进程，我们只是把文件递过去。 */
    fun install(file: File): Boolean = try {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
        context.startActivity(
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            },
        )
        true
    } catch (error: Exception) {
        false
    }

    fun cacheFile(name: String): File =
        File(context.cacheDir, "updates").apply { mkdirs() }.resolve(name)

    private fun copyToCache(uri: Uri): File {
        val target = cacheFile("imported.apk")
        context.contentResolver.openInputStream(uri)?.use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        } ?: error("无法打开所选文件")
        return target
    }

    private fun archiveInfo(file: File): PackageInfo? = try {
        // 两段分开写：API 33 起用 PackageInfoFlags，之前用 Int 掩码，混在一个变量里会被推成 Any。
        if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageArchiveInfo(
                file.absolutePath,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageArchiveInfo(file.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
        }
    } catch (error: Exception) {
        null
    }

    private fun ownSignatures(): Set<String> = try {
        val info = if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
            )
        } else {
            @Suppress("DEPRECATION") context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        }
        signatures(info)
    } catch (error: Exception) {
        emptySet()
    }

    private fun signatures(info: PackageInfo): Set<String> {
        val signing = info.signingInfo ?: return emptySet()
        val signers = signing.apkContentsSigners ?: return emptySet()
        return signers.mapTo(mutableSetOf()) { signer ->
            MessageDigest.getInstance("SHA-256").digest(signer.toByteArray()).toHex()
        }
    }

    private fun ByteArray.toHex(): String = buildString(size * 2) {
        for (byte in this@toHex) {
            val value = byte.toInt() and 0xFF
            append(HEX[value ushr 4]); append(HEX[value and 0x0F])
        }
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHex()
    }

    companion object {
        const val MAX_BYTES = 200L * 1024 * 1024
        private const val HEX = "0123456789abcdef"
    }
}
