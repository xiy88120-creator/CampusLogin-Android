package com.campus.autologin.core

import android.content.Context
import android.net.Network
import android.net.Uri
import com.campus.autologin.data.AppConfig
import com.campus.autologin.data.LogStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

sealed class LoginResult(val shortStatus: String, val detailMessage: String) {
    data object Success : LoginResult(
        shortStatus = "已联网",
        detailMessage = "校园网自动认证成功，已刷新系统联网状态。"
    )

    data object AlreadyOnline : LoginResult(
        shortStatus = "已在线",
        detailMessage = "当前 Wi-Fi 已正常连通互联网，无需重复登录。"
    )

    data object MissingCredentials : LoginResult(
        shortStatus = "未配置",
        detailMessage = "请先在 App 中填写并保存校园网账号和密码。"
    )

    data object NoWifi : LoginResult(
        shortStatus = "未连 Wi-Fi",
        detailMessage = "未检测到已连接的有效 Wi-Fi，请先连接校园网 Wi-Fi。"
    )

    data class UntrustedPortal(val host: String) : LoginResult(
        shortStatus = "安全拦截",
        detailMessage = "检测到非白名单认证网关 ($host)，疑似非校园网热点，已拒绝发送账号密码。"
    )

    data class PortalNotReadyBadDhcp(val localIp: String) : LoginResult(
        shortStatus = "租约异常",
        detailMessage = "认证网关不可达且当前 IP ($localIp) 疑似临时租约，请尝试关闭并重开 Wi-Fi 后重试。"
    )

    data class PortalNotReady(val host: String, val port: Int) : LoginResult(
        shortStatus = "网关未就绪",
        detailMessage = "无法连接认证网关 $host:$port，请确认已连接到校园网 Wi-Fi。"
    )

    data class Failed(val reason: String) : LoginResult(
        shortStatus = "认证失败",
        detailMessage = "认证失败：$reason"
    )

    data class Error(val message: String) : LoginResult(
        shortStatus = "请求异常",
        detailMessage = "网络请求异常：$message"
    )
}

data class NetworkStatus(
    val hasWifi: Boolean,
    val localIp: String?,
    val isOnline: Boolean,
    val detectedPortalHost: String?
)

/**
 * 校园网 / ChinaNet Portal 网页认证核心引擎（由原 Windows login.ps1 完整移植）。
 * 特点：纯 IP 探针零 DNS 阻塞、Wi-Fi Network 物理直连绕过 VPN/流量、防钓鱼白名单校验。
 */
class CampusLoginEngine(context: Context) {

    private val wifiResolver = WifiNetworkResolver(context)
    private val logStore = LogStore(context)

    suspend fun inspectNetwork(): NetworkStatus = withContext(Dispatchers.IO) {
        val wifi = wifiResolver.findActiveWifi()
        if (wifi == null) {
            return@withContext NetworkStatus(
                hasWifi = false,
                localIp = null,
                isOnline = false,
                detectedPortalHost = null
            )
        }
        val online = testOnline(wifi.network)
        val portalHost = if (!online) {
            discoverPortalRedirectUrl(wifi.network)?.let { Uri.parse(it).host }
        } else {
            null
        }
        NetworkStatus(
            hasWifi = true,
            localIp = wifi.ipv4,
            isOnline = online,
            detectedPortalHost = portalHost
        )
    }

