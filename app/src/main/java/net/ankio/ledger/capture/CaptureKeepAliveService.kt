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
import net.ankio.ledger.R
import net.ankio.ledger.ui.MainActivity

/** 运行时的启停请求和 Service 回调均在主线程串行执行。 */
internal class CaptureKeepAliveLifecycle<T : Any>(
    private val promote: (T) -> Unit,
    private val stopService: (T) -> Unit,
) {
    private var wanted = false
    private var starting = false
    private var active: T? = null

    fun start(request: () -> Boolean) {
        wanted = true
        if (!starting && active == null) starting = request()
    }

    fun stop() {
        wanted = false
        // 已发出的启动请求必须先进入前台。提前 stopService 会让 Android 11 异步终止进程。
        val service = active ?: return
        active = null
        stopService(service)
    }

    fun onStartCommand(service: T) {
        promote(service)
        starting = false
        active = service
        if (!wanted) stop()
    }

    fun onDestroy(service: T) {
        if (active === service) active = null
    }
}

/**
 * 前台服务保活：无障碍服务与进程同生共死，进程被系统回收时无障碍会被一起解绑。
 * 这里在识别启用期间挂一个特殊用途前台服务，把进程优先级提到前台，降低被回收的概率。
 * 只在无障碍已连接且用户启用识别时启动；连接断开立即停止，不留孤儿通知。
 */
class CaptureKeepAliveService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lifecycle.onStartCommand(this)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        lifecycle.onDestroy(this)
        super.onDestroy()
    }

    private fun promote() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(ID, notification)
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
            .setSmallIcon(R.drawable.ic_shizhang_notification)
            .setColor(getColor(R.color.shizhang_caramel))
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
        private val lifecycle = CaptureKeepAliveLifecycle<CaptureKeepAliveService>(
            promote = { it.promote() },
            stopService = { it.stopSelf() },
        )

        /** 系统可能拒绝后台启动前台服务；失败不影响识别，只是少一层保活。 */
        internal fun start(context: Context) {
            lifecycle.start {
                runCatching {
                    context.startForegroundService(Intent(context, CaptureKeepAliveService::class.java))
                }.getOrNull() != null
            }
        }

        internal fun stop() = lifecycle.stop()
    }
}
