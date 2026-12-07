package net.ankio.ledger

import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 更新包要交给系统安装器，前提是 FileProvider 真的声明了：
 * 少一条 <provider> 时 getUriForFile 直接抛异常，界面上只看到「无法打开系统安装器」。
 */
@RunWith(AndroidJUnit4::class)
class UpdateInstallerTest {
    private val context = ApplicationProvider.getApplicationContext<LedgerApp>()

    @Test
    fun updatePackageUriIsReadableAndHandedToInstaller() {
        val directory = File(context.cacheDir, "updates").apply { mkdirs() }
        val apk = File(directory, "probe.apk").apply { writeBytes(byteArrayOf(0x50, 0x4b, 0x03, 0x04)) }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", apk)
        assertTrue("authority 应是应用自己的 updates", uri.authority == "${context.packageName}.updates")
        // 真正能被安装器读到：provider 的 paths 配错时这里会抛 FileNotFoundException。
        context.contentResolver.openInputStream(uri).use { stream ->
            assertNotNull(stream)
            assertTrue((stream!!.read()) >= 0)
        }
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val resolved = context.packageManager.resolveActivity(intent, 0)
        assertNotNull("系统里应有能处理 apk 的应用（PackageInstaller）", resolved)
        apk.delete()
    }
}
