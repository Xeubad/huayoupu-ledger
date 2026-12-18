package net.ankio.ledger.backup

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 云备份配置；凭据类字段落盘为密文，只在内存中出现明文。 */
data class CloudBackupConfig(
    val type: Type = Type.NONE,
    val webdav: WebDav = WebDav(),
    val s3: S3 = S3(),
    /** 最近一次成功备份的时间与文件名，用于设置页回显。 */
    val lastBackupAt: Long = 0L,
    val lastBackupName: String = "",
    /** 自动定时备份配置与久未备份提醒。 */
    val autoSchedule: String = AUTO_OFF,
    val wifiOnly: Boolean = true,
    val remindDays: Int = 7,
    val lastAutoAt: Long = 0L,
    val lastAutoResult: String = "",
) {
    enum class Type { NONE, WEBDAV, S3 }

    companion object {
        const val AUTO_OFF = "OFF"
        const val AUTO_DAILY = "DAILY"
        const val AUTO_WEEKLY = "WEEKLY"
    }

    data class WebDav(
        val url: String = "",
        val username: String = "",
        /** 远端目录，空表示根目录；保存时会去掉首尾斜杠。 */
        val remoteDir: String = "huayoupu",
        val hasSecret: Boolean = false,
    )

    data class S3(
        val endpoint: String = "",
        val region: String = "us-east-1",
        val bucket: String = "",
        val accessKey: String = "",
        val prefix: String = "huayoupu/",
        /** MinIO、R2 等常需要路径风格；AWS 默认虚拟主机风格。 */
        val pathStyle: Boolean = true,
        val hasSecret: Boolean = false,
    )

    /** 配置是否完整；不完整时设置页禁用备份按钮。 */
    fun ready(): Boolean = when (type) {
        Type.WEBDAV -> webdav.url.isNotBlank() && webdav.hasSecret
        Type.S3 -> s3.endpoint.isNotBlank() && s3.bucket.isNotBlank() &&
            s3.accessKey.isNotBlank() && s3.hasSecret
        Type.NONE -> false
    }
}

