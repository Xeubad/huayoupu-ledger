package net.ankio.ledger.assistant

import android.content.Context
import net.ankio.ledger.ocr.VisionAiSettings

/** 助手本地配置；服务凭据复用视觉 AI 的加密 Key，对话和统计摘要分别授权。 */
data class AssistantConfig(
    val enabled: Boolean = false,
    val chatConsent: Boolean = false,
    val model: String = "",
    /** 授权时记录的服务地址；地址变更后需重新授权。 */
    val consentBaseUrl: String = "",
    /** 旧版只授权对话，缺少统计摘要授权时仍需单独确认。 */
    val summaryConsent: Boolean = false,
)

/** 助手的授权独立于视觉 AI 的截图授权。 */
class AssistantSettings(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("assistant", Context.MODE_PRIVATE)

    fun config(): AssistantConfig {
        // 一次读取所有字段，避免保存期间把新授权与旧地址拼成同一份快照。
        val saved = preferences.all
        return AssistantConfig(
            enabled = saved["enabled"] == true,
            chatConsent = saved["chatConsent"] == true,
            model = saved["model"] as? String ?: "",
            consentBaseUrl = saved["consentBaseUrl"] as? String ?: "",
            summaryConsent = saved["summaryConsent"] == true,
        )
    }

    fun hasExplicitSetting(): Boolean = preferences.contains("enabled")

    /** 助手优先直接复用「我的 → AI」已配置的模型，不再要求用户重复填写模型名。 */
    fun resolvedConfig(shared: net.ankio.ledger.ocr.VisionAiConfig): AssistantConfig {
        val raw = config()
        val effectiveModel = shared.model.trim().ifBlank { raw.model.trim() }
        val baseUrl = shared.baseUrl.trim()
        if (!hasExplicitSetting() && shared.enabled && shared.consent && baseUrl.isNotBlank() && effectiveModel.isNotBlank()) {
            return AssistantConfig(
                enabled = true,
                chatConsent = true,
                model = effectiveModel,
                consentBaseUrl = baseUrl,
                summaryConsent = true,
            )
        }
        return raw.copy(model = effectiveModel)
    }

    fun allows(shared: VisionAiSettings): Boolean = synchronized(shared) {
        val service = shared.config()
        allows(resolvedConfig(service), service.baseUrl, shared.apiKey())
    }

    /** 用实际要发送的配置快照验权，检查后不要重读目标地址或授权。 */
    fun allows(config: AssistantConfig, baseUrl: String, apiKey: String?): Boolean =
        config.enabled && config.chatConsent && config.summaryConsent && config.model.isNotBlank() &&
            baseUrl.isNotBlank() && config.consentBaseUrl == baseUrl && !apiKey.isNullOrBlank()

    @JvmOverloads
    @Synchronized
    fun save(enabled: Boolean, chatConsent: Boolean, model: String, baseUrl: String, summaryConsent: Boolean = false) {
        val address = baseUrl.trim()
        val hasChatConsent = chatConsent && address.isNotEmpty()
        preferences.edit()
            .putBoolean("enabled", enabled)
            .putBoolean("chatConsent", hasChatConsent)
            .putBoolean("summaryConsent", hasChatConsent && summaryConsent)
            .putString("model", model.trim())
            .putString("consentBaseUrl", if (hasChatConsent) address else "")
            .commit()
    }

    /** 换地址时撤销两项授权，即使之后换回原地址也要重新同意。 */
    @Synchronized fun clearConsent() {
        preferences.edit().remove("chatConsent").remove("summaryConsent").remove("consentBaseUrl").commit()
    }
}
