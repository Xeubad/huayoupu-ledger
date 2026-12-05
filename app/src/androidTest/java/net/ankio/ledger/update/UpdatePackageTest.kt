package net.ankio.ledger.update

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * 更新包校验的现场验证：用真机上的真实 APK 走一遍拒绝路径，并确认 sha256 与系统的算法一致。
 *
 * 成功安装那条路径不能在这里跑——它需要更高 versionCode 且同签名的包，而且最后一步是
 * 系统安装器，不是本进程能替它决定的。
 */
@RunWith(AndroidJUnit4::class)
class UpdatePackageTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val updates = UpdatePackage(context)

    @Test
    fun sha256MatchesThePlatformDigest() {
        val file = File(context.cacheDir, "updates-hash-probe.bin").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(200_000) { (it % 251).toByte() })
        }
        val expected = java.security.MessageDigest.getInstance("SHA-256")
            .digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }
        assertEquals(expected, updates.sha256(file))
        file.delete()
    }

    @Test
    fun refusesTheInstalledBuildBecauseItIsNotNewer() {
        val installed = File(context.applicationInfo.sourceDir)
        val copy = File(context.cacheDir, "updates-self-probe.apk")
        installed.copyTo(copy, overwrite = true)
        val verdict = updates.inspect(copy)
        assertTrue("expected a rejection, got $verdict", verdict is UpdatePackage.Verdict.Rejected)
        assertTrue((verdict as UpdatePackage.Verdict.Rejected).reason.contains("不高于当前"))
        copy.delete()
    }

    @Test
    fun refusesSomethingThatIsNotAnApk() {
        val file = File(context.cacheDir, "updates-not-an-apk.bin").apply {
            parentFile?.mkdirs()
            writeText("this is not a zip")
        }
        val verdict = updates.inspect(file)
        assertTrue(verdict is UpdatePackage.Verdict.Rejected)
        assertTrue((verdict as UpdatePackage.Verdict.Rejected).reason.contains("不是可安装的 APK"))
        file.delete()
    }
}
