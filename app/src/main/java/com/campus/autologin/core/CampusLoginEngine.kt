package com.campus.autologin.core

import android.content.Context
import android.net.Network
import android.net.Uri
import com.campus.autologin.data.AppConfig
import com.campus.autologin.data.LogStore
import com.campus.autologin.data.SecureCredentialStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
        detailMessage = "未检测到已连接的有效 Wi-Fi，请点击下方按钮打开 Wi-Fi 设置连接校园网。"
    )

    data class UntrustedPortal(val host: String) : LoginResult(
        shortStatus = "安全拦截",
        detailMessage = "检测到非白名单认证网关 ($host)，疑似非校园网热点，已拒绝发送账号密码。"
    )

    data class PortalNotReadyBadDhcp(val localIp: String) : LoginResult(
        shortStatus = "租约异常",
        detailMessage = "认证网关不可达且当前 IP ($localIp) 疑似路由器临时租约，请点击下方「开关 Wi-Fi」重连后重试。"
    )

    data class PortalNotReady(val host: String, val port: Int) : LoginResult(
        shortStatus = "网关未就绪",
        detailMessage = "已连续重试仍无法连接认证网关 $host:$port，请确认已连接到校园网 Wi-Fi。"
    )

    data class Failed(val reason: String) : LoginResult(
        shortStatus = "认证失败",
        detailMessage = reason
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
 * 校园网 / ChinaNet Portal 网页认证核心引擎（由原 Windows login.ps1 完整移植并针对安卓增强）。
 * 增强特性：
 * - 纯 IP 探针优先 + 标准 Captive Portal 备用探针，提高 302 捕获率
 * - 自动从 302 重定向中提取并缓存手机真实 MAC / wlanacname / nasip，解决安卓 10+ 无法读 MAC 的痛点
 * - 针对刚连 Wi-Fi 时的短暂抖动自动重试（最多 3 次）
 * - 网关常见错误智能翻译为中文可执行建议
 */
class CampusLoginEngine(context: Context) {

    private val wifiResolver = WifiNetworkResolver(context)
    private val logStore = LogStore(context)
    private val credentialStore = SecureCredentialStore(context)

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
        sourceTag: String = "App",
        maxAttempts: Int = DEFAULT_MAX_ATTEMPTS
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

        var lastResult: LoginResult = LoginResult.PortalNotReady(
            config.defaultPortalHost,
            config.defaultPortalPort
        )

        val attempts = maxAttempts.coerceIn(1, 5)
        for (attempt in 1..attempts) {
            lastResult = executeSingleAttempt(
                wifi = wifi,
                config = config,
                sourceTag = sourceTag,
                attempt = attempt,
                totalAttempts = attempts
            )

            // 成功、安全拦截或明确业务失败（如密码错误/超限）不再无意义重试
            val shouldRetry = lastResult is LoginResult.PortalNotReady ||
                lastResult is LoginResult.PortalNotReadyBadDhcp ||
                lastResult is LoginResult.Error

            if (!shouldRetry || attempt >= attempts) {
                break
            }

            logStore.append("[$sourceTag] 第 $attempt/$attempts 次暂未就绪，1.5 秒后自动重试...")
            delay(RETRY_DELAY_MS)
        }

        lastResult
    }

    private fun executeSingleAttempt(
        wifi: WifiNetworkInfo,
        config: AppConfig,
        sourceTag: String,
        attempt: Int,
        totalAttempts: Int
    ): LoginResult {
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
                return LoginResult.UntrustedPortal(host.ifEmpty { capturedRedirect })
            }
            portalScheme = scheme
            portalHost = host
            portalPort = if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80

            // 自动学习并缓存网关下发的真实手机 MAC 与 AC/NAS 参数
            val discoveredMac = uri.getQueryParameter("usermac")
            val discoveredAc = uri.getQueryParameter("wlanacname")
            val discoveredNas = uri.getQueryParameter("nasip")
            credentialStore.cacheDiscoveredPortalParams(
                userMac = discoveredMac,
                wlanAcName = discoveredAc,
                nasIp = discoveredNas,
                portalHost = portalHost,
                portalPort = portalPort
            )

            if (attempt == 1) {
                val macHint = discoveredMac?.let { " (已缓存 MAC: $it)" }.orEmpty()
                logStore.append("[$sourceTag] 已捕获认证网关：$portalScheme://$portalHost:$portalPort$macHint")
            }
            capturedRedirect
        } else {
            val macStr = config.fallbackMac.ifBlank { FALLBACK_MAC }
            val acName = config.cachedWlanAcName.ifBlank { AppConfig.DEFAULT_WLAN_AC_NAME }
            val nasIp = config.cachedNasIp.ifBlank { AppConfig.DEFAULT_NAS_IP }
            if (attempt == 1) {
                logStore.append("[$sourceTag] 未捕获 302 跳转，使用缓存参数直连 $portalHost:$portalPort。")
            }
            "http://$portalHost:$portalPort/?wlanacname=$acName&nasip=$nasIp&userip=${wifi.ipv4}&usermac=$macStr&url=http://www.msftconnecttest.com/redirect"
        }

        if (!testTcpPort(wifi.network, portalHost, portalPort, timeoutMs = 1500)) {
            return if (wifi.ipv4.startsWith("192.168.")) {
                if (attempt == totalAttempts) {
                    logStore.append("[$sourceTag] 网关不可达且 IP=${wifi.ipv4} 疑似临时租约。")
                }
                LoginResult.PortalNotReadyBadDhcp(wifi.ipv4)
            } else {
                if (attempt == totalAttempts) {
                    logStore.append("[$sourceTag] 认证网关 $portalHost:$portalPort 暂不可达。")
                }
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

        return try {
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
                    val rawReason = errorMatch?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
                        ?: responseText.trim().take(120).ifEmpty { "服务器返回空响应" }
                    val friendly = translateGatewayError(rawReason)
                    logStore.append("[$sourceTag] 【失败】$friendly")
                    LoginResult.Failed(friendly)
                }
            }
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            if (attempt == totalAttempts) {
                logStore.append("[$sourceTag] 【异常】$msg")
            }
            LoginResult.Error(msg)
        }
    }

    private fun translateGatewayError(raw: String): String {
        val lower = raw.lowercase()
        return when {
            lower.contains("limit") || lower.contains("max") || lower.contains("online") ||
                raw.contains("超限") || raw.contains("在线数") || raw.contains("终端数") ->
                "同时在线设备数已满，请先下线一台旧设备后再试（原始提示：$raw）"

            lower.contains("password") || lower.contains("passwd") || lower.contains("auth fail") ||
                lower.contains("invalid") || raw.contains("密码") || raw.contains("认证失败") ->
                "账号或密码有误，请检查后重新保存（原始提示：$raw）"

            lower.contains("arrear") || lower.contains("balance") || lower.contains("fee") ||
                raw.contains("欠费") || raw.contains("余额") || raw.contains("停机") ->
                "校园网账号可能欠费或停机，请检查宽带状态（原始提示：$raw）"

            lower.contains("mac") ->
                "网关校验 MAC 未通过，请先断开重连 Wi-Fi 或在高级设置中核对备用 MAC（原始提示：$raw）"

            lower.contains("time") || raw.contains("时段") || raw.contains("禁网") ->
                "当前可能处于校园网断网时段（原始提示：$raw）"

            else -> "认证失败：$raw"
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
     * 优先使用纯 IP 探针（零 DNS 延迟），未命中时再尝试标准 Captive Portal 探针提高兼容性。
     */
    private fun discoverPortalRedirectUrl(network: Network): String? {
        for (probeUrl in PORTAL_DISCOVERY_PROBES) {
            val loc = probeRedirectOnce(network, probeUrl, timeoutMs = 900)
            if (loc != null) return loc
        }
        for (probeUrl in PORTAL_FALLBACK_PROBES) {
            val loc = probeRedirectOnce(network, probeUrl, timeoutMs = 1000)
            if (loc != null) return loc
        }
        return null
    }

    private fun probeRedirectOnce(network: Network, probeUrl: String, timeoutMs: Int): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (network.openConnection(URL(probeUrl), Proxy.NO_PROXY) as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                useCaches = false
            }
            conn.responseCode
            val loc = conn.getHeaderField("Location")
            if (isPortalRedirect(loc)) loc else null
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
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
        private const val DEFAULT_MAX_ATTEMPTS = 3
        private const val RETRY_DELAY_MS = 1500L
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

        private val PORTAL_FALLBACK_PROBES = listOf(
            "http://www.msftconnecttest.com/redirect",
            "http://captive.apple.com/hotspot-detect.html"
        )

        private val CONNECTIVITY_REFRESH_PROBES = listOf(
            "http://connect.rom.miui.com/generate_204",
            "http://connectivitycheck.gstatic.com/generate_204"
        )
    }
}
