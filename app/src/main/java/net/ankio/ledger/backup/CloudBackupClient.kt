package net.ankio.ledger.backup

import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import okio.source
import java.io.File
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** 云端一个备份文件；size 为 0 表示服务端未给出大小。 */
data class CloudFile(val name: String, val size: Long, val modifiedAt: Long)

/**
 * 云存储只暴露备份需要的四个动作。
 * 客户端在 IO 线程调用；任何非 2xx 都以 CloudBackupException 结束。
 */
interface CloudBackupClient {
    fun list(): List<CloudFile>
    fun upload(name: String, file: File)
    fun download(name: String, target: File)
    fun delete(name: String)
    /** 轻量连通性与权限检查，失败直接抛出。 */
    fun check()
}

class CloudBackupException(message: String) : Exception(message)

/** 标准 WebDAV：PROPFIND 列目录、PUT/GET/DELETE 文件，Basic 认证。 */
class WebDavClient(
    private val directoryUrl: String,
    private val username: String,
    private val secret: String,
) : CloudBackupClient {
    private val root = directoryUrl.trimEnd('/') + "/"
    private val authorization = "Basic " + basicAuth(username, secret)

    override fun list(): List<CloudFile> {
        val request = builder(root)
            .method("PROPFIND", PROPFIND_BODY.toRequestBody(XML))
            .header("Depth", "1")
            .build()
        return execute(request, "").use { parseWebDavFiles(it.body.string(), root) }
    }

    override fun upload(name: String, file: File) {
        // 备份可能很大，按文件长度流式写入，避免整体读进内存。
        val body = object : RequestBody() {
            override fun contentType(): MediaType? = ZIP
            override fun contentLength(): Long = file.length()
            override fun writeTo(sink: BufferedSink) {
                file.source().use { source -> sink.writeAll(source) }
            }
        }
        execute(builder(objectUrl(name)).put(body).build(), name).close()
    }

    override fun download(name: String, target: File) {
        execute(builder(objectUrl(name)).get().build(), name).use { response ->
            response.body.byteStream().use { input -> target.outputStream().use { input.copyTo(it) } }
        }
    }

    override fun delete(name: String) {
        execute(builder(objectUrl(name)).delete().build(), name).close()
    }

    override fun check() {
        val request = builder(root)
            .method("PROPFIND", CHECK_BODY.toRequestBody(XML))
            .header("Depth", "0")
            .build()
        execute(request, "").close()
    }

    private fun builder(url: String): Request.Builder =
        Request.Builder().url(url).header("Authorization", authorization)

    private fun objectUrl(name: String): String = root + encodePath(name)

    private fun execute(request: Request, label: String): Response {
        val response = HTTP.newCall(request).execute()
        if (response.isSuccessful) return response
        val detail = runCatching { response.body.string().take(300) }.getOrDefault("")
        response.close()
        val target = if (label.isEmpty()) "目录" else label
        throw CloudBackupException("WebDAV $target 返回 ${response.code}${detail.takeIf { it.isNotBlank() }?.let { "：$it" }.orEmpty()}")
    }

    private companion object {
        val XML: MediaType = "application/xml; charset=utf-8".toMediaType()
        val PROPFIND_BODY = """<?xml version="1.0" encoding="utf-8"?>
            <d:propfind xmlns:d="DAV:"><d:prop>
            <d:displayname/><d:getcontentlength/><d:getlastmodified/>
            </d:prop></d:propfind>""".trimIndent()
        val CHECK_BODY = """<?xml version="1.0"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/></d:prop></d:propfind>"""
    }
}

