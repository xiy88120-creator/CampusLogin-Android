package com.campus.autologin.data

data class AppConfig(
    val username: String = "",
    val password: String = "",
    val allowedPortalRegex: String = DEFAULT_ALLOWED_PORTAL_REGEX,
    val defaultPortalHost: String = DEFAULT_PORTAL_HOST,
    val defaultPortalPort: Int = DEFAULT_PORTAL_PORT,
    val fallbackMac: String = ""
) {
    val hasCredentials: Boolean
        get() = username.isNotBlank() && password.isNotBlank()

    companion object {
        const val DEFAULT_PORTAL_HOST = "219.148.210.33"
        const val DEFAULT_PORTAL_PORT = 9090
        const val DEFAULT_ALLOWED_PORTAL_REGEX =
            """^(219\.148\.210\.33|219\.14[89]\.\d+\.\d+)$"""
    }
}
