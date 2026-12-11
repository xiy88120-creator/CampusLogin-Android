package com.campus.autologin.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 使用 Android Keystore (AES-256-GCM) 加密保存校园网账号密码、多账号预设、认证策略偏好及自动学到的网关参数。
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
        val autoLoginOnOpen = prefs.getBoolean(KEY_AUTO_LOGIN_ON_OPEN, true)
        val autoGuardEnabled = prefs.getBoolean(KEY_AUTO_GUARD_ENABLED, true)
        val strategyMode = AuthStrategyMode.fromId(prefs.getString(KEY_STRATEGY_MODE, null))
        val trustedSsids = prefs.getStringSet(KEY_TRUSTED_SSIDS, emptySet()).orEmpty()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        val widgetGlassEnabled = prefs.getBoolean(KEY_WIDGET_GLASS_ENABLED, false)
        val quietHoursEnabled = prefs.getBoolean(KEY_QUIET_HOURS_ENABLED, false)
        val quietStartMinutes = prefs.getInt(KEY_QUIET_START_MINUTES, 23 * 60)
            .takeIf { it in 0 until 24 * 60 } ?: (23 * 60)
        val quietEndMinutes = prefs.getInt(KEY_QUIET_END_MINUTES, 7 * 60)
            .takeIf { it in 0 until 24 * 60 } ?: (7 * 60)

        return AppConfig(
            username = username,
            password = password,
            allowedPortalRegex = regex,
            defaultPortalHost = host,
            defaultPortalPort = port,
            fallbackMac = fallbackMac,
            cachedWlanAcName = wlanAcName,
            cachedNasIp = nasIp,
            autoLoginOnOpen = autoLoginOnOpen,
            autoGuardEnabled = autoGuardEnabled,
            strategyMode = strategyMode,
            trustedSsids = trustedSsids,
            widgetGlassEnabled = widgetGlassEnabled,
            quietHoursEnabled = quietHoursEnabled,
            quietStartMinutes = quietStartMinutes,
            quietEndMinutes = quietEndMinutes
        )
    }

    fun saveConfig(config: AppConfig, rememberAccount: Boolean = true) {
        // 界面上读到的账号密码可能被自动填充或用户误清空：为空时保留已保存的那份，
        // 否则“保存高级设置”这类顺手动作会把密码默默抹掉，后台随即报“缺少凭据”。
        val existingUser = prefs.getString(KEY_USERNAME, "").orEmpty()
        val existingEncPassword = prefs.getString(KEY_PASSWORD_ENC, "").orEmpty()
        val cleanUser = config.username.trim().ifEmpty { existingUser }
        val cleanPass = config.password.trim()
        val encryptedPassword = if (cleanPass.isNotEmpty()) encrypt(cleanPass) else existingEncPassword

        prefs.edit()
            .putString(KEY_USERNAME, cleanUser)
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
            .putBoolean(KEY_AUTO_LOGIN_ON_OPEN, config.autoLoginOnOpen)
            .putBoolean(KEY_AUTO_GUARD_ENABLED, config.autoGuardEnabled)
            .putString(KEY_STRATEGY_MODE, config.strategyMode.id)
            .putStringSet(KEY_TRUSTED_SSIDS, config.trustedSsids.map { it.trim() }.filter { it.isNotEmpty() }.toSet())
            .putBoolean(KEY_WIDGET_GLASS_ENABLED, config.widgetGlassEnabled)
            .putBoolean(KEY_QUIET_HOURS_ENABLED, config.quietHoursEnabled)
            .putInt(KEY_QUIET_START_MINUTES, config.quietStartMinutes.coerceIn(0, 23 * 60 + 59))
            .putInt(KEY_QUIET_END_MINUTES, config.quietEndMinutes.coerceIn(0, 23 * 60 + 59))
            .apply()

        if (rememberAccount && cleanUser.isNotEmpty() && cleanPass.isNotEmpty()) {
            upsertSavedAccount(AccountProfile(cleanUser, cleanPass))
        }
    }

    fun setAutoLoginOnOpen(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_LOGIN_ON_OPEN, enabled).apply()
    }

    fun setAutoGuardEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_GUARD_ENABLED, enabled).apply()
    }

    fun setStrategyMode(mode: AuthStrategyMode) {
        prefs.edit().putString(KEY_STRATEGY_MODE, mode.id).apply()
    }

    fun setWidgetGlassEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_WIDGET_GLASS_ENABLED, enabled).apply()
    }

    fun isWidgetGlassEnabled(): Boolean = prefs.getBoolean(KEY_WIDGET_GLASS_ENABLED, false)

    fun setQuietHours(enabled: Boolean, startMinutes: Int, endMinutes: Int) {
        prefs.edit()
            .putBoolean(KEY_QUIET_HOURS_ENABLED, enabled)
            .putInt(KEY_QUIET_START_MINUTES, startMinutes.coerceIn(0, 23 * 60 + 59))
            .putInt(KEY_QUIET_END_MINUTES, endMinutes.coerceIn(0, 23 * 60 + 59))
            .apply()
    }

    fun recordWinningMethod(method: AuthStrategyMode, costMs: Long) {
        if (method == AuthStrategyMode.AUTO) return
        prefs.edit()
            .putString(KEY_LAST_SUCCESS_METHOD, method.id)
            .putLong(KEY_LAST_COST_MS, costMs.coerceAtLeast(1L))
            .apply()
    }

    fun loadPreferredMethod(): AuthStrategyMode {
        val saved = prefs.getString(KEY_LAST_SUCCESS_METHOD, null)
        val parsed = AuthStrategyMode.fromId(saved)
        return if (parsed == AuthStrategyMode.AUTO) AuthStrategyMode.FAST_DIRECT else parsed
    }

    fun loadSavedAccounts(): List<AccountProfile> {
        val enc = prefs.getString(KEY_ACCOUNTS_ENC, "").orEmpty()
        if (enc.isBlank()) return emptyList()
        val rawJson = decrypt(enc) ?: return emptyList()
        return try {
            val array = JSONArray(rawJson)
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val u = obj.optString("u").trim()
                    val p = obj.optString("p").trim()
                    if (u.isNotEmpty() && p.isNotEmpty()) {
                        add(AccountProfile(u, p))
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun replaceSavedAccounts(accounts: List<AccountProfile>) {
        val normalized = accounts.map { it.copy(username = it.username.trim()) }
            .filter { it.username.isNotEmpty() && it.password.isNotEmpty() }
            .distinctBy { it.username }
        saveAccountsList(normalized)
    }

    private fun saveAccountsList(accounts: List<AccountProfile>) {
        if (accounts.isEmpty()) {
            prefs.edit().remove(KEY_ACCOUNTS_ENC).apply()
            return
        }
        val array = JSONArray()
        accounts.take(MAX_SAVED_ACCOUNTS).forEach { acc ->
            array.put(
                JSONObject().apply {
                    put("u", acc.username)
                    put("p", acc.password)
                }
            )
        }
        prefs.edit().putString(KEY_ACCOUNTS_ENC, encrypt(array.toString())).apply()
    }

    private fun upsertSavedAccount(account: AccountProfile) {
        val current = loadSavedAccounts().filterNot { it.username == account.username }.toMutableList()
        current.add(0, account)
        saveAccountsList(current)
    }

    fun switchAccount(username: String): AppConfig? {
        val target = loadSavedAccounts().firstOrNull { it.username == username } ?: return null
        val updated = loadConfig().copy(username = target.username, password = target.password)
        saveConfig(updated, rememberAccount = true)
        return updated
    }

    fun removeAccount(username: String) {
        val remaining = loadSavedAccounts().filterNot { it.username == username }
        saveAccountsList(remaining)
    }

    /**
     * 导入电脑端 config.json（支持识别 username、allowedPortalRegex、password）。
     * 若电脑端仅含加密的 passwordDpapi，仍会导入账号与网关正则并提示补充密码。
     */
    fun importDesktopConfigJson(rawJson: String): Pair<AppConfig, Boolean> {
        val json = JSONObject(rawJson.trim())
        val current = loadConfig()
        val importedUser = json.optString("username", current.username).trim()
            .ifEmpty { current.username }
        val importedRegex = json.optString("allowedPortalRegex", current.allowedPortalRegex).trim()
            .ifEmpty { current.allowedPortalRegex }
        val rawPwd = json.optString("password", "").trim()
        val hasPlainPassword = rawPwd.isNotEmpty() && rawPwd != "YOUR_PASSWORD_HERE"
        val finalPwd = if (hasPlainPassword) rawPwd else current.password

        Regex(importedRegex)

        val updated = current.copy(
            username = importedUser,
            password = finalPwd,
            allowedPortalRegex = importedRegex
        )
        saveConfig(updated, rememberAccount = hasPlainPassword)
        return updated to hasPlainPassword
    }

    /**
     * 当成功从网关 302 / HTML 跳转中抓到真实参数时，自动缓存以备后续兜底直连使用。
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

    fun updateLastResult(
        statusLabel: String,
        isConnected: Boolean,
        pillText: String,
        badgeStyle: WidgetBadgeStyle,
        speedText: String,
        latencyText: String
    ) {
        prefs.edit()
            .putString(KEY_LAST_STATUS_LABEL, statusLabel)
            .putBoolean(KEY_LAST_STATUS_OK, isConnected)
            .putString(KEY_LAST_PILL_TEXT, pillText)
            .putString(KEY_LAST_BADGE_STYLE, badgeStyle.name)
            .putString(KEY_LAST_SPEED_TEXT, speedText)
            .putString(KEY_LAST_LATENCY_TEXT, latencyText)
            .putLong(KEY_LAST_STATUS_TIME, System.currentTimeMillis())
            .apply()
    }

    fun loadLastResult(): LastResultState {
        val styleName = prefs.getString(KEY_LAST_BADGE_STYLE, WidgetBadgeStyle.NEUTRAL.name)
        val badgeStyle = runCatching {
            WidgetBadgeStyle.valueOf(styleName ?: WidgetBadgeStyle.NEUTRAL.name)
        }.getOrDefault(WidgetBadgeStyle.NEUTRAL)

        return LastResultState(
            statusLabel = prefs.getString(KEY_LAST_STATUS_LABEL, "未连接") ?: "未连接",
            isConnected = prefs.getBoolean(KEY_LAST_STATUS_OK, false),
            pillText = prefs.getString(KEY_LAST_PILL_TEXT, "去连接") ?: "去连接",
            badgeStyle = badgeStyle,
            speedText = prefs.getString(KEY_LAST_SPEED_TEXT, "点击打开Wi-Fi") ?: "点击打开Wi-Fi",
            latencyText = prefs.getString(KEY_LAST_LATENCY_TEXT, "--") ?: "--",
            lastSuccessMethodId = prefs.getString(
                KEY_LAST_SUCCESS_METHOD,
                AuthStrategyMode.FAST_DIRECT.id
            ) ?: AuthStrategyMode.FAST_DIRECT.id,
            lastCostMs = prefs.getLong(KEY_LAST_COST_MS, 0L),
            updatedAtMillis = prefs.getLong(KEY_LAST_STATUS_TIME, 0L)
        )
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

    private fun resetSecretKey() {
        runCatching {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (keyStore.containsAlias(KEY_ALIAS)) {
                keyStore.deleteEntry(KEY_ALIAS)
            }
        }
    }

    private fun encrypt(plainText: String): String {
        return try {
            encryptOnce(plainText)
        } catch (_: Exception) {
            // 系统升级或锁屏变更导致 Keystore 密钥失效时，自动重建密钥容灾恢复，避免闪退
            resetSecretKey()
            encryptOnce(plainText)
        }
    }

    private fun encryptOnce(plainText: String): String {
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
        private const val MAX_SAVED_ACCOUNTS = 6

        private const val PREFS_NAME = "campus_login_secure_prefs"
        private const val KEY_USERNAME = "username"
        private const val KEY_PASSWORD_ENC = "password_enc"
        private const val KEY_ACCOUNTS_ENC = "accounts_enc"
        private const val KEY_ALLOWED_PORTAL_REGEX = "allowed_portal_regex"
        private const val KEY_DEFAULT_PORTAL_HOST = "default_portal_host"
        private const val KEY_DEFAULT_PORTAL_PORT = "default_portal_port"
        private const val KEY_FALLBACK_MAC = "fallback_mac"
        private const val KEY_CACHED_WLAN_AC_NAME = "cached_wlan_ac_name"
        private const val KEY_CACHED_NAS_IP = "cached_nas_ip"
        private const val KEY_AUTO_LOGIN_ON_OPEN = "auto_login_on_open"
        private const val KEY_AUTO_GUARD_ENABLED = "auto_guard_enabled"
        private const val KEY_STRATEGY_MODE = "strategy_mode"
        private const val KEY_TRUSTED_SSIDS = "trusted_ssids"
        private const val KEY_WIDGET_GLASS_ENABLED = "widget_glass_enabled"
        private const val KEY_QUIET_HOURS_ENABLED = "quiet_hours_enabled"
        private const val KEY_QUIET_START_MINUTES = "quiet_start_minutes"
        private const val KEY_QUIET_END_MINUTES = "quiet_end_minutes"
        private const val KEY_LAST_SUCCESS_METHOD = "last_success_method"
        private const val KEY_LAST_COST_MS = "last_cost_ms"
        private const val KEY_LAST_STATUS_LABEL = "last_status_label"
        private const val KEY_LAST_STATUS_OK = "last_status_ok"
        private const val KEY_LAST_PILL_TEXT = "last_pill_text"
        private const val KEY_LAST_BADGE_STYLE = "last_badge_style"
        private const val KEY_LAST_SPEED_TEXT = "last_speed_text"
        private const val KEY_LAST_LATENCY_TEXT = "last_latency_text"
        private const val KEY_LAST_STATUS_TIME = "last_status_time"
    }
}
