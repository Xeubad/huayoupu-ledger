package net.ankio.ledger.backup

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import net.ankio.ledger.ledger
import java.util.concurrent.TimeUnit

/** 定时自动云备份调度器：使用系统原生 JobScheduler，支持每日/每周与仅 Wi-Fi 约束。 */
object AutoBackupScheduler {
    private const val JOB_ID = 42071

    fun sync(context: Context, config: CloudBackupConfig) {
        val scheduler = context.applicationContext.getSystemService(JobScheduler::class.java) ?: return
        if (!config.ready() || config.autoSchedule == CloudBackupConfig.AUTO_OFF) {
            scheduler.cancel(JOB_ID)
            return
        }
        val periodMs = when (config.autoSchedule) {
            CloudBackupConfig.AUTO_DAILY -> TimeUnit.DAYS.toMillis(1)
            CloudBackupConfig.AUTO_WEEKLY -> TimeUnit.DAYS.toMillis(7)
            else -> {
                scheduler.cancel(JOB_ID)
                return
            }
        }
        val network = if (config.wifiOnly) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY
        val info = JobInfo.Builder(JOB_ID, ComponentName(context.applicationContext, AutoBackupJobService::class.java))
            .setRequiredNetworkType(network)
            .setPeriodic(periodMs)
            .setRequiresBatteryNotLow(true)
            .build()
        runCatching { scheduler.schedule(info) }
    }
}

class AutoBackupJobService : JobService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var running: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val app = applicationContext.ledger
        val config = app.cloudBackupSettings.config()
        if (!config.ready() || config.autoSchedule == CloudBackupConfig.AUTO_OFF) {
            jobFinished(params, false)
            return false
        }
        running = serviceScope.launch {
            val outcome = runCatching { app.cloudBackup.backup() }
            outcome.fold(
                onSuccess = { name ->
                    app.cloudBackupSettings.recordAutoResult("自动备份成功：$name")
                    app.changed()
                    jobFinished(params, false)
                },
                onFailure = { error ->
                    app.cloudBackupSettings.recordAutoResult("自动备份失败：${error.message ?: "请检查网络或配置"}")
                    app.changed()
                    jobFinished(params, true)
                },
            )
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running?.cancel()
        running = null
        return true
    }
}
