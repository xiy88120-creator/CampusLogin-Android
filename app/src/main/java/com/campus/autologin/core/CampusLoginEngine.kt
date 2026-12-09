package com.campus.autologin.core

import android.content.Context
import android.net.Network
import android.net.Uri
import com.campus.autologin.data.AppConfig
import com.campus.autologin.data.LogStore
import com.campus.autologin.data.SecureCredentialStore
import com.campus.autologin.data.WidgetBadgeStyle
import com.campus.autologin.widget.CampusWidgetProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
        detailMessage = "校园网认证成功，已通知系统刷新联网状态。"
    )

    data object AlreadyOnline : LoginResult(
        shortStatus = "已在线",
        detailMessage = "当前 Wi-Fi 已正常连通互联网，无需重复认证。"
    )

    data object MissingCredentials : LoginResult(
        shortStatus = "未配置",
        detailMessage = "请先填写并保存校园网账号和密码。"
    )

    data object NoWifi : LoginResult(
        shortStatus = "未连 Wi-Fi",
        detailMessage = "未检测到已连接的物理 Wi-Fi，请点击下方按钮打开 Wi-Fi 设置连接校园网。"
    )

    data class UntrustedPortal(val host: String) : LoginResult(
        shortStatus = "安全拦截",
        detailMessage = "检测到非白名单认证网关 ($host)，疑似非校园网热点，已拒绝发送账号密码。"
    )

    data class PortalNotReadyBadDhcp(val localIp: String) : LoginResult(
        shortStatus = "租约异常",
        detailMessage = "认证网关不可达且当前 IP ($localIp) 疑似路由器临时租约，请点击「开关 / 重连 Wi-Fi」刷新租约后重试。"
    )

    data class PortalNotReady(val host: String, val port: Int) : LoginResult(
        shortStatus = "网关未就绪",
        detailMessage = "已连续重试仍无法连接认证网关 $host:$port，请确认已连入校园网 Wi-Fi。"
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
    val gateway: String?,
    val dnsServers: List<String>,
    val isVpnActive: Boolean,
    val isValidatedBySystem: Boolean,
    val isOnline: Boolean,
    val detectedPortalHost: String?,
    val pillText: String,
    val bottomText: String,
    val speedSummary: String
)

/**
 * 校园网 / ChinaNet Portal 网页认证核心引擎 v2.0（由原 Windows login.ps1 完整移植并深度强化）。
 * - 进程级互斥锁防止磁贴/小组件/主界面并发重复认证
 * - 纯 IP TCP+HTTP 探测 + 302 与 HTML/JS/Meta Refresh 全形态跳转抓包
 * - 动态识别自定义白名单正则与网关地址
 * - 自动从网关跳转中提取并缓存真实 MAC / wlanacname / nasip
 * - 常见网关报错中文智能翻译 + 多厂商 204 系统状态同步
 */
class CampusLoginEngine(context: Context) {

    private val appContext = context.applicationContext
    private val wifiResolver = WifiNetworkResolver(appContext)
    private val logStore = LogStore(appContext)
    private val credentialStore = SecureCredentialStore(appContext)

    suspend fun inspectNetwork(config: AppConfig = credentialStore.loadConfig()): NetworkStatus =
        withContext(Dispatchers.IO) {
            val wifi = wifiResolver.findActiveWifi()
            if (wifi == null) {
                return@withContext NetworkStatus(
                    hasWifi = false,
                    localIp = null,
                    gateway = null,
                    dnsServers = emptyList(),
                    isVpnActive = wifiResolver.isVpnActive(),
                    isValidatedBySystem = false,
                    isOnline = false,
                    detectedPortalHost = null,
                    pillText = "去连接",
                    bottomText = "点击打开或刷新",
                    speedSummary = "--"
                )
            }
            val allowedRegex = compileAllowedRegex(config.allowedPortalRegex)
            val online = testOnline(wifi.network, config, allowedRegex)
            val portalHost = if (!online) {
                discoverPortalRedirectUrl(wifi.network, config, allowedRegex)?.let {
                    runCatching { Uri.parse(it).host }.getOrNull()
                }
            } else {
                null
            }
            val traffic = if (online) {
                wifiResolver.measureTrafficAndLatency(wifi.network, wifi.linkSpeedMbps)
            } else {
                null
            }
            NetworkStatus(
                hasWifi = true,
                localIp = wifi.ipv4,
                gateway = wifi.gateway,
                dnsServers = wifi.dnsServers,
                isVpnActive = wifi.isVpnActive,
                isValidatedBySystem = wifi.isValidatedBySystem,
                isOnline = online,
                detectedPortalHost = portalHost,
                pillText = traffic?.pillText ?: "点此联网",
                bottomText = traffic?.bottomText ?: wifiResolver.formatMaskedIpHint(wifi.ipv4),
                speedSummary = traffic?.summaryText ?: "--"
            )
        }

