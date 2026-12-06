package net.ankio.ledger.backup

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.ankio.ledger.LedgerApp
import net.ankio.ledger.core.Capture
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.ParsedBill
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.core.Source
import net.ankio.ledger.data.LedgerArchive
import net.ankio.ledger.data.LedgerRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 完整链路：合成账单 → 生成 ZIP → 上传 → 列目录 → 下载恢复 → 删除。 */
@RunWith(AndroidJUnit4::class)
class CloudBackupServiceTest {
    @Test
    fun zipBackupRoundTripsThroughWebDav() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as LedgerApp
        val settings = CloudBackupSettings(app)
        settings.clear()
        val stored = mutableMapOf<String, ByteArray>()
        FakeCloudServer { method, path, _, body ->
            when (method) {
                "PUT" -> {
                    stored[path] = body
                    FakeCloudResponse(200, "")
                }
                "GET" -> FakeCloudResponse(200, "", bytes = stored[path] ?: error("缺少 $path"))
                "PROPFIND" -> FakeCloudResponse(207, listing(stored))
                "DELETE" -> {
                    stored.remove(path)
                    FakeCloudResponse(204, "")
                }
                else -> FakeCloudResponse(405, "")
            }
        }.use { server ->
            settings.saveWebDav("http://127.0.0.1:${server.port}/dav", "", "", "testsecret")
            val service = CloudBackupService(settings, app.store, app.channels, app.cacheDir)
            val at = System.currentTimeMillis()
            val saved = app.store.saveEdited(
                LedgerRecord(
                    capture = Capture(Source.MANUAL, "cloud-backup-test", "", at),
                    bill = ParsedBill(1234, Direction.EXPENSE, "合成云备份商户", "餐饮", at, null, true, ""),
                    state = RecordState.POSTED,
                ),
            )
            try {
                val name = service.backup()
                assertTrue(name.endsWith(".zip"))
                assertEquals(setOf("/dav/$name"), stored.keys)
                assertEquals(1, service.list().size)

                // 上传的 ZIP 能被现有完整备份解析，说明内容和本地导出一致。
                stored.values.single().inputStream().use { input ->
                    LedgerArchive.read(input, app.cacheDir).use { prepared ->
                        assertEquals(1, prepared.recordCount)
                    }
                }

                // 删掉本机记录再恢复，验证备份里确实带着这笔账。
                app.store.delete(saved.id)
                assertTrue(service.restore(name) >= 1)
                assertTrue(app.store.all().any { it.bill.merchant == "合成云备份商户" })
                service.delete(name)
                assertTrue(stored.isEmpty())
            } finally {
                app.store.all().filter { it.bill.merchant == "合成云备份商户" }.forEach { app.store.delete(it.id) }
                settings.clear()
            }
        }
    }

    /** PROPFIND 返回目录里的每个 ZIP；和真实 WebDAV 一样跳过目录自身。 */
    private fun listing(stored: Map<String, ByteArray>): String = buildString {
        append("""<d:multistatus xmlns:d="DAV:">""")
        append("""<d:response><d:href>/dav/</d:href><d:propstat><d:prop><d:getcontentlength>0</d:getcontentlength></d:prop></d:propstat></d:response>""")
        stored.forEach { (path, bytes) ->
            append("<d:response><d:href>$path</d:href><d:propstat><d:prop>")
            append("<d:getcontentlength>${bytes.size}</d:getcontentlength>")
            append("</d:prop></d:propstat></d:response>")
        }
        append("</d:multistatus>")
    }
}
