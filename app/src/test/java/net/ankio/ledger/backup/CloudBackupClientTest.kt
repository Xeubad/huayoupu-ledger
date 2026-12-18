package net.ankio.ledger.backup

import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.URL
import java.time.Instant

class CloudBackupClientTest {
    /**
     * SigV4 对拍：期望值由一份独立的 Python 实现按同一规范算出，
     * 覆盖 host/range/x-amz-* 的排序、规范请求哈希和最终签名。
     */
    @Test
    fun s3SignatureMatchesIndependentImplementation() {
        val signed = S3Signer.sign(
            method = "GET",
            url = URL("https://examplebucket.s3.amazonaws.com/test.txt"),
            payloadHash = EMPTY_SHA256,
            accessKey = "AKID" + "EXAMPLE",
            secret = "testsecret",
            region = "us-east-1",
            at = Instant.parse("2013-05-24T00:00:00Z"),
            extraHeaders = mapOf("range" to "bytes=0-9"),
        )
        assertEquals("2b58629d23681167b06ec4d8d95b6ff30aa61839fe59998bf7c2809f13e50075", signed.signature)
        assertEquals("20130524T000000Z", signed.amzDate)
    }

    @Test
    fun s3PathEncodingKeepsSlashPerSegment() {
        assertEquals("huayoupu/%E8%B4%A6%E5%8D%95%20a.zip", encodePath("huayoupu/账单 a.zip"))
        assertEquals("huayoupu/", uriEncode("huayoupu/", encodeSlash = false))
    }

    @Test
    fun webDavListingSkipsDirectoryAndDecodesName() {
        val xml = """
            <d:multistatus xmlns:d="DAV:">
              <d:response><d:href>/dav/huayoupu/</d:href><d:propstat><d:prop>
                <d:getcontentlength>0</d:getcontentlength></d:prop></d:propstat></d:response>
              <d:response><d:href>/dav/huayoupu/a%20b.zip</d:href><d:propstat><d:prop>
                <d:getcontentlength>99</d:getcontentlength>
                <d:getlastmodified>Wed, 01 Jan 2026 00:00:00 GMT</d:getlastmodified>
              </d:prop></d:propstat></d:response>
            </d:multistatus>
        """.trimIndent()
        val files = parseWebDavFiles(xml, "/dav/huayoupu/")
        assertEquals(1, files.size)
        assertEquals("a b.zip", files[0].name)
        assertEquals(99L, files[0].size)
    }

    @Test
    fun s3ListingStripsConfiguredPrefix() {
        val xml = """
            <ListBucketResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
              <Name>bucket</Name><Prefix>huayoupu/</Prefix>
              <Contents><Key>huayoupu/backup.zip</Key>
                <LastModified>2026-01-01T00:00:00.000Z</LastModified><Size>12</Size></Contents>
              <Contents><Key>huayoupu/</Key><Size>0</Size></Contents>
            </ListBucketResult>
        """.trimIndent()
        val files = parseS3Files(xml, "huayoupu/")
        assertEquals(1, files.size)
        assertEquals("backup.zip", files[0].name)
        assertEquals(12L, files[0].size)
    }

    @Test
    fun s3ListingSupportsNamespacesEntitiesAndOffsetTime() {
        val xml = """
            <s3:ListBucketResult xmlns:s3="http://s3.amazonaws.com/doc/2006-03-01/">
              <s3:Contents><s3:Key>huayoupu/a&amp;b.zip</s3:Key>
                <s3:LastModified>2026-01-01T00:00:00+00:00</s3:LastModified><s3:Size>42</s3:Size></s3:Contents>
            </s3:ListBucketResult>
        """.trimIndent()
        val files = parseS3Files(xml, "huayoupu/")
        assertEquals(1, files.size)
        assertEquals("a&b.zip", files[0].name)
        assertEquals(42L, files[0].size)
        assertEquals(Instant.parse("2026-01-01T00:00:00Z").toEpochMilli(), files[0].modifiedAt)
    }

    @Test
    fun s3ObjectUrlPreservesProxyBasePathAndPrefixNormalization() {
        val pathClient = S3Client("https://proxy.example.com/minio", "us-east-1", "ledger", "ak", "sk", "huayoupu", true)
        assertEquals(
            "https://proxy.example.com/minio/ledger/?list-type=2&max-keys=1",
            pathClient.objectUrl("", "list-type=2&max-keys=1").toString(),
        )
        assertEquals(
            "https://proxy.example.com/minio/ledger/huayoupu/a.zip",
            pathClient.objectUrl("huayoupu/a.zip", "").toString(),
        )
        assertEquals("huayoupu/", normalizeS3Prefix(" /huayoupu "))
        assertEquals("", normalizeS3Prefix("   "))
    }

    @Test
    fun s3CanonicalQuerySortsByParamNameAndFormatsError() {
        assertEquals("list=1&list-type=2", canonicalQuery("list-type=2&list=1"))
        val msg = formatS3Error(403, "<Error><Code>SignatureDoesNotMatch</Code><Message>bad</Message></Error>", "ledger")
        assertEquals("S3 ledger 返回 403：签名不匹配（请检查 Secret Key、区域或路径风格设置）", msg)
    }
}
