package com.campus.autologin.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.TrafficStats
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.location.LocationManager
import android.os.Build
import android.provider.Settings
import com.campus.autologin.data.LastResultState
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
    val linkSpeedMbps: Int,
    val isCaptive: Boolean = false
)

/**
 * 判断“实际上已经在校园网上”。
 *
 * 校园网是门禁（captive）认证，系统自带的探测被劫持后往往永远不置 VALIDATED，
 * 如果只用 isValidated 判断，小组件会在「已连接 / 待认证」之间来回跳，守护服务也会
 * 一遍遍重跑认证、屏幕上闪「自动连接...」。所以这里补一条：系统没有明确报门禁时，
 * 以“我们刚刚确实认证成功过”为准。
 */
fun LocalWifiSnapshot.isEffectivelyOnline(
    last: LastResultState,
    graceMs: Long = 90_000L,
    nowMs: Long = System.currentTimeMillis()
): Boolean {
    if (!hasWifi) return false
    if (isValidated) return true
    if (isCaptive) return false
    return last.isConnected && nowMs - last.updatedAtMillis <= graceMs
}

data class TrafficSampleStart(
    val rxBytes: Long,
    val txBytes: Long,
    val timestampMs: Long
)

enum class CurrentSsidStatus {
    AVAILABLE,
    NO_WIFI,
    LOCATION_DISABLED,
    UNAVAILABLE
}

data class CurrentSsidResult(
    val ssid: String = "",
    val status: CurrentSsidStatus
)

data class TrafficAndLatencySnapshot(
    val pillText: String,
    val speedText: String,
    val downRateText: String,
    val upRateText: String,
    val latencyMs: Int,
    val latencyText: String,
    val summaryText: String
)

data class WifiRadioMetrics(
    val linkSpeedMbps: Int,
    val rssiDbm: Int,
    val signalQualityLabel: String,
    val frequencyMhz: Int,
    val bandLabel: String,
    val standardLabel: String
) {
    val bandAndStandardText: String
        get() = listOf(bandLabel, standardLabel)
            .filter { it.isNotBlank() && it != "--" }
            .joinToString(" · ")
            .ifEmpty { "Wi-Fi 链路" }

    val signalSummaryText: String
        get() = if (rssiDbm in -120..-1) {
            "${rssiDbm}dBm · $signalQualityLabel"
        } else {
            "信号正常"
        }
}

data class WifiNetworkInfo(
    val network: Network,
    val ssid: String,
    val ipv4: String,
    val gateway: String?,
    val dnsServers: List<String>,
    val isVpnActive: Boolean,
    val isValidatedBySystem: Boolean,
    val linkSpeedMbps: Int,
    val radioMetrics: WifiRadioMetrics
)

