package net.ankio.ledger.update

import org.json.JSONObject

/**
 * 一个已发布的构建，来自 release 旁边的 update.json。
 *
 * 这份清单只放"判断要不要更新"和"校验下载是否完整"需要的东西：
 * 版本号用来比较，sha256 用来确认下载的字节没被换掉。真伪不靠清单——
 * Android 安装器会拒绝签名不一致的升级包，所以这里不需要内置公钥。
 */
data class UpdateManifest(
    val channel: String,
    val versionCode: Int,
    val versionName: String,
    val tag: String,
    val publishedAt: String,
    val minSdk: Int,
    val apkUrl: String,
    val apkSize: Long,
    val apkSha256: String,
    val notes: List<String>,
) {
    fun newerThan(currentVersionCode: Int): Boolean = versionCode > currentVersionCode

    companion object {
        const val SCHEMA = "huayoupu.update"
        private val SHA256 = Regex("[0-9a-f]{64}")

        /** 解析失败就抛 [IllegalArgumentException]，调用方统一转成"更新信息不可用"。 */
        fun parse(text: String): UpdateManifest {
            val root = JSONObject(text)
            val schema = root.optString("schema")
            require(schema == SCHEMA) { "更新清单格式不认识：$schema" }
            val apk = root.optJSONObject("apk") ?: error("更新清单缺少 apk")
            val url = apk.optString("url")
            require(url.startsWith("https://")) { "更新包地址必须是 https" }
            val hash = apk.optString("sha256").lowercase()
            require(SHA256.matches(hash)) { "更新包校验值无效" }
            val code = root.optInt("versionCode")
            require(code > 0) { "更新清单版本号无效" }
            val notes = root.optJSONArray("notes")
            return UpdateManifest(
                channel = root.optString("channel", "stable"),
                versionCode = code,
                versionName = root.optString("versionName", code.toString()),
                tag = root.optString("tag"),
                publishedAt = root.optString("publishedAt"),
                minSdk = root.optInt("minSdk", 30),
                apkUrl = url,
                apkSize = apk.optLong("size"),
                apkSha256 = hash,
                notes = when {
                    notes == null -> emptyList()
                    else -> (0 until notes.length()).mapNotNull { notes.optString(it).takeIf(String::isNotBlank) }
                },
            )
        }
    }
}
