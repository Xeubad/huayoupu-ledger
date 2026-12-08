package net.ankio.ledger.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import net.ankio.ledger.R
import net.ankio.ledger.ui.MainActivity

/**
 * 前台服务保活：无障碍服务与进程同生共死，进程被系统回收时无障碍会被一起解绑。
 * 这里在识别启用期间挂一个特殊用途前台服务，把进程优先级提到前台，降低被回收的概率。
 * 只在无障碍已连接且用户启用识别时启动；连接断开立即停止，不留孤儿通知。
 */
class CaptureKeepAliveService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(ID, notification)
        // 无障碍一旦解绑，保活没有意义；不复活，避免只剩一条空通知。
        return START_NOT_STICKY
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) == null)
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "页面识别服务", NotificationManager.IMPORTANCE_LOW).apply {
                description = "保持页面识别在后台持续工作"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            })
        val content = PendingIntent.getActivity(this, ID,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.huayoupu_notification_small)
            .setColor(getColor(R.color.huayoupu_coral))
            .setContentTitle("页面识别已启用")
            .setContentText("离开应用后继续识别支付页面")
            .setContentIntent(content)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setLocalOnly(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "capture_keepalive"
        private const val ID = 4702

        /** 系统可能拒绝后台启动前台服务；失败不影响识别，只是少一层保活。 */
        internal fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, CaptureKeepAliveService::class.java)) }
        }

        internal fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, CaptureKeepAliveService::class.java)) }
        }
    }
}