    /**
     * 一键全链路网络体检（不发送账号密码，安全排查每一环状态）。
     */
    suspend fun runDiagnostics(config: AppConfig): List<String> = withContext(Dispatchers.IO) {
        val lines = mutableListOf<String>()
        logStore.append("[体检] ===== 开始网络全链路诊断 =====")

        val wifi = wifiResolver.findActiveWifi()
        if (wifi == null) {
            val msg = "1. 物理 Wi-Fi：未连接（请先连入校园网 Wi-Fi）"
            lines.add(msg)
            logStore.append("[体检] $msg")
            return@withContext lines
        }

        val gwText = wifi.gateway ?: "--"
        val dnsText = wifi.dnsServers.take(2).joinToString(", ").ifEmpty { "--" }
        val vpnText = if (wifi.isVpnActive) "开启中（已强制物理直连旁路）" else "未开启"
        lines.add("1. 物理 Wi-Fi：IP=${wifi.ipv4}，网关=$gwText，DNS=$dnsText")
        lines.add("2. 代理/VPN 状态：$vpnText")
        lines.forEach { logStore.append("[体检] $it") }

        val allowedRegex = compileAllowedRegex(config.allowedPortalRegex)
        val tcpOk = testTcpPort(wifi.network, "223.5.5.5", 443, 900) ||
            testTcpPort(wifi.network, "119.29.29.29", 443, 900)
        val online = if (tcpOk) testOnline(wifi.network, config, allowedRegex) else false
        val step3 = when {
            online -> "3. 外网连通性：正常通畅（无需认证）"
            tcpOk -> "3. 外网连通性：TCP 443 可通，但 HTTP 被门禁拦截（待认证）"
            else -> "3. 外网连通性：未放行（TCP 443 不可达）"
        }
        lines.add(step3)
        logStore.append("[体检] $step3")

        val redirectUrl = discoverPortalRedirectUrl(wifi.network, config, allowedRegex)
        var targetHost = config.defaultPortalHost
        var targetPort = config.defaultPortalPort
        val step4 = if (!redirectUrl.isNullOrBlank()) {
            val uri = Uri.parse(redirectUrl)
            targetHost = uri.host.orEmpty().ifEmpty { config.defaultPortalHost }
            targetPort = if (uri.port > 0) uri.port else if (uri.scheme == "https") 443 else 80
            val trusted = allowedRegex.matches(targetHost)
            val mac = uri.getQueryParameter("usermac") ?: "--"
            "4. 门禁重定向：已捕获 $targetHost:$targetPort，白名单校验=${if (trusted) "通过" else "拦截"}，MAC=$mac"
        } else {
            val cachedMac = config.fallbackMac.ifBlank { "未缓存" }
            "4. 门禁重定向：未捕获跳转，将使用兜底网关 $targetHost:$targetPort（缓存 MAC=$cachedMac）"
        }
        lines.add(step4)
        logStore.append("[体检] $step4")

        val portalReachable = testTcpPort(wifi.network, targetHost, targetPort, 1500)
        val step5 = if (portalReachable) {
            "5. 认证端口探测：$targetHost:$targetPort 物理可达"
        } else if (wifi.ipv4.startsWith("192.168.")) {
            "5. 认证端口探测：$targetHost:$targetPort 不可达，且 IP=${wifi.ipv4} 疑似临时假租约，建议开关 Wi-Fi 重连"
        } else {
            "5. 认证端口探测：$targetHost:$targetPort 不可达（请检查是否确认为校园网 Wi-Fi）"
        }
        lines.add(step5)
        logStore.append("[体检] $step5")
        logStore.append("[体检] ===== 诊断结束 =====")

        lines
    }

