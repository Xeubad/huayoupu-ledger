package net.ankio.ledger.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.ankio.ledger.backup.CloudBackupClient
import net.ankio.ledger.backup.CloudBackupService
import net.ankio.ledger.backup.CloudBackupSettings
import net.ankio.ledger.capture.ChannelSettings
import net.ankio.ledger.core.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class RestoreConsistencyTest {
    private val prefix = "restore-${UUID.randomUUID()}"
    // 隔离测试配置和运行时，不接触应用的实际采集队列或云端配置。
    private val context = object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            super.getSharedPreferences("$prefix-$name", mode)
    }
    private val cache = File(context.cacheDir, prefix).apply { check(mkdirs()) }
    private val screenshots = ScreenshotStore(context, "$prefix-shots")
    private val source = LedgerStore(context, "$prefix-source.db", screenshots)
    private val target = LedgerStore(context, "$prefix-target.db", screenshots)
    private val channels = ChannelSettings(context).apply {
        setWechatAuto(true)
        set(ChannelSettings.Channel.OCR, true)
    }
    private val at = 1_790_000_000_000L
    private val merchant = "合成茶铺"
    private val key = requireNotNull(MerchantNames.key(merchant))

    @After fun close() {
        source.close()
        target.close()
        screenshots.close()
    }

    private class MemoryCloud : CloudBackupClient {
        var bytes = byteArrayOf()
        override fun upload(name: String, file: File) { bytes = file.readBytes() }
        override fun download(name: String, target: File) { target.writeBytes(bytes) }
        override fun list() = error("不应列目录")
        override fun check() = error("不应检查连接")
        override fun delete(name: String) = error("不应删除备份")
    }

    private fun cloud(store: LedgerStore) = CloudBackupService(CloudBackupSettings(context), store, channels, cache)

    private fun record(direction: Direction, note: String) = LedgerRecord(
        capture = Capture(Source.OCR, "com.taobao.taobao", "合成实付款22.50", at),
        bill = ParsedBill(2250, direction, merchant, "购物", at, "synthetic-${UUID.randomUUID()}", true, "", true),
        state = RecordState.POSTED, note = note, tags = listOf("测试"),
    )

    private fun localRestore(bytes: ByteArray) = LedgerArchive.read(bytes.inputStream(), cache).use {
        LedgerArchive.restoreAndPause(target, it, channels)
    }

    private fun roundTrip(viaCloud: Boolean) {
        val profiles = Direction.entries.flatMap { direction ->
            (0..500).map { index ->
                MerchantProfile(if (index == 500) key else "store-$index", direction,
                    "合成商户$index", "原分类", source = MerchantProfiles.SOURCE_AUTO, updatedAt = at + index)
            }
        }
        assertEquals(1002, source.mergeMerchantProfiles(profiles))
        source.merge(listOf(record(Direction.EXPENSE, "合成账单")))
        Direction.entries.forEach { source.rememberMerchant(record(it, "手工修改")) }
        val expected = Direction.entries.flatMap { source.recentProfiles(it, 5001) }.toSet()
        assertEquals(1002, expected.size)
        assertEquals(2, expected.count { it.merchantKey == key && it.note == "手工修改" && it.source == "user" })
        val json = LedgerBackup.decode(LedgerBackup.encode(source, channels).byteInputStream())
        assertEquals(expected, json.merchantProfiles.toSet())

        val client = MemoryCloud()
        val name = if (viaCloud) cloud(source).backup(client) else ""
        val local = ByteArrayOutputStream()
        if (!viaCloud) LedgerArchive.write(source, channels, local)
        fun restore() = if (viaCloud) cloud(target).restore(name, client) else localRestore(local.toByteArray())
        val generation = channels.automaticGeneration("com.tencent.mm")
        val ocrGeneration = channels.generation(ChannelSettings.Channel.OCR)
        assertEquals(1, restore())
        Direction.entries.forEach { direction ->
            val restored = target.recentProfiles(direction, 5001)
            assertEquals(501, restored.size)
            assertEquals(expected.filter { it.direction == direction }.toSet(), restored.toSet())
        }
        assertFalse(channels.captureEnabled())
        assertTrue(channels.automaticGeneration("com.tencent.mm") > generation)
        assertTrue(channels.generation(ChannelSettings.Channel.OCR) > ocrGeneration)
        val reopened = ChannelSettings(context)
        assertFalse(reopened.captureEnabled())
        assertEquals(setOf("com.tencent.mm"), reopened.selectedAutoPackages())
        reopened.setAutomaticEnabled(true)
        assertTrue(reopened.wechatAutoEnabled())
        target.rememberMerchant(record(Direction.EXPENSE, "本机新修改"))
        assertEquals(0, restore())
        assertFalse(reopened.captureEnabled())
        assertEquals("本机新修改", target.merchantProfile(key, Direction.EXPENSE)?.note)
        assertEquals(1, target.all().size)
    }

    @Test fun localZipRoundTrip() = roundTrip(viaCloud = false)
    @Test fun memoryCloudRoundTrip() = roundTrip(viaCloud = true)

    @Test fun restoreFailurePreservesRecordsProfilesAndSwitches() {
        source.merge(listOf(record(Direction.EXPENSE, "待恢复")))
        source.rememberMerchant(record(Direction.EXPENSE, "待恢复"))
        target.rememberMerchant(record(Direction.INCOME, "已有"))
        val client = MemoryCloud()
        val name = cloud(source).backup(client)
        target.writableDatabase.execSQL("""CREATE TRIGGER reject_profile BEFORE INSERT ON merchant_profiles
            BEGIN SELECT RAISE(ABORT, 'synthetic failure'); END""")
        val generation = channels.automaticGeneration("com.tencent.mm")
        assertTrue(runCatching { localRestore(client.bytes) }.exceptionOrNull() is android.database.sqlite.SQLiteException)
        client.bytes = byteArrayOf(1, 2, 3)
        assertTrue(runCatching { cloud(target).restore(name, client) }.isFailure)
        assertTrue(target.all().isEmpty())
        assertNull(target.merchantProfile(key, Direction.EXPENSE))
        assertEquals("已有", target.merchantProfile(key, Direction.INCOME)?.note)
        assertEquals(generation, channels.automaticGeneration("com.tencent.mm"))
        assertTrue(channels.wechatAutoEnabled())
        assertTrue(channels.enabled(ChannelSettings.Channel.OCR))
    }

    @Test fun overflowFailsBeforeOutputOrUpload() {
        val profiles = (0..5000).map { MerchantProfile("key-$it", Direction.EXPENSE, "商户$it", "购物") }
        assertEquals(5001, source.mergeMerchantProfiles(profiles))
        val output = ByteArrayOutputStream()
        val client = MemoryCloud()
        val localError = runCatching { LedgerArchive.write(source, channels, output) }.exceptionOrNull()
        val cloudError = runCatching { cloud(source).backup(client) }.exceptionOrNull()
        assertTrue(localError is LedgerBackup.ProfileLimitExceeded)
        assertTrue(cloudError is LedgerBackup.ProfileLimitExceeded)
        assertEquals(0, output.size())
        assertEquals(0, client.bytes.size)
    }
}
