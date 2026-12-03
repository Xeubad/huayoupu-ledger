package net.ankio.ledger.ocr

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 视觉 AI 的本地配置快照；apiKey 只在内存中出现，落盘为密文。 */
data class VisionAiConfig(
    val enabled: Boolean = false,
    val consent: Boolean = false,
    val provider: String = VisionAiSettings.Providers.OPENAI.id,
    val baseUrl: String = "",
    val model: String = "",
    val retries: Int = 1,
    val hasApiKey: Boolean = false,
)

/** 可选视觉 AI 识别的设置。默认关闭，首次开启必须记录隐私同意。 */
class VisionAiSettings(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("vision_ai", Context.MODE_PRIVATE)

    fun config(): VisionAiConfig = VisionAiConfig(
        enabled = preferences.getBoolean("enabled", false),
        consent = preferences.getBoolean("consent", false),
        provider = preferences.getString("provider", Providers.OPENAI.id) ?: Providers.OPENAI.id,
        baseUrl = preferences.getString("baseUrl", "") ?: "",
        model = preferences.getString("model", "") ?: "",
        retries = preferences.getInt("retries", 1).coerceIn(MIN_RETRIES, MAX_RETRIES),
        hasApiKey = !preferences.getString(KEY_CIPHER, null).isNullOrBlank(),
    )

    /** 解密失败（例如换机后 KeyStore 失效）按未配置处理，不影响本地识别。 */
    fun apiKey(): String? = runCatching {
        decrypt(preferences.getString(KEY_CIPHER, null))
    }.getOrNull()?.takeIf { it.isNotBlank() }

    /** 密文还在但解不开：重装、换机或系统清理过 Keystore 后常见，需要用户重新填写 Key。 */
    fun apiKeyBroken(): Boolean =
        !preferences.getString(KEY_CIPHER, null).isNullOrBlank() && apiKey() == null

    /** 单能力开关：总开关开启后仍可单独关闭视觉识别，后续 AI 能力共用同一套配置。 */
    fun visionCapabilityEnabled(): Boolean = preferences.getBoolean("visionEnabled", true)

    @Synchronized fun setVisionCapabilityEnabled(enabled: Boolean) {
        preferences.edit().putBoolean("visionEnabled", enabled).apply()
    }

    /** 自动记账（payment_auto:）永不走云端；其余手动入口在配置完整时允许。 */
    fun allows(origin: String): Boolean {
        val current = config()
        return current.enabled && current.consent && current.baseUrl.isNotBlank() &&
            current.model.isNotBlank() && apiKey() != null && !origin.startsWith("payment_auto:") &&
            visionCapabilityEnabled()
    }

    /** 自动记账的分类补全：商户记忆未命中时允许模型参与，仅用于给出分类。 */
    fun allowsAutomaticCategory(origin: String): Boolean {
        val current = config()
        return origin.startsWith("payment_auto") && current.enabled && current.consent &&
            current.baseUrl.isNotBlank() && current.model.isNotBlank() && apiKey() != null &&
            visionCapabilityEnabled()
    }

    @Synchronized fun save(
        enabled: Boolean,
        consent: Boolean,
        provider: String,
        baseUrl: String,
        model: String,
        retries: Int,
        apiKey: String?,
    ) {
        val editor = preferences.edit()
            .putBoolean("enabled", enabled)
            .putBoolean("consent", consent)
            .putString("provider", provider)
            .putString("baseUrl", baseUrl.trim())
            .putString("model", model.trim())
            .putInt("retries", retries.coerceIn(MIN_RETRIES, MAX_RETRIES))
        // 空字符串表示保留原 Key，避免掩码回填时把密钥覆盖掉。
        if (!apiKey.isNullOrBlank()) editor.putString(KEY_CIPHER, encrypt(apiKey))
        editor.commit()
    }

    @Synchronized fun clearApiKey() {
        preferences.edit().remove(KEY_CIPHER).commit()
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return generator.generateKey()
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
    }

    private fun decrypt(value: String?): String? {
        if (value.isNullOrBlank()) return null
        val bytes = Base64.decode(value, Base64.NO_WRAP)
        if (bytes.size <= IV_SIZE) return null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, IV_SIZE)))
        return String(cipher.doFinal(bytes.copyOfRange(IV_SIZE, bytes.size)), Charsets.UTF_8)
    }

    /** 预设只填默认值，保存后仍可在设置页手改。 */
    enum class Providers(val id: String, val label: String, val baseUrl: String, val model: String) {
        OPENAI("openai", "OpenAI", "https://api.openai.com/v1", "gpt-4o"),
        DASHSCOPE("dashscope", "通义千问", "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-vl-plus"),
        ZHIPU("zhipu", "智谱", "https://open.bigmodel.cn/api/paas/v4", "glm-4v-plus"),
        // 豆包的视觉模型是接入点 ID，由用户在自己的方舟控制台复制。
        ARK("ark", "豆包（火山方舟）", "https://ark.cn-beijing.volces.com/api/v3", ""),
        OPENROUTER("openrouter", "OpenRouter", "https://openrouter.ai/api/v1", "google/gemini-2.5-flash"),
        OLLAMA("ollama", "本地 Ollama", "http://127.0.0.1:11434/v1", "qwen2.5vl:7b"),
        CUSTOM("custom", "自定义", "", ""),
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "vision_ai_key_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_CIPHER = "apiKeyCipher"
        const val IV_SIZE = 12
        const val MIN_RETRIES = 0
        const val MAX_RETRIES = 3
    }
}
