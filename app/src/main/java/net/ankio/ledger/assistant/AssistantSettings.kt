package net.ankio.ledger.assistant

import android.content.Context
import net.ankio.ledger.ocr.VisionAiSettings

/** 助手本地配置；服务凭据复用视觉 AI 的加密 Key，对话授权单独保存。 */
data class AssistantConfig(
    val enabled: Boolean = false,
    val chatConsent: Boolean = false,
    val model: String = "",
    /** 授权时记录的服务地址；地址变更后需重新授权。 */
    val consentBaseUrl: String = "",
)

/**
 * 助手设置默认全部关闭。视觉 AI 的截图授权与助手的对话授权互相独立：
 * 只开助手不会让视觉请求发出，反之亦然。
 */
class AssistantSettings(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("assistant", Context.MODE_PRIVATE)

    fun config(): AssistantConfig = AssistantConfig(
        enabled = preferences.getBoolean("enabled", false),
        chatConsent = preferences.getBoolean("chatConsent", false),
        model = preferences.getString("model", "") ?: "",
        consentBaseUrl = preferences.getString("consentBaseUrl", "") ?: "",
    )

    /**
     * 是否可以发送对话。凭据、地址和模型都来自视觉设置（同一服务），
     * 但必须满足助手自己的开关与授权，且授权地址与当前地址一致。
     */
    fun allows(shared: VisionAiSettings): Boolean {
        val current = config()
        val service = shared.config()
        return current.enabled && current.chatConsent && current.model.isNotBlank() &&
            service.baseUrl.isNotBlank() && current.consentBaseUrl == service.baseUrl &&
            shared.apiKey() != null
    }

    @Synchronized fun save(enabled: Boolean, chatConsent: Boolean, model: String, baseUrl: String) {
        preferences.edit()
            .putBoolean("enabled", enabled)
            .putBoolean("chatConsent", chatConsent)
            .putString("model", model.trim())
            // 未授权时清空地址快照，避免换地址后仍沿用旧授权。
            .putString("consentBaseUrl", if (chatConsent) baseUrl.trim() else "")
            .commit()
    }
}
