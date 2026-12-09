package com.campus.autologin.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.TrafficStats
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.util.Locale

data class LocalWifiSnapshot(
    val hasWifi: Boolean,
    val ipv4: String?,
    val isValidated: Boolean,
    val linkSpeedMbps: Int
)

data class TrafficSampleStart(
    val rxBytes: Long,
    val txBytes: Long,
    val timestampMs: Long
)

data class TrafficAndLatencySnapshot(
    val pillText: String,
    val speedText: String,
    val latencyText: String,
    val summaryText: String
)

data class WifiNetworkInfo(
    val network: Network,
    val ipv4: String,
    val gateway: String?,
    val dnsServers: List<String>,
    val isVpnActive: Boolean,
    val isValidatedBySystem: Boolean,
    val linkSpeedMbps: Int
)

/**
 * 获取当前已连接的物理 Wi-Fi Network 对象、IPv4/网关/DNS、协商速率与实时网速。
 * 显式过滤 VPN 网卡（NET_CAPABILITY_NOT_VPN），即使同时开启了 5G 流量或 Clash/Mihomo，
 * 也能精准绑定到底层物理 Wi-Fi 网卡发送认证请求。
 */
class WifiNetworkResolver(context: Context) {

    private val appContext = context.applicationContext
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    fun isVpnActive(): Boolean {
        val active = connectivityManager.activeNetwork ?: return false
        val caps = connectivityManager.getNetworkCapabilities(active) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

    suspend fun findActiveWifi(timeoutMs: Long = 450L): WifiNetworkInfo? {
        val instantMatch = findWifiFromAllNetworks()
        if (instantMatch != null) {
            return buildWifiInfo(instantMatch.first, instantMatch.second)
        }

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

    /**
     * 快速读取本地 Wi-Fi 连接态与协商速率（无网络发包，耗时 < 2ms，适合小组件本地刷新）。
     */
    fun inspectLocalWifiSnapshot(): LocalWifiSnapshot {
        val match = findWifiFromAllNetworks() ?: return LocalWifiSnapshot(
            hasWifi = false,
            ipv4 = null,
            isValidated = false,
            linkSpeedMbps = -1
        )
        val caps = connectivityManager.getNetworkCapabilities(match.first)
        val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        val speedMbps = resolveLinkSpeedMbps(caps)
        return LocalWifiSnapshot(
            hasWifi = true,
            ipv4 = match.second,
            isValidated = validated,
            linkSpeedMbps = speedMbps
        )
    }

    fun beginTrafficSample(): TrafficSampleStart {
        return TrafficSampleStart(
            rxBytes = TrafficStats.getTotalRxBytes(),
            txBytes = TrafficStats.getTotalTxBytes(),
            timestampMs = System.currentTimeMillis()
        )
    }

    /**
     * 复用认证/检测期间的时间窗口采样实时上下行网速（若窗口不足 250ms 才短补），同时并行测外网延迟（ms）。
     */
    suspend fun finishTrafficAndLatency(
        network: Network,
        linkSpeedMbps: Int,
        startSample: TrafficSampleStart,
        knownLatencyMs: Int = -1
    ): TrafficAndLatencySnapshot {
        val elapsed = System.currentTimeMillis() - startSample.timestampMs
        if (elapsed < 260L) {
            delay(260L - elapsed)
        }

        val rttMs = if (knownLatencyMs > 0) knownLatencyMs else measureTcpLatencyMs(network)
        val rx2 = TrafficStats.getTotalRxBytes()
        val tx2 = TrafficStats.getTotalTxBytes()
        val dtMs = (System.currentTimeMillis() - startSample.timestampMs).coerceAtLeast(1L)

        var rxBps = 0L
        var txBps = 0L
        val unsupported = TrafficStats.UNSUPPORTED.toLong()
        if (startSample.rxBytes != unsupported && startSample.txBytes != unsupported &&
            rx2 != unsupported && tx2 != unsupported
        ) {
            if (rx2 >= startSample.rxBytes) rxBps = ((rx2 - startSample.rxBytes) * 1000L) / dtMs
            if (tx2 >= startSample.txBytes) txBps = ((tx2 - startSample.txBytes) * 1000L) / dtMs
        }

        val pillText = if (linkSpeedMbps > 0) "${linkSpeedMbps}M" else "在线"
        val speedText = "↓${formatCompactRate(rxBps)} ↑${formatCompactRate(txBps)}"
        val latencyText = if (rttMs > 0) "${rttMs}ms" else "--"

        val summaryText = buildString {
            append(speedText)
            if (linkSpeedMbps > 0) append(" · ${linkSpeedMbps}M")
            if (rttMs > 0) append(" · ${rttMs}ms")
        }

        return TrafficAndLatencySnapshot(
            pillText = pillText,
            speedText = speedText,
            latencyText = latencyText,
            summaryText = summaryText
        )
    }

    private fun measureTcpLatencyMs(network: Network): Int {
        for (host in listOf("223.5.5.5", "119.29.29.29")) {
            val start = System.currentTimeMillis()
            try {
                network.socketFactory.createSocket().use { socket ->
                    socket.connect(InetSocketAddress(host, 443), 700)
                }
                return (System.currentTimeMillis() - start).toInt().coerceAtLeast(1)
            } catch (_: Exception) {
            }
        }
        return -1
    }

    fun formatCompactRate(bytesPerSec: Long): String {
        return when {
            bytesPerSec >= 1024L * 1024L -> {
                val mb = bytesPerSec.toDouble() / (1024.0 * 1024.0)
                String.format(Locale.US, "%.1fM/s", mb)
            }

            bytesPerSec >= 1024L -> {
                val kb = bytesPerSec / 1024L
                "${kb}K/s"
            }

            else -> "0K/s"
        }
    }

    fun formatMaskedIp(ipv4: String?): String {
        if (ipv4.isNullOrBlank()) return "待认证"
        val parts = ipv4.split('.')
        return if (parts.size == 4) {
            "${parts[0]}.${parts[1]}.*.*"
        } else {
            ipv4
        }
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

        val dnsServers = linkProps?.dnsServers
            ?.mapNotNull { it.hostAddress }
            ?.distinct()
            .orEmpty()

        val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        val linkSpeedMbps = resolveLinkSpeedMbps(caps)

        return WifiNetworkInfo(
            network = network,
            ipv4 = ipv4,
            gateway = gateway,
            dnsServers = dnsServers,
            isVpnActive = isVpnActive(),
            isValidatedBySystem = validated,
            linkSpeedMbps = linkSpeedMbps
        )
    }

    @Suppress("DEPRECATION")
    private fun resolveLinkSpeedMbps(caps: NetworkCapabilities?): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val wifiInfo = caps?.transportInfo as? WifiInfo
            if (wifiInfo != null && wifiInfo.linkSpeed > 0) {
                return wifiInfo.linkSpeed
            }
        }
        try {
            val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val speed = wm?.connectionInfo?.linkSpeed ?: -1
            if (speed > 0) return speed
        } catch (_: Exception) {
        }
        val downstreamKbps = caps?.linkDownstreamBandwidthKbps ?: 0
        return if (downstreamKbps > 0) (downstreamKbps / 1000).coerceAtLeast(1) else -1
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
