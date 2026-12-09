package com.campus.autologin.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address

data class WifiNetworkInfo(
    val network: Network,
    val ipv4: String,
    val gateway: String?,
    val dnsServers: List<String>,
    val isVpnActive: Boolean,
    val isValidatedBySystem: Boolean
)

/**
 * 获取当前已连接的物理 Wi-Fi Network 对象及其 IPv4/网关/DNS 信息。
 * 显式过滤 VPN 网卡（NET_CAPABILITY_NOT_VPN），即使同时开启了 5G 流量或 Clash/Mihomo，
 * 也能精准绑定到底层物理 Wi-Fi 网卡发送认证请求。
 */
class WifiNetworkResolver(context: Context) {

    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    fun isVpnActive(): Boolean {
        val active = connectivityManager.activeNetwork ?: return false
        val caps = connectivityManager.getNetworkCapabilities(active) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

    suspend fun findActiveWifi(timeoutMs: Long = 450L): WifiNetworkInfo? {
        // 1. 极速直查现有网络列表（< 5ms，断网时不等待超时）
        val instantMatch = findWifiFromAllNetworks()
        if (instantMatch != null) {
            return buildWifiInfo(instantMatch.first, instantMatch.second)
        }

        // 2. 若刚连上 Wi-Fi，短时等待系统发布可用物理 Wi-Fi 网卡
        val deferred = CompletableDeferred<Network?>()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (!deferred.isCompleted && extractIpv4(network) != null) {
                    deferred.complete(network)
                }
            }
        }

        val wifiNetwork = try {
            connectivityManager.registerNetworkCallback(request, callback)
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } catch (_: Exception) {
            null
        } finally {
            try {
                connectivityManager.unregisterNetworkCallback(callback)
            } catch (_: Exception) {
            }
        } ?: findFallbackActiveWifi()

        if (wifiNetwork == null) {
            return null
        }

        val ipv4 = extractIpv4(wifiNetwork) ?: return null
        return buildWifiInfo(wifiNetwork, ipv4)
    }

    @Suppress("DEPRECATION")
    private fun findWifiFromAllNetworks(): Pair<Network, String>? {
        val candidates = connectivityManager.allNetworks.mapNotNull { network ->
            val caps = connectivityManager.getNetworkCapabilities(network) ?: return@mapNotNull null
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return@mapNotNull null
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return@mapNotNull null
            val ip = extractIpv4(network) ?: return@mapNotNull null
            network to ip
        }
        if (candidates.isEmpty()) return null
        // 优先选择系统活跃网络对应的 Wi-Fi，或公网/校园网段 IP（非 192.168 临时段）
        val active = connectivityManager.activeNetwork
        return candidates.firstOrNull { it.first == active }
            ?: candidates.firstOrNull { !it.second.startsWith("192.168.") }
            ?: candidates.first()
    }

    private fun findFallbackActiveWifi(): Network? {
        val active = connectivityManager.activeNetwork ?: return null
        val caps = connectivityManager.getNetworkCapabilities(active) ?: return null
        return if (
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        ) {
            active
        } else {
            null
        }
    }

    private fun buildWifiInfo(network: Network, ipv4: String): WifiNetworkInfo {
        val linkProps = connectivityManager.getLinkProperties(network)
        val caps = connectivityManager.getNetworkCapabilities(network)

        val gateway = linkProps?.routes
            ?.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }
            ?.gateway
            ?.hostAddress

        val dnsServers = linkProps?.dnsAddresses
            ?.mapNotNull { it.hostAddress }
            ?.distinct()
            .orEmpty()

        val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true

        return WifiNetworkInfo(
            network = network,
            ipv4 = ipv4,
            gateway = gateway,
            dnsServers = dnsServers,
            isVpnActive = isVpnActive(),
            isValidatedBySystem = validated
        )
    }

    private fun extractIpv4(network: Network): String? {
        val linkProps = connectivityManager.getLinkProperties(network) ?: return null
        return linkProps.linkAddresses
            .mapNotNull { it.address as? Inet4Address }
            .mapNotNull { it.hostAddress }
            .firstOrNull { ip ->
                !ip.startsWith("127.") &&
                    !ip.startsWith("169.254.") &&
                    !ip.startsWith("198.18.")
            }
    }

    fun reportConnectivityRestored(network: Network) {
        try {
            connectivityManager.reportNetworkConnectivity(network, true)
        } catch (_: Exception) {
        }
    }
}