class CloudBackupSettings(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("cloud_backup", Context.MODE_PRIVATE)

    fun config(): CloudBackupConfig {
        val type = runCatching { CloudBackupConfig.Type.valueOf(preferences.getString("type", "NONE") ?: "NONE") }
            .getOrDefault(CloudBackupConfig.Type.NONE)
        return CloudBackupConfig(
            type = type,
            webdav = CloudBackupConfig.WebDav(
                url = preferences.getString("webdavUrl", "") ?: "",
                username = preferences.getString("webdavUser", "") ?: "",
                remoteDir = preferences.getString("webdavDir", "huayoupu") ?: "huayoupu",
                hasSecret = !preferences.getString(KEY_WEBDAV_CIPHER, null).isNullOrBlank(),
            ),
            s3 = CloudBackupConfig.S3(
                endpoint = preferences.getString("s3Endpoint", "") ?: "",
                region = preferences.getString("s3Region", "us-east-1") ?: "us-east-1",
                bucket = preferences.getString("s3Bucket", "") ?: "",
                accessKey = preferences.getString("s3AccessKey", "") ?: "",
                prefix = preferences.getString("s3Prefix", "huayoupu/") ?: "huayoupu/",
                pathStyle = preferences.getBoolean("s3PathStyle", true),
                hasSecret = !preferences.getString(KEY_S3_CIPHER, null).isNullOrBlank(),
            ),
            lastBackupAt = preferences.getLong("lastBackupAt", 0L),
            lastBackupName = preferences.getString("lastBackupName", "") ?: "",
            autoSchedule = preferences.getString("autoSchedule", CloudBackupConfig.AUTO_OFF) ?: CloudBackupConfig.AUTO_OFF,
            wifiOnly = preferences.getBoolean("autoWifiOnly", true),
            remindDays = preferences.getInt("remindDays", 7).coerceIn(0, 90),
            lastAutoAt = preferences.getLong("lastAutoAt", 0L),
            lastAutoResult = preferences.getString("lastAutoResult", "") ?: "",
        )
    }

    /** 读取失败（例如换机后 KeyStore 失效）按未配置处理，由界面提示重新填写。 */
    fun webDavSecret(): String? = runCatching {
        decrypt(preferences.getString(KEY_WEBDAV_CIPHER, null))
    }.getOrNull()?.takeIf { it.isNotBlank() }

    fun s3Secret(): String? = runCatching {
        decrypt(preferences.getString(KEY_S3_CIPHER, null))
    }.getOrNull()?.takeIf { it.isNotBlank() }

    fun webDavSecretBroken(): Boolean =
        !preferences.getString(KEY_WEBDAV_CIPHER, null).isNullOrBlank() && webDavSecret() == null

    fun s3SecretBroken(): Boolean =
        !preferences.getString(KEY_S3_CIPHER, null).isNullOrBlank() && s3Secret() == null

    /** 凭据留空表示保留原值，避免设置页用掩码回填时把密钥覆盖掉。 */
    @Synchronized
    fun saveWebDav(url: String, username: String, remoteDir: String, secret: String?) {
        val editor = preferences.edit()
            .putString("type", CloudBackupConfig.Type.WEBDAV.name)
            .putString("webdavUrl", url.trim())
            .putString("webdavUser", username.trim())
            .putString("webdavDir", remoteDir.trim().trim('/'))
        if (!secret.isNullOrBlank()) editor.putString(KEY_WEBDAV_CIPHER, encrypt(secret))
        editor.commit()
    }

    @Synchronized
    fun saveS3(
        endpoint: String,
        region: String,
        bucket: String,
        accessKey: String,
        prefix: String,
        pathStyle: Boolean,
        secret: String?,
    ) {
        val editor = preferences.edit()
            .putString("type", CloudBackupConfig.Type.S3.name)
            .putString("s3Endpoint", endpoint.trim().trimEnd('/'))
            .putString("s3Region", region.trim().ifEmpty { "us-east-1" })
            .putString("s3Bucket", bucket.trim())
            .putString("s3AccessKey", accessKey.trim())
            .putString("s3Prefix", prefix.trim().trimStart('/'))
            .putBoolean("s3PathStyle", pathStyle)
        if (!secret.isNullOrBlank()) editor.putString(KEY_S3_CIPHER, encrypt(secret))
        editor.commit()
    }

    @Synchronized
    fun recordBackup(name: String, at: Long = System.currentTimeMillis()) {
        preferences.edit().putLong("lastBackupAt", at).putString("lastBackupName", name).commit()
    }

    @Synchronized
    fun saveSchedule(schedule: String, wifiOnly: Boolean, remindDays: Int) {
        val normalized = when (schedule.uppercase()) {
            CloudBackupConfig.AUTO_DAILY -> CloudBackupConfig.AUTO_DAILY
            CloudBackupConfig.AUTO_WEEKLY -> CloudBackupConfig.AUTO_WEEKLY
            else -> CloudBackupConfig.AUTO_OFF
        }
        preferences.edit()
            .putString("autoSchedule", normalized)
            .putBoolean("autoWifiOnly", wifiOnly)
            .putInt("remindDays", remindDays.coerceIn(0, 90))
            .commit()
    }

    @Synchronized
    fun recordAutoResult(result: String, at: Long = System.currentTimeMillis()) {
        preferences.edit().putLong("lastAutoAt", at).putString("lastAutoResult", result.take(120)).commit()
    }

    @Synchronized
    fun clear() {
        preferences.edit().clear().commit()
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return generator.generateKey()
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
    }

    private fun decrypt(value: String?): String? {
        if (value.isNullOrBlank()) return null
        val bytes = Base64.decode(value, Base64.NO_WRAP)
        if (bytes.size <= IV_SIZE) return null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, IV_SIZE)))
        return String(cipher.doFinal(bytes.copyOfRange(IV_SIZE, bytes.size)), Charsets.UTF_8)
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "cloud_backup_key_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_WEBDAV_CIPHER = "webdavSecretCipher"
        const val KEY_S3_CIPHER = "s3SecretCipher"
        const val IV_SIZE = 12
    }
}
