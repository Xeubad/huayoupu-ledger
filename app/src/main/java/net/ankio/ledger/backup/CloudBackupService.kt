package net.ankio.ledger.backup

import net.ankio.ledger.capture.ChannelSettings
import net.ankio.ledger.data.LedgerArchive
import net.ankio.ledger.data.LedgerStore
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * 云备份编排：本地生成与本地导出相同的完整 ZIP，再交给 WebDAV 或 S3。
 * 备份包含账单、识别历史、截图、商户图标和账户，和“完整备份”一致。
 */
class CloudBackupService(
    private val settings: CloudBackupSettings,
    private val store: LedgerStore,
    private val channels: ChannelSettings,
    private val cacheDir: File,
) {
    fun list(): List<CloudFile> = client(settings.config()).list()
        .filter { it.name.endsWith(".zip") }
        .sortedByDescending { it.modifiedAt }

    /** 连通性检查；失败时抛出带服务端信息的异常。 */
    fun check() = client(settings.config()).check()

    fun backup(): String = backup(client(settings.config()))

    internal fun backup(client: CloudBackupClient): String {
        val name = "huayoupu-backup-${STAMP.format(LocalDateTime.now())}.zip"
        val temporary = File.createTempFile("ledger-cloud-", ".zip", cacheDir)
        try {
            // 按完整备份的同一份实现生成，避免云备份与本地备份内容不一致。
            temporary.outputStream().use { LedgerArchive.write(store, channels, it) }
            client.upload(name, temporary)
            settings.recordBackup(name)
            return name
        } finally {
            temporary.delete()
        }
    }

    /** 下载并恢复，成功后暂停本机采集。 */
    fun restore(name: String): Int = restore(name, client(settings.config()))

    internal fun restore(name: String, client: CloudBackupClient): Int {
        val temporary = File.createTempFile("ledger-cloud-restore-", ".zip", cacheDir)
        try {
            client.download(name, temporary)
            return temporary.inputStream().use { LedgerArchive.read(it, cacheDir) }.use {
                LedgerArchive.restoreAndPause(store, it, channels)
            }
        } finally {
            temporary.delete()
        }
    }

    fun delete(name: String) = client(settings.config()).delete(name)

    private fun client(config: CloudBackupConfig): CloudBackupClient = when (config.type) {
        CloudBackupConfig.Type.WEBDAV -> {
            val secret = settings.webDavSecret() ?: throw CloudBackupException("请重新填写 WebDAV 密码")
            val directory = config.webdav.url.trimEnd('/') +
                config.webdav.remoteDir.trim('/').let { if (it.isEmpty()) "" else "/$it" }
            WebDavClient(directory, config.webdav.username, secret)
        }
        CloudBackupConfig.Type.S3 -> {
            val secret = settings.s3Secret() ?: throw CloudBackupException("请重新填写 S3 密钥")
            S3Client(
                endpoint = config.s3.endpoint,
                region = config.s3.region,
                bucket = config.s3.bucket,
                accessKey = config.s3.accessKey,
                secret = secret,
                // 统一成一个目录前缀，避免「huayoupu」与文件名直接粘连。
                prefix = config.s3.prefix.trim('/').let { if (it.isEmpty()) "" else "$it/" },
                pathStyle = config.s3.pathStyle,
            )
        }
        CloudBackupConfig.Type.NONE -> throw CloudBackupException("请先配置云端备份")
    }

    private companion object {
        val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    }
}
