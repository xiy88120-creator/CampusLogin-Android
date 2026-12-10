package com.campus.autologin.data

enum class WidgetBadgeStyle {
    OK,
    WARN,
    NEUTRAL
}

/**
 * 四重认证策略枚举：
 * - AUTO：智能自动切换（优先尝试上次最快成功策略与极速直连，失败自动无缝切换下一策略）
 * - FAST_DIRECT：方法一 · 极速并发直连
 * - SESSION_PREWARM：方法二 · 会话预热仿真（多跳追踪 + Cookie 预热 + AJAX 头 + 桌面 UA）
 * - BOUND_RECONSTRUCT：方法三 · 网卡强绑重组（进程级物理网卡锁定 + 标准参数重组 + 备选端口）
 * - COMPAT_JSON：方法四 · 兼容穿透兜底（JSON 负载与混合编码穿透）
 */
enum class AuthStrategyMode(val id: String, val shortTitle: String, val stepIndex: Int) {
    AUTO("AUTO", "智能自动换方法", 0),
    FAST_DIRECT("FAST_DIRECT", "极速直连", 1),
    SESSION_PREWARM("SESSION_PREWARM", "会话预热", 2),
    BOUND_RECONSTRUCT("BOUND_RECONSTRUCT", "网卡强绑", 3),
    COMPAT_JSON("COMPAT_JSON", "兼容穿透", 4);

    companion object {
        fun fromId(id: String?): AuthStrategyMode {
            return entries.firstOrNull { it.id == id } ?: AUTO
        }

        val orderedConcreteMethods: List<AuthStrategyMode>
            get() = listOf(FAST_DIRECT, SESSION_PREWARM, BOUND_RECONSTRUCT, COMPAT_JSON)
    }
}

data class AccountProfile(
    val username: String,
    val password: String
)

data class LastResultState(
    val statusLabel: String = "未连接",
    val isConnected: Boolean = false,
    val pillText: String = "去连接",
    val badgeStyle: WidgetBadgeStyle = WidgetBadgeStyle.NEUTRAL,
    val speedText: String = "点击打开Wi-Fi",
    val latencyText: String = "--",
    val lastSuccessMethodId: String = AuthStrategyMode.FAST_DIRECT.id,
    val lastCostMs: Long = 0L,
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
    val autoLoginOnOpen: Boolean = true,
    val autoGuardEnabled: Boolean = true,
    val strategyMode: AuthStrategyMode = AuthStrategyMode.AUTO,
    val trustedSsids: Set<String> = emptySet(),
    val widgetGlassEnabled: Boolean = false,
    val quietHoursEnabled: Boolean = false,
    val quietStartMinutes: Int = 23 * 60,
    val quietEndMinutes: Int = 7 * 60
) {
    val hasCredentials: Boolean
        get() = username.isNotBlank() && password.isNotBlank()

    fun isQuietHoursAt(minuteOfDay: Int): Boolean {
        if (!quietHoursEnabled || quietStartMinutes == quietEndMinutes) return false
        val now = minuteOfDay.mod(24 * 60)
        return if (quietStartMinutes < quietEndMinutes) {
            now >= quietStartMinutes && now < quietEndMinutes
        } else {
            now >= quietStartMinutes || now < quietEndMinutes
        }
    }

    fun isQuietHoursNow(): Boolean {
        val now = java.util.Calendar.getInstance()
        return isQuietHoursAt(now.get(java.util.Calendar.HOUR_OF_DAY) * 60 + now.get(java.util.Calendar.MINUTE))
    }

    companion object {
        const val DEFAULT_PORTAL_HOST = "219.148.210.33"
        const val DEFAULT_PORTAL_PORT = 9090
        const val DEFAULT_WLAN_AC_NAME = "0086.0411.161.00"
        const val DEFAULT_NAS_IP = "219.149.8.161"
        const val DEFAULT_ALLOWED_PORTAL_REGEX =
            """^(219\.148\.210\.33|219\.14[89]\.\d+\.\d+)$"""
    }
}