    suspend fun login(
        config: AppConfig,
        sourceTag: String = "App",
        maxAttempts: Int = DEFAULT_MAX_ATTEMPTS
    ): LoginResult = withContext(Dispatchers.IO) {
        authMutex.withLock {
            val startMs = System.currentTimeMillis()
            val result = performLoginLocked(config, sourceTag, maxAttempts)
            val costMs = System.currentTimeMillis() - startMs

            val isOk = result is LoginResult.Success || result is LoginResult.AlreadyOnline
            val wifi = wifiResolver.findActiveWifi(timeoutMs = 200L)
            if (isOk && wifi != null) {
                val traffic = wifiResolver.measureTrafficAndLatency(wifi.network, wifi.linkSpeedMbps)
                credentialStore.updateLastResult(
                    statusLabel = "已连接",
                    isConnected = true,
                    pillText = traffic.pillText,
                    badgeStyle = WidgetBadgeStyle.OK,
                    bottomText = traffic.bottomText
                )
                logStore.append("[$sourceTag] 本次耗时 ${costMs}ms (${traffic.summaryText})。")
            } else if (result is LoginResult.NoWifi || wifi == null) {
                credentialStore.updateLastResult(
                    statusLabel = "未连Wi-Fi",
                    isConnected = false,
                    pillText = "去连接",
                    badgeStyle = WidgetBadgeStyle.NEUTRAL,
                    bottomText = "点击打开或刷新"
                )
            } else {
                credentialStore.updateLastResult(
                    statusLabel = "未连接",
                    isConnected = false,
                    pillText = "点此联网",
                    badgeStyle = WidgetBadgeStyle.WARN,
                    bottomText = wifiResolver.formatMaskedIpHint(wifi.ipv4)
                )
            }
            CampusWidgetProvider.refreshAllWidgets(appContext)
            result
        }
    }

    private suspend fun performLoginLocked(
        config: AppConfig,
        sourceTag: String,
        maxAttempts: Int
    ): LoginResult {
        if (!config.hasCredentials) {
            logStore.append("[$sourceTag] 未配置账号或密码，已取消认证。")
            return LoginResult.MissingCredentials
        }

        val wifi = wifiResolver.findActiveWifi()
        if (wifi == null) {
            logStore.append("[$sourceTag] 未检测到有效物理 Wi-Fi 连接。")
            return LoginResult.NoWifi
        }

        val allowedRegex = compileAllowedRegex(config.allowedPortalRegex)
        val vpnHint = if (wifi.isVpnActive) " [已旁路VPN]" else ""
        logStore.append("[$sourceTag] 开始检测 Wi-Fi (${wifi.ipv4})$vpnHint 联网状态...")

        if (testOnline(wifi.network, config, allowedRegex)) {
            refreshAndroidConnectivity(wifi.network)
            logStore.append("[$sourceTag] 当前 Wi-Fi 已正常在线，已同步系统状态。")
            return LoginResult.AlreadyOnline
        }

        var lastResult: LoginResult = LoginResult.PortalNotReady(
            config.defaultPortalHost,
            config.defaultPortalPort
        )

        val attempts = maxAttempts.coerceIn(1, 5)
        for (attempt in 1..attempts) {
            // 每次重试读取最新配置，确保如果前一步刚缓存了 MAC/网关可立刻复用
            val latestConfig = if (attempt == 1) config else credentialStore.loadConfig().copy(
                username = config.username,
                password = config.password,
                allowedPortalRegex = config.allowedPortalRegex
            )
            lastResult = executeSingleAttempt(
                wifi = wifi,
                config = latestConfig,
                allowedRegex = allowedRegex,
                sourceTag = sourceTag,
                attempt = attempt,
                totalAttempts = attempts
            )

            val shouldRetry = lastResult is LoginResult.PortalNotReady ||
                lastResult is LoginResult.PortalNotReadyBadDhcp ||
                lastResult is LoginResult.Error

            if (!shouldRetry || attempt >= attempts) {
                break
            }

            logStore.append("[$sourceTag] 第 $attempt/$attempts 次暂未就绪，1.5 秒后自动重试...")
            delay(RETRY_DELAY_MS)
        }

        return lastResult
    }

