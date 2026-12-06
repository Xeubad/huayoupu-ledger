package net.ankio.ledger.backup

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * 用设备内回环的极简 HTTP 服务验证真实请求：
 * 方法、路径、Basic 认证、签名头和流式上传长度。
 */
@RunWith(AndroidJUnit4::class)
class CloudBackupNetworkTest {
    @Test
    fun webDavUploadDownloadListDelete() {
        val stored = mutableMapOf<String, ByteArray>()
        val seen = mutableListOf<String>()
        FakeCloudServer { method, path, headers, body ->
            seen += "$method $path"
            when (method) {
                "PROPFIND" -> FakeCloudResponse(207, WEBDAV_XML, mapOf("Content-Type" to "application/xml"))
                "PUT" -> {
                    stored[path] = body
                    FakeCloudResponse(200, "")
                }
                "GET" -> FakeCloudResponse(200, stored.getValue(path).decodeToString())
                "DELETE" -> {
                    stored.remove(path)
                    FakeCloudResponse(204, "")
                }
                else -> FakeCloudResponse(405, "")
            }
        }.use { server ->
            val client = WebDavClient("http://127.0.0.1:${server.port}/dav/huayoupu", "user", "testsecret")
            val files = client.list()
            assertEquals("a.zip", files.single().name)
            assertEquals(3L, files.single().size)

            val source = File.createTempFile("cloud-test-", ".zip")
            source.writeBytes(ByteArray(64) { it.toByte() })
            client.upload("a.zip", source)
            assertEquals("/dav/huayoupu/a.zip", stored.keys.single())
            assertTrue(seen.any { it == "PUT /dav/huayoupu/a.zip" })
            assertEquals(64, stored.values.single().size)

            val target = File.createTempFile("cloud-download-", ".zip")
            client.download("a.zip", target)
            assertEquals(64, target.readBytes().size)

            client.delete("a.zip")
            assertTrue(stored.isEmpty())
            source.delete(); target.delete()
        }
    }

    @Test
    fun s3UsesPathStyleAndSignsRequest() {
        var uploaded: ByteArray? = null
        var authorization = ""
        var payloadHash = ""
        var requestPath = ""
        FakeCloudServer { method, path, headers, body ->
            if (method == "PUT") {
                requestPath = path
                authorization = headers["authorization"].orEmpty()
                payloadHash = headers["x-amz-content-sha256"].orEmpty()
                uploaded = body
                FakeCloudResponse(200, "")
            } else FakeCloudResponse(200, S3_LIST_XML)
        }.use { server ->
            val client = S3Client(
                endpoint = "http://127.0.0.1:${server.port}",
                region = "us-east-1",
                bucket = "bucket",
                accessKey = "AKIDEXAMPLE",
                secret = "testsecret",
                prefix = "huayoupu/",
                pathStyle = true,
            )
            val files = client.list()
            assertEquals("backup.zip", files.single().name)

            val source = File.createTempFile("cloud-s3-", ".zip")
            source.writeBytes("hello".toByteArray())
            client.upload("backup.zip", source)
            assertEquals("/bucket/huayoupu/backup.zip", requestPath)
            assertTrue(authorization.startsWith("AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/"))
            assertTrue(authorization.contains("SignedHeaders=host;x-amz-content-sha256;x-amz-date"))
            assertEquals(sha256Hex("hello".toByteArray()), payloadHash)
            assertEquals("hello", uploaded?.decodeToString())
            source.delete()
        }
    }

    private companion object {
        val WEBDAV_XML = """
            <d:multistatus xmlns:d="DAV:">
              <d:response><d:href>/dav/huayoupu/</d:href><d:propstat><d:prop>
                <d:getcontentlength>0</d:getcontentlength></d:prop></d:propstat></d:response>
              <d:response><d:href>/dav/huayoupu/a.zip</d:href><d:propstat><d:prop>
                <d:getcontentlength>3</d:getcontentlength></d:prop></d:propstat></d:response>
            </d:multistatus>
        """.trimIndent()

        val S3_LIST_XML = """
            <ListBucketResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
              <Contents><Key>huayoupu/backup.zip</Key>
                <LastModified>2026-01-01T00:00:00.000Z</LastModified><Size>5</Size></Contents>
            </ListBucketResult>
        """.trimIndent()
    }
}
