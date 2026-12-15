package net.ankio.ledger.capture

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.view.accessibility.AccessibilityManager
import net.ankio.ledger.LedgerApp
import net.ankio.ledger.core.Direction
import net.ankio.ledger.data.MigrationGate
import java.util.concurrent.atomic.AtomicLong

class ChannelSettings(private val context: Context) {
    private val preferences = context.getSharedPreferences("channels", Context.MODE_PRIVATE)
    private companion object {
        val pauseGeneration = AtomicLong()
    }
    private val gate = MigrationGate.process

    private fun edit(block: () -> Unit) {
        val ticket = gate.ticket() ?: return
        synchronized(this) {
            gate.write(ticket) {
                block()
                true
            }
        }
    }

    init {
        edit { upgradePreferences() }
    }

    private fun upgradePreferences() {
        val edit=preferences.edit().remove("page").remove("page_consent_v1").remove("sms").remove("notification")
        edit.remove("shake_permission_feedback")
        if(!preferences.contains("auto_apps_v1")) {
            // Preserve only the previously explicit WeChat grant. New applications are opt-in.
            val previous=preferences.getBoolean("wechat_auto_consent_v1",false)
            edit.putStringSet("auto_apps_v1",if(previous)setOf("com.tencent.mm") else emptySet())
                .putBoolean("automatic_enabled",previous && preferences.getBoolean("ocr",false))
        }
        edit.apply()
    }
    private val generations = java.util.concurrent.ConcurrentHashMap<Channel, Long>()
    // Retired keys remain only for decoding old backups; none can request permissions or run.
    enum class Channel(val key: String) { OCR("ocr"), PAGE("page"), SMS("sms"), NOTIFICATION("notification"); val capture get()=this==OCR }
    private val automaticGenerations=java.util.concurrent.ConcurrentHashMap<String,Long>()
    fun captureEnabled()=enabled(Channel.OCR) || automaticEnabled()
    fun automaticEnabled()=gate.ticket() != null && preferences.getBoolean("automatic_enabled",false)
    fun selectedAutoPackages():Set<String> = preferences.getStringSet("auto_apps_v1",emptySet()).orEmpty().toSet()
        .intersect(net.ankio.ledger.core.PaymentApps.entries.map { it.packageName }.toSet())
    fun autoAllowed(packageName:String)=automaticEnabled() && packageName in selectedAutoPackages()
    private val store get() = (context.applicationContext as LedgerApp).store

    fun defaultCategory(packageName: String): String? = synchronized(store) {
        store.categoryOperations.recover()
        preferences.getString("default_category:$packageName", null)
    }

    fun setDefaultCategory(packageName: String, category: String?) = store.guardedWrite {
        require(packageName in setOf(net.ankio.ledger.core.PaymentApps.WECHAT, net.ankio.ledger.core.PaymentApps.ALIPAY))
        store.categoryOperations.recover()
        require(category == null || category in store.topLevelCategoryNames(Direction.EXPENSE)) { "默认分类不可用" }
        check(gate.write { preferences.edit().putString("default_category:$packageName", category).commit() })
    }
    /** A new individual enable must not reactivate stale selections from an old master switch. */
    fun enablePaymentApplication(packageName:String) = edit {
        require(net.ankio.ledger.core.PaymentApps.entries.any { it.packageName==packageName })
        if(!automaticEnabled())selectedAutoPackages().filter { it!=packageName }.forEach { setAutoPackage(it,false) }
        setAutoPackage(packageName,true)
        setAutomaticEnabled(true)
    }
    /** 保留本机的应用选择和系统授权，作废恢复前已开始的识别。 */
    @Synchronized fun pauseAfterRestore(): Boolean {
        // 迁移使用独立的 ChannelSettings，原实例排队中的识别也必须失效。
        pauseGeneration.incrementAndGet()
        // 恢复在 IO 线程执行，等暂停状态写入本机后再返回，避免紧接着重启读到旧值。
        val paused = try {
            preferences.edit().putBoolean(Channel.OCR.key, false)
                .putBoolean("automatic_enabled", false).commit()
        } catch (error: Exception) {
            android.util.Log.w("ChannelSettings", "恢复后写入采集开关失败", error)
            false
        }
        val app = context.applicationContext as? net.ankio.ledger.LedgerApp ?: return paused
        CaptureRuntime.stopSafely()
        // 开关和任务代次已生效，队列清理失败不应把已提交的恢复报告为失败。
        try {
            app.captureQueue.cancelAll()
        } catch (error: Exception) {
            android.util.Log.w("ChannelSettings", "恢复后清理待识别任务失败", error)
            return false
        }
        return paused
    }

    private fun invalidateAutomaticTasks() {
        net.ankio.ledger.core.PaymentApps.entries.forEach {
            automaticGenerations[it.packageName] = (automaticGenerations[it.packageName] ?: 0L) + 1
        }
    }

    fun pauseForMissingPermission() = edit {
        set(Channel.OCR,false)
        setAutomaticEnabled(false)
        selectedAutoPackages().forEach { setAutoPackage(it,false) }
    }
    fun automaticGeneration(packageName:String)= pauseGeneration.get() + (automaticGenerations[packageName] ?: 0L)
    fun setAutomaticEnabled(enabled:Boolean) = edit {
        if(enabled==automaticEnabled())return@edit
        invalidateAutomaticTasks()
        preferences.edit().putBoolean("automatic_enabled",enabled).apply()
    }
    fun setAutoPackage(packageName:String,enabled:Boolean) = edit {
        require(net.ankio.ledger.core.PaymentApps.entries.any { it.packageName==packageName })
        val selected=selectedAutoPackages().toMutableSet()
        if((packageName in selected)==enabled)return@edit
        if(enabled)selected.add(packageName) else selected.remove(packageName)
        automaticGenerations[packageName]= (automaticGenerations[packageName] ?: 0L) + 1
        preferences.edit().putStringSet("auto_apps_v1",selected).apply()
    }
    fun wechatAutoConsented()="com.tencent.mm" in selectedAutoPackages() && automaticEnabled()
    fun wechatAutoEnabled()=autoAllowed("com.tencent.mm")
    fun setWechatAuto(enabled:Boolean) = edit {
        setAutoPackage("com.tencent.mm",enabled)
        setAutomaticEnabled(enabled)
    }
    fun enabled(channel: Channel): Boolean = channel == Channel.OCR && gate.ticket() != null && preferences.getBoolean(channel.key, false)
    fun set(channel: Channel, enabled: Boolean) = edit {
        if(channel!=Channel.OCR) { preferences.edit().remove(channel.key).apply();return@edit }
        generations[channel] = (generations[channel] ?: 0L) + 1
        preferences.edit().putBoolean(channel.key, enabled).apply()
        (context.applicationContext as? net.ankio.ledger.LedgerApp)?.executionLog?.event(channel.key,"switch",if(enabled)"enabled" else "disabled")
    }
    fun generation(channel: Channel): Long = pauseGeneration.get() + (generations[channel] ?: 0L)
    fun status(message: String) = edit { preferences.edit().putString("last_status", message).apply() }
    fun lastStatus(): String = preferences.getString("last_status", "") ?: ""
    fun permitted(channel: Channel): Boolean = when (channel) {
        Channel.SMS, Channel.NOTIFICATION, Channel.PAGE -> false
        Channel.OCR -> (context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager)
            .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { ComponentName(it.resolveInfo.serviceInfo.packageName, it.resolveInfo.serviceInfo.name) ==
                captureServiceComponent(context) }
    }
}