    suspend fun login(
        config: AppConfig,
        sourceTag: String = "App"
    ): LoginResult = withContext(Dispatchers.IO) {
        if (!config.hasCredentials) {
            logStore.append("[$sourceTag] 未配置账号或密码，已取消认证。")
            return@withContext LoginResult.MissingCredentials
        }

        val wifi = wifiResolver.findActiveWifi()
        if (wifi == null) {
            logStore.append("[$sourceTag] 未检测到有效 Wi-Fi 连接。")
            return@withContext LoginResult.NoWifi
        }

        logStore.append("[$sourceTag] 开始检测 Wi-Fi (${wifi.ipv4}) 联网状态...")
        if (testOnline(wifi.network)) {
            wifiResolver.reportConnectivityRestored(wifi.network)
            logStore.append("[$sourceTag] 当前 Wi-Fi 已正常在线，无需登录。")
            return@withContext LoginResult.AlreadyOnline
        }

        var portalScheme = "http"
        var portalHost = config.defaultPortalHost
        var portalPort = config.defaultPortalPort

        val allowedRegex = try {
            Regex(config.allowedPortalRegex)
        } catch (_: Exception) {
            Regex(AppConfig.DEFAULT_ALLOWED_PORTAL_REGEX)
        }

        val capturedRedirect = discoverPortalRedirectUrl(wifi.network)
        val redirectUrl = if (!capturedRedirect.isNullOrBlank()) {
            val uri = Uri.parse(capturedRedirect)
            val scheme = uri.scheme?.lowercase().orEmpty()
            val host = uri.host.orEmpty()
            if (scheme !in setOf("http", "https") || !allowedRegex.matches(host)) {
                logStore.append("[$sourceTag] 【安全拦截】非白名单网关：$host")
                return@withContext LoginResult.UntrustedPortal(host.ifEmpty { capturedRedirect })
            }
            portalScheme = scheme
            portalHost = host
            portalPort = if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80
            logStore.append("[$sourceTag] 已捕获认证网关：$portalScheme://$portalHost:$portalPort")
            capturedRedirect
        } else {
            val macStr = config.fallbackMac.ifBlank { FALLBACK_MAC }
            logStore.append("[$sourceTag] 未捕获 302 跳转，使用默认网关 $portalHost:$portalPort 尝试直连。")
            "http://$portalHost:$portalPort/?wlanacname=0086.0411.161.00&nasip=219.149.8.161&userip=${wifi.ipv4}&usermac=$macStr&url=http://www.msftconnecttest.com/redirect"
        }

        // 前置探测目标认证服务器端口是否物理可达
        if (!testTcpPort(wifi.network, portalHost, portalPort, timeoutMs = 1500)) {
            return@withContext if (wifi.ipv4.startsWith("192.168.")) {
                logStore.append("[$sourceTag] 网关不可达且 IP=${wifi.ipv4} 疑似临时租约。")
                LoginResult.PortalNotReadyBadDhcp(wifi.ipv4)
            } else {
                logStore.append("[$sourceTag] 认证网关 $portalHost:$portalPort 暂不可达。")
                LoginResult.PortalNotReady(portalHost, portalPort)
            }
        }

        val postUrl = "$portalScheme://$portalHost:$portalPort/web/connect"
        val postBody = buildString {
            append("web-auth-user=").append(encodeForm(config.username))
            append("&web-auth-password=").append(encodeForm(config.password))
            append("&remember-credentials=true")
            append("&redirect-url=").append(encodeForm(redirectUrl))
        }
        val cookieHeader = "redirect-url=$redirectUrl"

        return@withContext try {
            val responseText = sendDirectPost(
                network = wifi.network,
                urlStr = postUrl,
                postBody = postBody,
                cookieHeader = cookieHeader
            )
            when {
                responseText.contains("\"session\"") ||
                    responseText.contains("\"context\"") ||
                    responseText.contains("session-context") -> {
                    refreshAndroidConnectivity(wifi.network)
                    logStore.append("[$sourceTag] 【成功】校园网认证成功！")
                    LoginResult.Success
                }

                else -> {
                    val errorMatch = ERROR_REGEX.find(responseText)
                    val reason = errorMatch?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
                        ?: responseText.trim().take(120).ifEmpty { "服务器返回空响应" }
                    logStore.append("[$sourceTag] 【失败】$reason")
                    LoginResult.Failed(reason)
                }
            }
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            logStore.append("[$sourceTag] 【异常】$msg")
            LoginResult.Error(msg)
        }
    }

