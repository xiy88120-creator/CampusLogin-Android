package com.campus.autologin.data

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

data class ConfigBackupBundle(
    val config: AppConfig,
    val accounts: List<AccountProfile>
)

/** 使用用户密码派生密钥的本地配置备份；明文账号和密码不会写出到备份文件。 */
object ConfigBackupManager {
    private const val FORMAT = "campus-login-encrypted-backup"
    private const val VERSION = 1
    private const val ITERATIONS = 120_000

    fun encrypt(
        config: AppConfig,
        password: String,
        savedAccounts: List<AccountProfile> = emptyList()
    ): String {
        require(password.length >= 6) { "备份密码至少需要 6 位" }
        val accounts = normalizedAccounts(config, savedAccounts)
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(password, salt), GCMParameterSpec(128, iv))
        val encrypted = cipher.doFinal(configToJson(config, accounts).toString().toByteArray(Charsets.UTF_8))
        return JSONObject()
            .put("format", FORMAT)
            .put("version", VERSION)
            .put("kdf", "PBKDF2WithHmacSHA256")
            .put("iterations", ITERATIONS)
            .put("cipher", "AES-256-GCM")
            .put("salt", encode(salt))
            .put("iv", encode(iv))
            .put("payload", encode(encrypted))
            .toString(2)
    }

    fun decrypt(raw: String, password: String): AppConfig = decryptBundle(raw, password).config

    fun decryptBundle(raw: String, password: String): ConfigBackupBundle {
        val root = runCatching { JSONObject(raw) }.getOrElse {
            throw IllegalArgumentException("不是有效的备份文件", it)
        }
        if (root.optString("format") != FORMAT || root.optInt("version") != VERSION) {
            throw IllegalArgumentException("备份文件格式或版本不受支持")
        }
        return try {
            val iterations = root.optInt("iterations", ITERATIONS).coerceIn(10_000, 1_000_000)
            val salt = decode(root.getString("salt"))
            val iv = decode(root.getString("iv"))
            val encrypted = decode(root.getString("payload"))
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                deriveKey(password, salt, iterations),
                GCMParameterSpec(128, iv)
            )
            val plain = cipher.doFinal(encrypted).toString(Charsets.UTF_8)
            val json = JSONObject(plain)
            val config = configFromJson(json)
            val importedAccounts = json.optJSONArray("accounts")?.let { array ->
                buildList {
                    for (index in 0 until array.length()) {
                        val item = array.optJSONObject(index) ?: continue
                        val username = item.optString("username").trim()
                        if (username.isNotEmpty()) {
                            add(AccountProfile(username, item.optString("password")))
                        }
                    }
                }
            }.orEmpty()
            ConfigBackupBundle(config, normalizedAccounts(config, importedAccounts))
        } catch (error: GeneralSecurityException) {
            throw IllegalArgumentException("备份密码错误或文件已损坏", error)
        } catch (error: org.json.JSONException) {
            throw IllegalArgumentException("备份内容不完整或已损坏", error)
        }
    }

    private fun deriveKey(password: String, salt: ByteArray, iterations: Int = ITERATIONS): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, 256)
        return try {
            val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            SecretKeySpec(bytes, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    private fun configToJson(config: AppConfig, accounts: List<AccountProfile>): JSONObject = JSONObject()
        .put("username", config.username)
        .put("password", config.password)
        .put("allowedPortalRegex", config.allowedPortalRegex)
        .put("defaultPortalHost", config.defaultPortalHost)
        .put("defaultPortalPort", config.defaultPortalPort)
        .put("fallbackMac", config.fallbackMac)
        .put("cachedWlanAcName", config.cachedWlanAcName)
        .put("cachedNasIp", config.cachedNasIp)
        .put("autoLoginOnOpen", config.autoLoginOnOpen)
        .put("autoGuardEnabled", config.autoGuardEnabled)
        .put("strategyMode", config.strategyMode.id)
        .put("trustedSsids", JSONArray(config.trustedSsids.toList()))
        .put("widgetGlassEnabled", config.widgetGlassEnabled)
        .put("quietHoursEnabled", config.quietHoursEnabled)
        .put("quietStartMinutes", config.quietStartMinutes)
        .put("quietEndMinutes", config.quietEndMinutes)
        .put("accounts", JSONArray().apply {
            accounts.forEach { account ->
                put(JSONObject().put("username", account.username).put("password", account.password))
            }
        })

    private fun normalizedAccounts(
        config: AppConfig,
        savedAccounts: List<AccountProfile>
    ): List<AccountProfile> {
        return (listOf(AccountProfile(config.username.trim(), config.password.trim())) + savedAccounts)
            .map { it.copy(username = it.username.trim(), password = it.password.trim()) }
            .filter { it.username.isNotBlank() && it.password.isNotBlank() }
            .distinctBy { it.username }
    }

    private fun configFromJson(json: JSONObject): AppConfig {
        val trusted = json.optJSONArray("trustedSsids")?.let { array ->
            buildSet {
                for (index in 0 until array.length()) {
                    array.optString(index).trim().takeIf { it.isNotEmpty() }?.let { add(it) }
                }
            }
        }.orEmpty()
        val rawRegex = json.optString(
            "allowedPortalRegex",
            AppConfig.DEFAULT_ALLOWED_PORTAL_REGEX
        ).trim().ifEmpty { AppConfig.DEFAULT_ALLOWED_PORTAL_REGEX }
        val safeRegex = runCatching {
            Regex(rawRegex)
            rawRegex
        }.getOrDefault(AppConfig.DEFAULT_ALLOWED_PORTAL_REGEX)
        val safePort = json.optInt("defaultPortalPort", AppConfig.DEFAULT_PORTAL_PORT)
            .takeIf { it in 1..65535 }
            ?: AppConfig.DEFAULT_PORTAL_PORT
        return AppConfig(
            username = json.optString("username").trim(),
            password = json.optString("password").trim(),
            allowedPortalRegex = safeRegex,
            defaultPortalHost = json.optString("defaultPortalHost", AppConfig.DEFAULT_PORTAL_HOST)
                .trim().ifEmpty { AppConfig.DEFAULT_PORTAL_HOST },
            defaultPortalPort = safePort,
            fallbackMac = json.optString("fallbackMac").trim(),
            cachedWlanAcName = json.optString("cachedWlanAcName", AppConfig.DEFAULT_WLAN_AC_NAME)
                .trim().ifEmpty { AppConfig.DEFAULT_WLAN_AC_NAME },
            cachedNasIp = json.optString("cachedNasIp", AppConfig.DEFAULT_NAS_IP)
                .trim().ifEmpty { AppConfig.DEFAULT_NAS_IP },
            autoLoginOnOpen = json.optBoolean("autoLoginOnOpen", true),
            autoGuardEnabled = json.optBoolean("autoGuardEnabled", true),
            strategyMode = AuthStrategyMode.fromId(json.optString("strategyMode")),
            trustedSsids = trusted,
            widgetGlassEnabled = json.optBoolean("widgetGlassEnabled", false),
            quietHoursEnabled = json.optBoolean("quietHoursEnabled", false),
            quietStartMinutes = json.optInt("quietStartMinutes", 23 * 60)
                .takeIf { it in 0 until 24 * 60 } ?: (23 * 60),
            quietEndMinutes = json.optInt("quietEndMinutes", 7 * 60)
                .takeIf { it in 0 until 24 * 60 } ?: (7 * 60)
        )
    }

    private fun encode(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
    private fun decode(text: String): ByteArray = Base64.decode(text, Base64.NO_WRAP)
}