    private fun executeSingleAttempt(
        wifi: WifiNetworkInfo,
        config: AppConfig,
        allowedRegex: Regex,
        sourceTag: String,
        attempt: Int,
        totalAttempts: Int
    ): LoginResult {
        var portalScheme = "http"
        var portalHost = config.defaultPortalHost
        var portalPort = config.defaultPortalPort

        val capturedRedirect = discoverPortalRedirectUrl(wifi.network, config, allowedRegex)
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
                logStore.append("[$sourceTag] 未捕获重定向，使用缓存参数直连 $portalHost:$portalPort。")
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
                "同时在线设备数已满，请先下线一台旧设备后再试（网关提示：$raw）"

            lower.contains("password") || lower.contains("passwd") || lower.contains("auth fail") ||
                lower.contains("invalid") || raw.contains("密码") || raw.contains("认证失败") ->
                "账号或密码有误，请核对后重新保存（网关提示：$raw）"

            lower.contains("arrear") || lower.contains("balance") || lower.contains("fee") ||
                raw.contains("欠费") || raw.contains("余额") || raw.contains("停机") ->
                "校园网账号可能欠费或停机，请检查宽带状态（网关提示：$raw）"

            lower.contains("mac") ->
                "网关校验 MAC 未通过，请断开重连 Wi-Fi 或在高级设置核对备用 MAC（网关提示：$raw）"

            lower.contains("time") || raw.contains("时段") || raw.contains("禁网") ->
                "当前可能处于校园网断网时段（网关提示：$raw）"

            else -> "认证失败：$raw"
        }
    }

    private fun compileAllowedRegex(pattern: String): Regex {
        return try {
            Regex(pattern)
        } catch (_: Exception) {
            Regex(AppConfig.DEFAULT_ALLOWED_PORTAL_REGEX)
        }
    }

    private fun openWifiHttpConnection(
        network: Network,
        urlStr: String,
        method: String,
        timeoutMs: Int
    ): HttpURLConnection {
        return (network.openConnection(URL(urlStr), Proxy.NO_PROXY) as HttpURLConnection).apply {
            requestMethod = method
            instanceFollowRedirects = false
            useCaches = false
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
            )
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

    private fun testOnline(
        network: Network,
        config: AppConfig,
        allowedRegex: Regex
    ): Boolean {
        val tcpOk = testTcpPort(network, "223.5.5.5", 443, 800) ||
            testTcpPort(network, "119.29.29.29", 443, 800)
        if (!tcpOk) {
            return false
        }

        for (probeUrl in ONLINE_HTTP_PROBES) {
            var conn: HttpURLConnection? = null
            try {
                conn = openWifiHttpConnection(network, probeUrl, "GET", 1000)
                val code = conn.responseCode
                val loc = conn.getHeaderField("Location")
                if (isPortalRedirect(loc, config, allowedRegex)) {
                    return false
                }
                if (code in 200..299) {
                    val snippet = readSnippet(conn, 2048)
                    if (extractRedirectFromHtml(snippet, config, allowedRegex) != null) {
                        return false
                    }
                }
                return true
            } catch (_: Exception) {
            } finally {
                conn?.disconnect()
            }
        }
        return false
    }

    private fun discoverPortalRedirectUrl(
        network: Network,
        config: AppConfig,
        allowedRegex: Regex
    ): String? {
        for (probeUrl in PORTAL_DISCOVERY_PROBES) {
            val loc = probeRedirectOnce(network, probeUrl, 900, config, allowedRegex)
            if (loc != null) return loc
        }
        for (probeUrl in PORTAL_FALLBACK_PROBES) {
            val loc = probeRedirectOnce(network, probeUrl, 1000, config, allowedRegex)
            if (loc != null) return loc
        }
        return null
    }

    private fun probeRedirectOnce(
        network: Network,
        probeUrl: String,
        timeoutMs: Int,
        config: AppConfig,
        allowedRegex: Regex
    ): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = openWifiHttpConnection(network, probeUrl, "GET", timeoutMs)
            val code = conn.responseCode
            val loc = conn.getHeaderField("Location")
            if (isPortalRedirect(loc, config, allowedRegex)) {
                return loc
            }
            if (code in 200..399) {
                val html = readSnippet(conn, 8192)
                extractRedirectFromHtml(html, config, allowedRegex)
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun readSnippet(conn: HttpURLConnection, maxChars: Int): String {
        return try {
            val stream = conn.inputStream ?: return ""
            BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { reader ->
                val buf = CharArray(maxChars)
                val count = reader.read(buf)
                if (count > 0) String(buf, 0, count) else ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    private fun extractRedirectFromHtml(
        html: String,
        config: AppConfig,
        allowedRegex: Regex
    ): String? {
        if (html.isBlank()) return null
        val candidates = sequence {
            META_REFRESH_REGEX.findAll(html).forEach { m ->
                yield(m.groupValues[1].trim())
            }
            JS_REDIRECT_REGEX.findAll(html).forEach { m ->
                yield(m.groupValues[1].trim())
            }
            ANY_HTTP_URL_REGEX.findAll(html).forEach { m ->
                yield(m.value.trim())
            }
        }
        return candidates.firstOrNull { url ->
            isPortalRedirect(url, config, allowedRegex)
        }
    }

    private fun isPortalRedirect(
        location: String?,
        config: AppConfig,
        allowedRegex: Regex
    ): Boolean {
        if (location.isNullOrBlank()) return false
        if (location.contains("219.148.210.33") ||
            location.contains(config.defaultPortalHost) ||
            location.contains(":9090") ||
            location.contains(":${config.defaultPortalPort}") ||
            location.contains("/web") ||
            location.contains("wlanacname")
        ) {
            return true
        }
        val host = runCatching { Uri.parse(location).host }.getOrNull().orEmpty()
        return host.isNotEmpty() && allowedRegex.matches(host)
    }

    private fun sendDirectPost(
        network: Network,
        urlStr: String,
        postBody: String,
        cookieHeader: String
    ): String {
        val bytes = postBody.toByteArray(StandardCharsets.UTF_8)
        val conn = openWifiHttpConnection(network, urlStr, "POST", 4000).apply {
            doOutput = true
            doInput = true
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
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
                conn = openWifiHttpConnection(network, probeUrl, "GET", 1000)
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
        private val authMutex = Mutex()
        private const val DEFAULT_MAX_ATTEMPTS = 3
        private const val RETRY_DELAY_MS = 1500L
        private const val FALLBACK_MAC = "00:00:00:00:00:00"
        private val ERROR_REGEX = Regex(""""error"\s*:\s*"([^"]+)"""")
        private val META_REFRESH_REGEX = Regex(
            """http-equiv\s*=\s*["']?refresh["']?[^>]*content\s*=\s*["'][^"']*url\s*=\s*([^"'\s>]+)""",
            RegexOption.IGNORE_CASE
        )
        private val JS_REDIRECT_REGEX = Regex(
            """(?:location(?:\.href)?\s*=|location\.replace\()\s*["'](https?://[^"']+)["']""",
            RegexOption.IGNORE_CASE
        )
        private val ANY_HTTP_URL_REGEX = Regex("""https?://[^\s"'<>]+""")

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
            "http://connectivitycheck.gstatic.com/generate_204",
            "http://wifi.vivo.com.cn/generate_204",
            "http://connectivitycheck.platform.hicloud.com/generate_204"
        )
    }
}
