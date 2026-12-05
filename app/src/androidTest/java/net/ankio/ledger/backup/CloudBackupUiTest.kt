package net.ankio.ledger.backup

import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.ankio.ledger.LedgerApp
import net.ankio.ledger.WebUiProbe
import net.ankio.ledger.ui.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 验证云端备份面板能打开、表单能保存，凭据经 KeyStore 加密后可读回。 */
@RunWith(AndroidJUnit4::class)
class CloudBackupUiTest {
    @Test
    fun cloudBackupFormSavesWebDavAndS3() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as LedgerApp
        app.cloudBackupSettings.clear()
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.ready()
                web.run("showCloudBackup()")
                web.await("document.getElementById('sheet').open && !!document.getElementById('cloud-url')")

                // WebDAV：填表后点保存，走真实桥接和 Keystore。
                web.run(
                    """
                    document.getElementById('cloud-url').value='https://dav.example.com/dav/huayoupu';
                    document.getElementById('cloud-user').value='demo';
                    document.getElementById('cloud-secret').value='demo-secret';
                    document.getElementById('cloud-dir').value='huayoupu';
                    document.getElementById('cloud-save').click();
                    """.trimIndent(),
                )
                SystemClock.sleep(300)
                val webdav = app.cloudBackupSettings.config()
                assertEquals("https://dav.example.com/dav/huayoupu", webdav.webdav.url)
                assertEquals("demo", webdav.webdav.username)
                assertTrue(webdav.webdav.hasSecret)
                assertEquals("demo-secret", app.cloudBackupSettings.webDavSecret())
                assertTrue(webdav.ready())

                // S3：切换类型会重建表单，再保存一组 S3 配置。
                web.run("document.querySelector('input[name=\"cloud-type\"][value=\"S3\"]').click()")
                web.await("!!document.getElementById('cloud-endpoint')")
                web.run(
                    """
                    document.getElementById('cloud-endpoint').value='https://s3.example.com';
                    document.getElementById('cloud-region').value='us-east-1';
                    document.getElementById('cloud-bucket').value='ledger';
                    document.getElementById('cloud-access').value='access-key';
                    document.getElementById('cloud-secret').value='secret-key';
                    document.getElementById('cloud-prefix').value='huayoupu/';
                    document.getElementById('cloud-save').click();
                    """.trimIndent(),
                )
                SystemClock.sleep(300)
                val s3 = app.cloudBackupSettings.config()
                assertEquals(CloudBackupConfig.Type.S3, s3.type)
                assertEquals("ledger", s3.s3.bucket)
                assertEquals("access-key", s3.s3.accessKey)
                assertEquals("secret-key", app.cloudBackupSettings.s3Secret())
                assertTrue(s3.ready())
            }
        } finally {
            app.cloudBackupSettings.clear()
        }
    }

}