/** S3 兼容存储（AWS S3、MinIO、R2 等），签名使用 AWS Signature V4。 */
class S3Client(
    endpoint: String,
    private val region: String,
    private val bucket: String,
    private val accessKey: String,
    private val secret: String,
    private val prefix: String,
    private val pathStyle: Boolean,
) : CloudBackupClient {
    private val endpointUrl = URL(endpoint.trimEnd('/'))
    private val normalizedPrefix = normalizeS3Prefix(prefix)

    override fun list(): List<CloudFile> {
        val all = mutableListOf<CloudFile>()
        var token: String? = null
        var page = 0
        do {
            val query = buildString {
                append("list-type=2")
                if (!token.isNullOrEmpty()) append("&continuation-token=").append(uriEncode(token, encodeSlash = true))
                append("&max-keys=1000")
                if (normalizedPrefix.isNotEmpty()) append("&prefix=").append(uriEncode(normalizedPrefix, encodeSlash = false))
            }
            val xml = execute(signed("GET", objectUrl("", query), EMPTY_SHA256), "").use { it.body.string() }
            all += parseS3Files(xml, normalizedPrefix)
            val truncated = tagValue(xml, "IsTruncated").equals("true", ignoreCase = true)
            token = if (truncated) tagValue(xml, "NextContinuationToken")?.let(::unescapeXml)?.takeIf { it.isNotEmpty() } else null
            page++
        } while (token != null && page < 20)
        return all
    }

    override fun upload(name: String, file: File) {
        val body = object : RequestBody() {
            override fun contentType(): MediaType? = ZIP
            override fun contentLength(): Long = file.length()
            override fun writeTo(sink: BufferedSink) {
                file.source().use { source -> sink.writeAll(source) }
            }
        }
        val key = normalizedPrefix + name
        execute(signed("PUT", objectUrl(key, ""), sha256Hex(file), body), key).close()
    }

    override fun download(name: String, target: File) {
        val key = normalizedPrefix + name
        execute(signed("GET", objectUrl(key, ""), EMPTY_SHA256), key).use { response ->
            response.body.byteStream().use { input -> target.outputStream().use { input.copyTo(it) } }
        }
    }

    override fun delete(name: String) {
        val key = normalizedPrefix + name
        execute(signed("DELETE", objectUrl(key, ""), EMPTY_SHA256), key).close()
    }

    override fun check() {
        // 优先用带 prefix 的 ListObjectsV2 校验地址、凭据、桶权限（兼容按前缀授权的策略）。
        val query = buildString {
            append("list-type=2&max-keys=1")
            if (normalizedPrefix.isNotEmpty()) append("&prefix=").append(uriEncode(normalizedPrefix, encodeSlash = false))
        }
        val request = signed("GET", objectUrl("", query), EMPTY_SHA256)
        val response = HTTP.newCall(request).execute()
        if (response.isSuccessful) {
            response.close()
            return
        }
        val code = response.code
        val detail = runCatching { response.body.string().take(600) }.getOrDefault("")
        response.close()
        // 部分轻量 S3 实现对 ListObjectsV2 返回 400/501 时，退回 HeadBucket 再确认一次。
        if (code == 400 || code == 501) {
            val headResponse = HTTP.newCall(signed("HEAD", objectUrl("", ""), EMPTY_SHA256)).execute()
            if (headResponse.isSuccessful) {
                headResponse.close()
                return
            }
            headResponse.close()
        }
        throw CloudBackupException(formatS3Error(code, detail, bucket))
    }

    private fun signed(method: String, url: URL, payloadHash: String, body: RequestBody? = null): Request {
        val signature = S3Signer.sign(method, url, payloadHash, accessKey, secret, region, Instant.now())
        val builder = Request.Builder().url(url.toString())
            .header("x-amz-date", signature.amzDate)
            .header("x-amz-content-sha256", payloadHash)
            .header("Authorization", signature.authorization)
        return when (method) {
            "GET" -> builder.get().build()
            "HEAD" -> builder.head().build()
            "DELETE" -> builder.delete().build()
            else -> builder.method(method, body).build()
        }
    }

    private fun execute(request: Request, label: String): Response {
        val response = HTTP.newCall(request).execute()
        if (response.isSuccessful) return response
        val detail = runCatching { response.body.string().take(600) }.getOrDefault("")
        response.close()
        throw CloudBackupException(formatS3Error(response.code, detail, label))
    }

    /** 路径风格把桶放进路径，虚拟主机风格把桶放进域名；保留反向代理的 base path 与端口。 */
    internal fun objectUrl(key: String, query: String): URL {
        val base = endpointUrl
        val basePath = base.path.trimEnd('/')
        val subPath = if (pathStyle) {
            if (key.isEmpty()) "/${encodePath(bucket)}/" else "/${encodePath(bucket)}/${encodePath(key)}"
        } else {
            if (key.isEmpty()) "/" else "/${encodePath(key)}"
        }
        val path = "$basePath$subPath"
        val authority = if (pathStyle) base.authority else {
            val port = if (base.port != -1) ":${base.port}" else ""
            "$bucket.${base.host}$port"
        }
        return URL("${base.protocol}://$authority$path" + if (query.isEmpty()) "" else "?$query")
    }
}

/**
 * AWS Signature V4 的纯签名部分，便于用官方向量做单元测试。
 * 额外请求头按名称排序后参与签名；这里不发起任何网络请求。
 */
internal object S3Signer {
    data class Signature(val amzDate: String, val authorization: String, val signature: String)

