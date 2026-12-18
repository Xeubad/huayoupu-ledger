package net.ankio.ledger.ui

import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** 本地应用隐私锁：支持生物识别/系统凭据、4~6 位应用 PIN 码及切后台隐私遮罩（FLAG_SECURE）。 */
class PrivacyLockManager(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("privacy_lock", Context.MODE_PRIVATE)

    fun enabled(): Boolean = prefs.getBoolean(KEY_ENABLED, false)
    fun useBiometric(): Boolean = prefs.getBoolean(KEY_BIOMETRIC, true)
    fun hideInRecents(): Boolean = prefs.getBoolean(KEY_HIDE_RECENTS, false)
    fun hasPin(): Boolean = !prefs.getString(KEY_PIN_HASH, null).isNullOrBlank()

    fun biometricAvailable(): Boolean = runCatching {
        val manager = appContext.getSystemService(BiometricManager::class.java) ?: return false
        val authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG or
            BiometricManager.Authenticators.BIOMETRIC_WEAK or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL
        manager.canAuthenticate(authenticators) == BiometricManager.BIOMETRIC_SUCCESS
    }.getOrDefault(false)

    @Synchronized
    fun configure(enabled: Boolean, useBiometric: Boolean, hideInRecents: Boolean, newPin: String? = null) {
        val cleanPin = newPin?.trim().orEmpty()
        if (cleanPin.isNotEmpty()) {
            require(cleanPin.matches(Regex("[0-9]{4,6}"))) { "PIN 码须为 4 到 6 位数字" }
        }
        if (enabled && cleanPin.isEmpty() && !hasPin() && (!useBiometric || !biometricAvailable())) {
            throw IllegalArgumentException("请先设置 4~6 位数字 PIN 码或启用设备生物识别")
        }
        val editor = prefs.edit()
            .putBoolean(KEY_ENABLED, enabled)
            .putBoolean(KEY_BIOMETRIC, useBiometric)
            .putBoolean(KEY_HIDE_RECENTS, hideInRecents)
        if (cleanPin.isNotEmpty()) {
            val salt = ByteArray(16).also(SecureRandom()::nextBytes)
            val saltB64 = Base64.getEncoder().encodeToString(salt)
            editor.putString(KEY_PIN_SALT, saltB64)
            editor.putString(KEY_PIN_HASH, hashPin(cleanPin, saltB64))
        }
        editor.commit()
    }

    fun verifyPin(pin: String): Boolean {
        val salt = prefs.getString(KEY_PIN_SALT, null) ?: return false
        val expected = prefs.getString(KEY_PIN_HASH, null) ?: return false
        val actual = hashPin(pin.trim(), salt)
        return MessageDigest.isEqual(actual.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
    }

    fun promptBiometric(activity: MainActivity, onSuccess: () -> Unit, onFallbackPin: () -> Unit) {
        if (!useBiometric() || !biometricAvailable()) {
            onFallbackPin()
            return
        }
        val signal = CancellationSignal()
        val authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG or
            BiometricManager.Authenticators.BIOMETRIC_WEAK or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL
        runCatching {
            BiometricPrompt.Builder(activity)
                .setTitle("解锁拾账")
                .setSubtitle("验证身份以查看账本与资产")
                .setAllowedAuthenticators(authenticators)
                .build()
                .authenticate(signal, activity.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                        onSuccess()
                    }
                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                        onFallbackPin()
                    }
                })
        }.onFailure { onFallbackPin() }
    }

    fun snapshot(): JSONObject = JSONObject()
        .put("enabled", enabled())
        .put("useBiometric", useBiometric())
        .put("hideInRecents", hideInRecents())
        .put("hasPin", hasPin())
        .put("biometricAvailable", biometricAvailable())

    private fun hashPin(pin: String, salt: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("$salt:$pin".toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(digest)
    }

    private companion object {
        const val KEY_ENABLED = "enabled"
        const val KEY_BIOMETRIC = "use_biometric"
        const val KEY_HIDE_RECENTS = "hide_in_recents"
        const val KEY_PIN_SALT = "pin_salt"
        const val KEY_PIN_HASH = "pin_hash"
    }
}
