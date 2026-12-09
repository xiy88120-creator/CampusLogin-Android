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
    val ipv4: String
)

/**
 * 获取当前已连接的物理 Wi-Fi Network 对象及其 IPv4 地址。
 * 即使手机同时开启了移动数据或 VPN/代理，也能精准绑定到底层 Wi-Fi 网卡发送认证请求。
 */
class WifiNetworkResolver(context: Context) {

    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    suspend fun findActiveWifi(timeoutMs: Long = 1200L): WifiNetworkInfo? {
        // 1. 优先通过 NetworkCallback 获取非 VPN 的 Wi-Fi 网络（包含未完成认证的 Captive Portal 网络）
        val deferred = CompletableDeferred<Network?>()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (!deferred.isCompleted) {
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
        return WifiNetworkInfo(network = wifiNetwork, ipv4 = ipv4)
    }

    private fun findFallbackActiveWifi(): Network? {
        val active = connectivityManager.activeNetwork ?: return null
        val caps = connectivityManager.getNetworkCapabilities(active) ?: return null
        return if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) active else null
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
