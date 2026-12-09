package com.campus.autologin.data

data class AccountProfile(
    val username: String,
    val password: String
)

data class LastResultState(
    val shortStatus: String = "点击认证",
    val isSuccess: Boolean = false,
    val updatedAtMillis: Long = 0L
)

data class AppConfig(
    val username: String = "",
    val password: String = "",
    val allowedPortalRegex: String = DEFAULT_ALLOWED_PORTAL_REGEX,
    val defaultPortalHost: String = DEFAULT_PORTAL_HOST,
    val defaultPortalPort: Int = DEFAULT_PORTAL_PORT,
    val fallbackMac: String = "",
    val cachedWlanAcName: String = DEFAULT_WLAN_AC_NAME,
    val cachedNasIp: String = DEFAULT_NAS_IP,
    val autoLoginOnOpen: Boolean = true
) {
    val hasCredentials: Boolean
        get() = username.isNotBlank() && password.isNotBlank()

    companion object {
        const val DEFAULT_PORTAL_HOST = "219.148.210.33"
        const val DEFAULT_PORTAL_PORT = 9090
        const val DEFAULT_WLAN_AC_NAME = "0086.0411.161.00"
        const val DEFAULT_NAS_IP = "219.149.8.161"
        const val DEFAULT_ALLOWED_PORTAL_REGEX =
            """^(219\.148\.210\.33|219\.14[89]\.\d+\.\d+)$"""
    }
}