    private fun testTcpPort(
        network: Network,
        host: String,
        port: Int,
        timeoutMs: Int
    ): Boolean {
        return try {
            network.socketFactory.createSocket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 两阶段连通性检测：纯 IP TCP 443 + 纯 IP HTTP 防 Portal 302 劫持校验。
     */
    private fun testOnline(network: Network): Boolean {
        val tcpOk = testTcpPort(network, "223.5.5.5", 443, 800) ||
            testTcpPort(network, "119.29.29.29", 443, 800)
        if (!tcpOk) {
            return false
        }

        for (probeUrl in ONLINE_HTTP_PROBES) {
            var conn: HttpURLConnection? = null
            try {
                conn = (network.openConnection(URL(probeUrl), Proxy.NO_PROXY) as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = false
                    connectTimeout = 1000
                    readTimeout = 1000
                    useCaches = false
                }
                conn.responseCode
                val loc = conn.getHeaderField("Location")
                if (isPortalRedirect(loc)) {
                    return false
                }
                return true
            } catch (_: Exception) {
            } finally {
                conn?.disconnect()
            }
        }
        return false
    }

    /**
     * 纯 IP 探测获取校园网网关 302 重定向 URL，避免离线时 DNS 解析超时卡顿。
     */
    private fun discoverPortalRedirectUrl(network: Network): String? {
        for (probeUrl in PORTAL_DISCOVERY_PROBES) {
            var conn: HttpURLConnection? = null
            try {
                conn = (network.openConnection(URL(probeUrl), Proxy.NO_PROXY) as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = false
                    connectTimeout = 1000
                    readTimeout = 1000
                    useCaches = false
                }
                conn.responseCode
                val loc = conn.getHeaderField("Location")
                if (isPortalRedirect(loc)) {
                    return loc
                }
            } catch (_: Exception) {
            } finally {
                conn?.disconnect()
            }
        }
        return null
    }

    private fun isPortalRedirect(location: String?): Boolean {
        if (location.isNullOrBlank()) return false
        return location.contains("219.148.210.33") ||
            location.contains(":9090") ||
            location.contains("/web") ||
            location.contains("wlanacname")
    }

    private fun sendDirectPost(
        network: Network,
        urlStr: String,
        postBody: String,
        cookieHeader: String
    ): String {
        val bytes = postBody.toByteArray(StandardCharsets.UTF_8)
        val conn = (network.openConnection(URL(urlStr), Proxy.NO_PROXY) as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            doInput = true
            instanceFollowRedirects = false
            useCaches = false
            connectTimeout = 4000
            readTimeout = 4000
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
            )
            setRequestProperty("Cookie", cookieHeader)
            setFixedLengthStreamingMode(bytes.size)
        }

        return try {
            conn.outputStream.use { out ->
                out.write(bytes)
                out.flush()
            }
            val stream = if (conn.responseCode in 200..399) {
                conn.inputStream
            } else {
                conn.errorStream ?: conn.inputStream
            }
            if (stream == null) {
                ""
            } else {
                BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { it.readText() }
            }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 通知 Android 重新评估当前 Wi-Fi 的连通性，尽快消除状态栏“无互联网连接 / 需要登录”提示。
     */
    private fun refreshAndroidConnectivity(network: Network) {
        wifiResolver.reportConnectivityRestored(network)
        for (probeUrl in CONNECTIVITY_REFRESH_PROBES) {
            var conn: HttpURLConnection? = null
            try {
                conn = (network.openConnection(URL(probeUrl), Proxy.NO_PROXY) as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 1500
                    readTimeout = 1500
                    useCaches = false
                }
                conn.responseCode
            } catch (_: Exception) {
            } finally {
                conn?.disconnect()
            }
        }
    }

    private fun encodeForm(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")

    companion object {
        private const val FALLBACK_MAC = "00:00:00:00:00:00"
        private val ERROR_REGEX = Regex(""""error"\s*:\s*"([^"]+)"""")

        private val ONLINE_HTTP_PROBES = listOf(
            "http://223.5.5.5/",
            "http://119.29.29.29/"
        )

        private val PORTAL_DISCOVERY_PROBES = listOf(
            "http://223.5.5.5/",
            "http://1.1.1.1/",
            "http://119.29.29.29/"
        )

        private val CONNECTIVITY_REFRESH_PROBES = listOf(
            "http://connect.rom.miui.com/generate_204",
            "http://connectivitycheck.gstatic.com/generate_204"
        )
    }
}
