package net.ankio.ledger

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import net.ankio.ledger.ui.MainActivity
import net.ankio.ledger.ui.updateInstallerIntent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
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
        val installer = ComponentName("test.installer", "test.installer.Confirm")
        for (action in listOf(Intent.ACTION_VIEW, Intent.ACTION_INSTALL_PACKAGE)) {
            val intent = updateInstallerIntent(action, uri, installer)
            assertEquals(action, intent.action)
            assertEquals(installer, intent.component)
            assertEquals(uri, intent.data)
            assertEquals("application/vnd.android.package-archive", intent.type)
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, intent.flags)
        }
        val authority = "${context.packageName}.updates"
        val provider = checkNotNull(context.packageManager.resolveContentProvider(authority, 0))
        assertFalse(provider.exported)
        assertTrue(provider.grantUriPermissions)
        assertThrows(IllegalArgumentException::class.java) {
            FileProvider.getUriForFile(context, authority, File(context.cacheDir, "private.apk"))
        }
    }

    @Test fun sandboxCannotConnectOrRequestInstallation() {
        val permissions = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions.orEmpty().toSet()
        assertEquals(BuildConfig.ONLINE_UPDATE, "android.permission.REQUEST_INSTALL_PACKAGES" in permissions)
        if (context.packageName.endsWith(".deviceqa")) {
            assertFalse(BuildConfig.ONLINE_UPDATE)
            assertFalse("android.permission.INTERNET" in permissions)
            assertFalse("android.permission.ACCESS_NETWORK_STATE" in permissions)
        }
    }

    @Test fun sandboxNativeUpdateEntryShowsDisabledStateWithoutOnlineControls() {
        assumeTrue(context.packageName.endsWith(".deviceqa"))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            WebUiProbe(scenario).ready()
            scenario.onActivity { activity ->
                assertFalse(activity.forkUpdateOnline())
                activity.setForkUpdateAuto(true)
                assertFalse(activity.forkUpdateAutoEnabled())
                activity.updateEntry()
            }
            instrumentation.waitForIdleSync()
            val sheet = checkNotNull(instrumentation.uiAutomation.rootInActiveWindow)
            assertTrue(sheet.findAccessibilityNodeInfosByText("设备测试版已禁用在线更新").isNotEmpty())
            for (label in listOf("检查更新", "自动检查更新", "更新线路")) {
                assertTrue("测试版不应提供 $label", sheet.findAccessibilityNodeInfosByText(label).isEmpty())
            }
        }
    }
}
