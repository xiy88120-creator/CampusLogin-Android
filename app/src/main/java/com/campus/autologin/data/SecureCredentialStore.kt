package com.campus.autologin.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 使用 Android Keystore (AES-256-GCM) 加密保存校园网密码，并缓存自动学到的网关参数与手机真实 MAC。
 */
class SecureCredentialStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )

    fun loadConfig(): AppConfig {
        val username = prefs.getString(KEY_USERNAME, "").orEmpty()
        val encryptedPassword = prefs.getString(KEY_PASSWORD_ENC, "").orEmpty()
        val password = if (encryptedPassword.isNotEmpty()) {
            decrypt(encryptedPassword).orEmpty()
        } else {
            ""
        }
        val regex = prefs.getString(KEY_ALLOWED_PORTAL_REGEX, null)
            ?.takeIf { it.isNotBlank() }
            ?: AppConfig.DEFAULT_ALLOWED_PORTAL_REGEX
        val host = prefs.getString(KEY_DEFAULT_PORTAL_HOST, null)
            ?.takeIf { it.isNotBlank() }
            ?: AppConfig.DEFAULT_PORTAL_HOST
        val port = prefs.getInt(KEY_DEFAULT_PORTAL_PORT, AppConfig.DEFAULT_PORTAL_PORT)
            .takeIf { it in 1..65535 }
            ?: AppConfig.DEFAULT_PORTAL_PORT
        val fallbackMac = prefs.getString(KEY_FALLBACK_MAC, "").orEmpty()
        val wlanAcName = prefs.getString(KEY_CACHED_WLAN_AC_NAME, null)
            ?.takeIf { it.isNotBlank() }
            ?: AppConfig.DEFAULT_WLAN_AC_NAME
        val nasIp = prefs.getString(KEY_CACHED_NAS_IP, null)
            ?.takeIf { it.isNotBlank() }
            ?: AppConfig.DEFAULT_NAS_IP

        return AppConfig(
            username = username,
            password = password,
            allowedPortalRegex = regex,
            defaultPortalHost = host,
            defaultPortalPort = port,
            fallbackMac = fallbackMac,
            cachedWlanAcName = wlanAcName,
            cachedNasIp = nasIp
        )
    }

    fun saveConfig(config: AppConfig) {
        val encryptedPassword = if (config.password.isNotEmpty()) {
            encrypt(config.password)
        } else {
            ""
        }
        prefs.edit()
            .putString(KEY_USERNAME, config.username.trim())
            .putString(KEY_PASSWORD_ENC, encryptedPassword)
            .putString(
                KEY_ALLOWED_PORTAL_REGEX,
                config.allowedPortalRegex.trim().ifEmpty { AppConfig.DEFAULT_ALLOWED_PORTAL_REGEX }
            )
            .putString(
                KEY_DEFAULT_PORTAL_HOST,
                config.defaultPortalHost.trim().ifEmpty { AppConfig.DEFAULT_PORTAL_HOST }
            )
            .putInt(
                KEY_DEFAULT_PORTAL_PORT,
                config.defaultPortalPort.takeIf { it in 1..65535 } ?: AppConfig.DEFAULT_PORTAL_PORT
            )
            .putString(KEY_FALLBACK_MAC, config.fallbackMac.trim())
            .putString(
                KEY_CACHED_WLAN_AC_NAME,
                config.cachedWlanAcName.trim().ifEmpty { AppConfig.DEFAULT_WLAN_AC_NAME }
            )
            .putString(
                KEY_CACHED_NAS_IP,
                config.cachedNasIp.trim().ifEmpty { AppConfig.DEFAULT_NAS_IP }
            )
            .apply()
    }

    /**
     * 当成功从网关 302 跳转中抓到真实参数时，自动缓存以备后续兜底直连使用。
     */
    fun cacheDiscoveredPortalParams(
        userMac: String?,
        wlanAcName: String?,
        nasIp: String?,
        portalHost: String?,
        portalPort: Int?
    ) {
        val editor = prefs.edit()
        var changed = false
        if (!userMac.isNullOrBlank() && userMac != "00:00:00:00:00:00") {
            editor.putString(KEY_FALLBACK_MAC, userMac.trim())
            changed = true
        }
        if (!wlanAcName.isNullOrBlank()) {
            editor.putString(KEY_CACHED_WLAN_AC_NAME, wlanAcName.trim())
            changed = true
        }
        if (!nasIp.isNullOrBlank()) {
            editor.putString(KEY_CACHED_NAS_IP, nasIp.trim())
            changed = true
        }
        if (!portalHost.isNullOrBlank()) {
            editor.putString(KEY_DEFAULT_PORTAL_HOST, portalHost.trim())
            changed = true
        }
        if (portalPort != null && portalPort in 1..65535) {
            editor.putInt(KEY_DEFAULT_PORTAL_PORT, portalPort)
            changed = true
        }
        if (changed) {
            editor.apply()
        }
    }

    fun clearCredentials() {
        prefs.edit()
            .remove(KEY_USERNAME)
            .remove(KEY_PASSWORD_ENC)
            .apply()
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) {
            return existing
        }
        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE
        )
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    private fun encrypt(plainText: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        val iv = cipher.iv
        val cipherBytes = cipher.doFinal(plainText.toByteArray(StandardCharsets.UTF_8))
        val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
        val cipherB64 = Base64.encodeToString(cipherBytes, Base64.NO_WRAP)
        return "$ivB64:$cipherB64"
    }

    private fun decrypt(payload: String): String? {
        return try {
            val parts = payload.split(":")
            if (parts.size != 2) return null
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val cipherBytes = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val spec = GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), spec)
            val plainBytes = cipher.doFinal(cipherBytes)
            String(plainBytes, StandardCharsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "campus_login_aes_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_LENGTH_BITS = 128

        private const val PREFS_NAME = "campus_login_secure_prefs"
        private const val KEY_USERNAME = "username"
        private const val KEY_PASSWORD_ENC = "password_enc"
        private const val KEY_ALLOWED_PORTAL_REGEX = "allowed_portal_regex"
        private const val KEY_DEFAULT_PORTAL_HOST = "default_portal_host"
        private const val KEY_DEFAULT_PORTAL_PORT = "default_portal_port"
        private const val KEY_FALLBACK_MAC = "fallback_mac"
        private const val KEY_CACHED_WLAN_AC_NAME = "cached_wlan_ac_name"
        private const val KEY_CACHED_NAS_IP = "cached_nas_ip"
    }
}