/**
 * 物理 Wi-Fi 网卡精准绑定与无线链路遥测解析器 v3.0：
 * 1. 显式过滤 VPN 虚拟网卡（NET_CAPABILITY_NOT_VPN），支持双 WLAN 加速下优选主物理 Wi-Fi
 * 2. 兼容刚开 Wi-Fi 时的 DHCP 握手等待（onLinkPropertiesChanged 动态监听 IPv4 下发）
 * 3. 无需定位权限即可提取 2.4G/5G/6G 频段、Wi-Fi 4/5/6/7 协议、RSSI 信号强度与协商速率
 * 4. 提供安全的进程级物理网卡临时强绑（withProcessBoundToWifi）以穿透国产系统双卡数据加速干扰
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

    suspend fun findActiveWifi(timeoutMs: Long = 900L): WifiNetworkInfo? {
        val instantMatch = findWifiFromAllNetworks()
        if (instantMatch != null) {
            return buildWifiInfo(instantMatch.first, instantMatch.second)
        }

        val deferred = CompletableDeferred<Pair<Network, String>?>()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val ip = extractIpv4(network)
                if (!deferred.isCompleted && ip != null) {
                    deferred.complete(network to ip)
                }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                val ip = extractIpv4FromLinkProps(linkProperties)
                if (!deferred.isCompleted && ip != null) {
                    deferred.complete(network to ip)
                }
            }
        }

        val awaited = try {
            connectivityManager.registerNetworkCallback(request, callback)
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } catch (_: Exception) {
            null
        } finally {
            try {
                connectivityManager.unregisterNetworkCallback(callback)
            } catch (_: Exception) {
            }
        } ?: findWifiFromAllNetworks() ?: findFallbackActiveWifi()?.let { net ->
            extractIpv4(net)?.let { ip -> net to ip }
        }

        if (awaited == null) {
            return null
        }

        return buildWifiInfo(awaited.first, awaited.second)
    }

    /**
     * 刷新同一物理网卡的最新 IPv4（防止 DHCP 续租/切 AP 后仍使用旧 IP）。
     */
    fun refreshIpv4(network: Network): String? {
        return extractIpv4(network) ?: findWifiFromAllNetworks()?.second
    }

    /**
     * 临时将当前进程所有底层 Socket 与 DNS 解析强制锁定至物理 Wi-Fi 网卡，执行完毕后自动恢复。
     */
    suspend fun <T> withProcessBoundToWifi(network: Network, block: suspend () -> T): T {
        val previous = try {
            connectivityManager.boundNetworkForProcess
        } catch (_: Exception) {
            null
        }
        var boundChanged = false
        try {
            if (previous != network) {
                boundChanged = runCatching {
                    connectivityManager.bindProcessToNetwork(network)
                }.getOrDefault(false)
            }
            return block()
        } finally {
            if (boundChanged) {
                runCatching {
                    connectivityManager.bindProcessToNetwork(previous)
                }
            }
        }
    }

    fun readCurrentSsid(): CurrentSsidResult {
        val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val legacyInfo = runCatching { wifiManager?.connectionInfo }.getOrNull()
        val networks = buildList {
            connectivityManager.activeNetwork?.let { add(it) }
            connectivityManager.allNetworks.forEach { network ->
                if (!contains(network)) add(network)
            }
        }
        val wifiCapabilities = networks.mapNotNull { network ->
            connectivityManager.getNetworkCapabilities(network)
        }.filter { caps ->
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }

        // 不依赖 IPv4： captive portal、DHCP 未完成时也应尽量读取当前名称。
        val ssid = wifiCapabilities.asSequence()
            .map { caps -> resolveSsid(caps, legacyInfo) }
            .firstOrNull { it.isNotBlank() }
            .orEmpty()
            .ifBlank { resolveSsid(null, legacyInfo) }
        if (ssid.isNotBlank()) {
            return CurrentSsidResult(ssid, CurrentSsidStatus.AVAILABLE)
        }
        if (!isSystemLocationEnabled()) {
            return CurrentSsidResult(status = CurrentSsidStatus.LOCATION_DISABLED)
        }
        val hasConnectedWifi = wifiCapabilities.isNotEmpty() || (legacyInfo?.networkId ?: -1) != -1
        if (wifiManager?.isWifiEnabled == false || !hasConnectedWifi) {
            return CurrentSsidResult(status = CurrentSsidStatus.NO_WIFI)
        }
        return CurrentSsidResult(status = CurrentSsidStatus.UNAVAILABLE)
    }

    private fun isSystemLocationEnabled(): Boolean {
        val manager = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            manager?.isLocationEnabled == true
        } else {
            runCatching {
                Settings.Secure.getInt(
                    appContext.contentResolver,
                    Settings.Secure.LOCATION_MODE,
                    Settings.Secure.LOCATION_MODE_OFF
                ) != Settings.Secure.LOCATION_MODE_OFF
            }.getOrDefault(false)
        }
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
        val captive = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) == true
        val radio = resolveRadioMetrics(caps)
        return LocalWifiSnapshot(
            hasWifi = true,
            ipv4 = match.second,
            isValidated = validated,
            linkSpeedMbps = radio.linkSpeedMbps,
            isCaptive = captive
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
     * 复用认证/检测期间的时间窗口采样实时上下行网速（若窗口不足 250ms 才短补），同时测算外网延迟。
     */
    suspend fun finishTrafficAndLatency(
        network: Network,
        linkSpeedMbps: Int,
        startSample: TrafficSampleStart,
        knownLatencyMs: Int = -1,
        minSampleWindowMs: Long = 120L
    ): TrafficAndLatencySnapshot {
        val elapsed = System.currentTimeMillis() - startSample.timestampMs
        if (minSampleWindowMs > 0L && elapsed < minSampleWindowMs) {
            delay(minSampleWindowMs - elapsed)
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

        val downRate = formatCompactRate(rxBps)
        val upRate = formatCompactRate(txBps)
        val pillText = if (linkSpeedMbps > 0) "${linkSpeedMbps}M" else "在线"
        val speedText = "↓$downRate ↑$upRate"
        val latencyText = if (rttMs > 0) "${rttMs}ms" else "--"

        val summaryText = buildString {
            append(speedText)
            if (linkSpeedMbps > 0) append(" · ${linkSpeedMbps}M")
            if (rttMs > 0) append(" · ${rttMs}ms")
        }

        return TrafficAndLatencySnapshot(
            pillText = pillText,
            speedText = speedText,
            downRateText = downRate,
            upRateText = upRate,
            latencyMs = rttMs,
            latencyText = latencyText,
            summaryText = summaryText
        )
    }

    fun measureTcpLatencyMs(network: Network): Int {
        for (host in listOf("223.5.5.5", "119.29.29.29", "180.76.76.76")) {
            val start = System.currentTimeMillis()
            try {
                network.socketFactory.createSocket().use { socket ->
                    socket.connect(InetSocketAddress(host, 443), 650)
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
                val kb = bytesPerSec.toDouble() / 1024.0
                if (kb < 10.0) String.format(Locale.US, "%.1fK/s", kb)
                else "${kb.toInt()}K/s"
            }

            bytesPerSec > 0L -> "${bytesPerSec}B/s"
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
        data class WifiCandidate(
            val network: Network,
            val ip: String,
            val hasInternetCap: Boolean,
            val isActive: Boolean,
            val isCampusRange: Boolean
        )

        val active = connectivityManager.activeNetwork
        val candidates = connectivityManager.allNetworks.mapNotNull { network ->
            val caps = connectivityManager.getNetworkCapabilities(network) ?: return@mapNotNull null
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return@mapNotNull null
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return@mapNotNull null
            val ip = extractIpv4(network) ?: return@mapNotNull null
            WifiCandidate(
                network = network,
                ip = ip,
                hasInternetCap = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                isActive = network == active,
                isCampusRange = !ip.startsWith("192.168.")
            )
        }
        if (candidates.isEmpty()) return null

        val chosen = candidates.sortedWith(
            compareByDescending<WifiCandidate> { it.isActive }
                .thenByDescending { it.hasInternetCap }
                .thenByDescending { it.isCampusRange }
        ).first()
        return chosen.network to chosen.ip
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
        val radioMetrics = resolveRadioMetrics(caps)

        return WifiNetworkInfo(
            network = network,
            ssid = resolveSsid(caps),
            ipv4 = ipv4,
            gateway = gateway,
            dnsServers = dnsServers,
            isVpnActive = isVpnActive(),
            isValidatedBySystem = validated,
            linkSpeedMbps = radioMetrics.linkSpeedMbps,
            radioMetrics = radioMetrics
        )
    }

    @Suppress("DEPRECATION")
    private fun resolveSsid(caps: NetworkCapabilities?, cachedLegacyInfo: WifiInfo? = null): String {
        val transportInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            caps?.transportInfo as? WifiInfo
        } else null
        val legacyInfo = cachedLegacyInfo ?: runCatching {
            (appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.connectionInfo
        }.getOrNull()
        val direct = cleanSsid(transportInfo?.ssid).ifBlank { cleanSsid(legacyInfo?.ssid) }
        if (direct.isNotBlank()) return direct
        return resolveSsidFromScan(legacyInfo)
    }

    private fun cleanSsid(raw: String?): String {
        val cleaned = raw?.trim()?.removeSurrounding("\"")?.trim().orEmpty()
        return cleaned.takeUnless {
            it.isEmpty() || it.equals("<unknown ssid>", ignoreCase = true)
        }.orEmpty()
    }

    @Suppress("DEPRECATION")
    private fun resolveSsidFromScan(legacyInfo: WifiInfo?): String {
        val bssid = legacyInfo?.bssid?.takeIf {
            it.isNotBlank() && it != "00:00:00:00:00:00" && it != "02:00:00:00:00:00"
        } ?: return ""
        val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val match = runCatching {
            wifiManager?.scanResults?.firstOrNull { result -> result.BSSID.equals(bssid, ignoreCase = true) }
        }.getOrNull() ?: return ""
        val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            match.wifiSsid?.toString()
        } else {
            match.SSID
        }
        return cleanSsid(raw)
    }

    @Suppress("DEPRECATION")
    private fun resolveRadioMetrics(caps: NetworkCapabilities?): WifiRadioMetrics {
        var wifiInfo: WifiInfo? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            wifiInfo = caps?.transportInfo as? WifiInfo
        }
        if (wifiInfo == null || wifiInfo.linkSpeed <= 0) {
            try {
                val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val legacy = wm?.connectionInfo
                if (legacy != null && (wifiInfo == null || legacy.linkSpeed > 0)) {
                    wifiInfo = legacy
                }
            } catch (_: Exception) {
            }
        }

        val downstreamKbps = caps?.linkDownstreamBandwidthKbps ?: 0
        val speedMbps = when {
            wifiInfo != null && wifiInfo.linkSpeed > 0 -> wifiInfo.linkSpeed
            downstreamKbps > 0 -> (downstreamKbps / 1000).coerceAtLeast(1)
            else -> -1
        }

        val rssi = wifiInfo?.rssi?.takeIf { it in -126..-1 } ?: -127
        val signalLabel = when {
            rssi >= -58 -> "极佳"
            rssi >= -68 -> "良好"
            rssi >= -78 -> "一般"
            rssi > -126 -> "较弱"
            else -> "--"
        }

        val freq = wifiInfo?.frequency?.takeIf { it > 0 } ?: -1
        val band = when {
            freq in 2400..2499 -> "2.4G"
            freq in 4900..5899 -> "5G"
            freq >= 5900 -> "6G"
            else -> ""
        }

        val standard = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wifiInfo != null) {
            when (wifiInfo.wifiStandard) {
                ScanResult.WIFI_STANDARD_11BE -> "Wi-Fi 7"
                ScanResult.WIFI_STANDARD_11AX -> "Wi-Fi 6"
                ScanResult.WIFI_STANDARD_11AC -> "Wi-Fi 5"
                ScanResult.WIFI_STANDARD_11N -> "Wi-Fi 4"
                ScanResult.WIFI_STANDARD_LEGACY -> "Wi-Fi"
                else -> ""
            }
        } else {
            ""
        }

        return WifiRadioMetrics(
            linkSpeedMbps = speedMbps,
            rssiDbm = rssi,
            signalQualityLabel = signalLabel,
            frequencyMhz = freq,
            bandLabel = band,
            standardLabel = standard
        )
    }

    private fun extractIpv4(network: Network): String? {
        val linkProps = connectivityManager.getLinkProperties(network) ?: return null
        return extractIpv4FromLinkProps(linkProps)
    }

    private fun extractIpv4FromLinkProps(linkProps: LinkProperties): String? {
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
            // 只上报“已连通”。先报 false 会把系统的 VALIDATED 清掉，
            // 图标闪“无互联网”，还会让服务里的 isValidated 判断反复误触发。
            connectivityManager.reportNetworkConnectivity(network, true)
        } catch (_: Exception) {
        }
    }
}