    fun sign(
        method: String,
        url: URL,
        payloadHash: String,
        accessKey: String,
        secret: String,
        region: String,
        at: Instant,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Signature {
        val amzDate = DATE_FORMAT.format(at)
        val date = amzDate.substring(0, 8)
        val headers = sortedMapOf<String, String>()
        headers["host"] = url.host + if (url.port != -1 && url.port != url.defaultPort) ":${url.port}" else ""
        headers["x-amz-content-sha256"] = payloadHash
        headers["x-amz-date"] = amzDate
        extraHeaders.forEach { (key, value) -> headers[key.lowercase()] = value.trim() }

        val canonicalHeaders = headers.entries.joinToString("") { (key, value) ->
            "$key:${value.replace(Regex("\\s+"), " ")}\n"
        }
        val signedHeaders = headers.keys.joinToString(";")
        val canonicalRequest = listOf(
            method,
            url.path.ifEmpty { "/" },
            canonicalQuery(url.query),
            canonicalHeaders,
            signedHeaders,
            payloadHash,
        ).joinToString("\n")

        val scope = "$date/$region/s3/aws4_request"
        val stringToSign = listOf(
            "AWS4-HMAC-SHA256", amzDate, scope, sha256Hex(canonicalRequest.toByteArray(Charsets.UTF_8)),
        ).joinToString("\n")
        val signature = hmacHex(signingKey(secret, date, region), stringToSign)
        val authorization = "AWS4-HMAC-SHA256 Credential=$accessKey/$scope, " +
            "SignedHeaders=$signedHeaders, Signature=$signature"
        return Signature(amzDate, authorization, signature)
    }

    private fun signingKey(secret: String, date: String, region: String): ByteArray {
        val kDate = hmac(("AWS4$secret").toByteArray(Charsets.UTF_8), date)
        val kRegion = hmac(kDate, region)
        val kService = hmac(kRegion, "s3")
        return hmac(kService, "aws4_request")
    }
}

/** WebDAV 的 207 响应：按 response 块取 href、大小和修改时间，跳过目录自身。 */
internal fun parseWebDavFiles(xml: String, rootPath: String): List<CloudFile> {
    val rootName = rootPath.trimEnd('/').substringAfterLast('/')
    return responseBlocks(xml).mapNotNull { block ->
        val href = tagValue(block, "href") ?: return@mapNotNull null
        val path = runCatching { URI(href).path }.getOrNull() ?: href
        val decoded = runCatching { URLDecoder.decode(path.replace("+", "%2B"), "UTF-8") }.getOrDefault(path)
        if (decoded.endsWith("/")) return@mapNotNull null
        val name = decoded.trimEnd('/').substringAfterLast('/')
        if (name.isEmpty() || name == rootName) return@mapNotNull null
        CloudFile(name, tagValue(block, "getcontentlength")?.toLongOrNull() ?: 0L, parseHttpDate(tagValue(block, "getlastmodified")))
    }
}

/** S3 ListObjectsV2：取 Contents 里的 Key、Size、LastModified，兼容命名空间前缀与 XML 转义。 */
internal fun parseS3Files(xml: String, prefix: String): List<CloudFile> {
    return Regex("(?is)<(?:[a-z0-9_-]+:)?Contents\\b[^>]*>(.*?)</(?:[a-z0-9_-]+:)?Contents>").findAll(xml).mapNotNull { match ->
        val block = match.groupValues[1]
        val rawKey = tagValue(block, "Key") ?: return@mapNotNull null
        val key = unescapeXml(rawKey)
        if (key.endsWith("/")) return@mapNotNull null
        val name = if (prefix.isNotEmpty() && key.startsWith(prefix)) key.removePrefix(prefix) else key
        CloudFile(name, tagValue(block, "Size")?.toLongOrNull() ?: 0L, parseIsoInstant(tagValue(block, "LastModified")))
    }.toList()
}

internal fun normalizeS3Prefix(prefix: String): String {
    val trimmed = prefix.trim().trimStart('/')
    return when {
        trimmed.isEmpty() -> ""
        trimmed.endsWith("/") -> trimmed
        else -> "$trimmed/"
    }
}

internal fun formatS3Error(code: Int, detail: String, label: String): String {
    val errCode = tagValue(detail, "Code")?.let(::unescapeXml).orEmpty()
    val errMsg = tagValue(detail, "Message")?.let(::unescapeXml).orEmpty()
    val hint = when (errCode) {
        "SignatureDoesNotMatch" -> "签名不匹配（请检查 Secret Key、区域或路径风格设置）"
        "InvalidAccessKeyId" -> "Access Key 无效"
        "AccessDenied" -> "访问被拒绝（请检查存储桶与前缀读写权限）"
        "NoSuchBucket" -> "存储桶不存在"
        "AuthorizationHeaderMalformed" -> "签名头或区域不匹配（MinIO / RustFS 默认区域通常为 us-east-1）"
        "RequestTimeTooSkewed" -> "设备时间与服务器偏差过大，请校准系统时间"
        else -> null
    }
    val target = if (label.isEmpty()) "" else " $label"
    val suffix = when {
        hint != null -> hint
        errCode.isNotEmpty() && errMsg.isNotEmpty() -> "$errCode：$errMsg"
        errCode.isNotEmpty() -> errCode
        detail.isNotBlank() -> detail.take(200)
        else -> ""
    }
    return "S3$target 返回 $code${suffix.takeIf { it.isNotBlank() }?.let { "：$it" }.orEmpty()}"
}

private fun unescapeXml(text: String): String = text
    .replace("&amp;", "&")
    .replace("&lt;", "<")
    .replace("&gt;", ">")
    .replace("&quot;", "\"")
    .replace("&apos;", "'")

private fun responseBlocks(xml: String): List<String> =
    Regex("(?is)<(?:[a-z0-9]+:)?response\\b[^>]*>(.*?)</(?:[a-z0-9]+:)?response>")
        .findAll(xml).map { it.groupValues[1] }.toList()

private fun tagValue(block: String, tag: String): String? =
    Regex("(?is)<(?:[a-z0-9_-]+:)?$tag\\b[^>]*>(.*?)</(?:[a-z0-9_-]+:)?$tag>")
        .find(block)?.groupValues?.get(1)?.trim()

private fun parseHttpDate(value: String?): Long =
    value?.let { runCatching { java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.parse(it, Instant::from).toEpochMilli() }.getOrNull() } ?: 0L

private fun parseIsoInstant(value: String?): Long = value?.let {
    runCatching { Instant.parse(it).toEpochMilli() }.getOrElse { _ ->
        runCatching { java.time.OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull()
    }
} ?: 0L

/** 参数编码遵循 RFC 3986；S3 路径段需要把斜杠也编码，前缀则保留斜杠。 */
internal fun uriEncode(value: String, encodeSlash: Boolean): String = buildString {
    for (byte in value.toByteArray(Charsets.UTF_8)) {
        val char = byte.toInt() and 0xFF
        val unreserved = char in 'A'.code..'Z'.code || char in 'a'.code..'z'.code ||
            char in '0'.code..'9'.code || char == '-'.code || char == '_'.code ||
            char == '.'.code || char == '~'.code
        when {
            unreserved -> append(char.toChar())
            char == '/'.code && !encodeSlash -> append('/')
            // SigV4 要求路径与参数的百分号编码使用大写十六进制。
            else -> append('%').append(HEX_UPPER[char shr 4]).append(HEX_UPPER[char and 0x0F])
        }
    }
}

internal fun encodePath(path: String): String = path.split('/').joinToString("/") { uriEncode(it, encodeSlash = true) }

/** query 已按调用方编码，这里按参数名（再按值）排序，符合 SigV4 规范。 */
internal fun canonicalQuery(query: String?): String {
    if (query.isNullOrEmpty()) return ""
    return query.split('&')
        .filter { it.isNotEmpty() }
        .map { part ->
            val eq = part.indexOf('=')
            if (eq < 0) part to "" else part.substring(0, eq) to part.substring(eq + 1)
        }
        .sortedWith(compareBy({ it.first }, { it.second }))
        .joinToString("&") { "${it.first}=${it.second}" }
}

private fun basicAuth(user: String, secret: String): String =
    java.util.Base64.getEncoder().encodeToString("$user:$secret".toByteArray(Charsets.UTF_8))

internal fun sha256Hex(file: File): String = file.inputStream().use { input ->
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        digest.update(buffer, 0, read)
    }
    digest.digest().toHex()
}

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

private fun hmac(key: ByteArray, value: String): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    return mac.doFinal(value.toByteArray(Charsets.UTF_8))
}

private fun hmacHex(key: ByteArray, value: String): String = hmac(key, value).toHex()

private fun ByteArray.toHex(): String = buildString(size * 2) {
    for (byte in this@toHex) {
        val value = byte.toInt() and 0xFF
        append(HEX[value shr 4]).append(HEX[value and 0x0F])
    }
}

/** WebDAV 与 S3 共用连接池；超时按大备份上传下载留足余量。 */
private val HTTP: OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(120, TimeUnit.SECONDS)
    .writeTimeout(120, TimeUnit.SECONDS)
    .build()

private val ZIP: MediaType = "application/zip".toMediaType()

internal const val EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
private const val HEX = "0123456789abcdef"
private const val HEX_UPPER = "0123456789ABCDEF"
private val DATE_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
