package com.campus.autologin.core

import android.content.Context
import android.net.Network
import android.net.Uri
import com.campus.autologin.data.AppConfig
import com.campus.autologin.data.AuthStrategyMode
import com.campus.autologin.data.ConnectionStatsStore
import com.campus.autologin.data.LogStore
import com.campus.autologin.data.SecureCredentialStore
import com.campus.autologin.data.WidgetBadgeStyle
import com.campus.autologin.widget.CampusWidgetProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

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
        detailMessage = "未检测到已连接的物理 Wi-Fi，请打开 Wi-Fi 连接校园网。"
    )

    data class UntrustedWifi(val ssid: String) : LoginResult(
        shortStatus = "未受信网络",
        detailMessage = "当前 Wi-Fi ${ssid.ifBlank { "（名称不可读）" }} 不在受信校园网名单中，已停止自动认证。"
    )

    data class UntrustedPortal(val host: String) : LoginResult(
        shortStatus = "安全拦截",
        detailMessage = "检测到非白名单认证网关 ($host)，疑似非校园网热点，已拒绝发送账号密码。"
    )

    data class PortalNotReadyBadDhcp(val localIp: String) : LoginResult(
        shortStatus = "租约异常",
        detailMessage = "网关不可达且当前 IP ($localIp) 疑似路由器临时租约，请开关 Wi-Fi 重连后重试。"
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
    val speedText: String,
    val latencyText: String,
    val summaryText: String,
    val radioText: String = ""
)

private data class LoginRequestKey(
    val config: AppConfig,
    val maxAttempts: Int
)

/**
 * 校园网 / ChinaNet Portal 网页认证核心引擎 v2.3：
 * - 并发 TCP 443 探测 + 并发门禁跳转抓包 + 并发 204 刷新，整体提速约 3 倍
 * - 复用采样窗口计算实时上下行网速与外网延迟，无多余卡顿
 * - 支持 HTTP 302 与 200 HTML Meta/JS 跳转、Referer 头兼容及模糊回包二次探活兜底
 */
class CampusLoginEngine(context: Context) {

    private val appContext = context.applicationContext
    private val wifiResolver = WifiNetworkResolver(appContext)
    private val logStore = LogStore(appContext)
    private val credentialStore = SecureCredentialStore(appContext)
    private val statsStore = ConnectionStatsStore(appContext)

    suspend fun inspectNetwork(config: AppConfig = credentialStore.loadConfig()): NetworkStatus =
        withContext(Dispatchers.IO) {
            val startSample = wifiResolver.beginTrafficSample()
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
                    speedText = "点击打开Wi-Fi",
                    latencyText = "--",
                    summaryText = "--"
                )
            }
            val allowedRegex = compileAllowedRegex(config.allowedPortalRegex)
            val latencyMs = testOnlineLatency(wifi.network, config, allowedRegex)
            val online = latencyMs > 0
            val portalHost = if (!online) {
                discoverPortalRedirectUrl(wifi.network, config, allowedRegex, wifi.gateway)?.let {
                    runCatching { Uri.parse(it).host }.getOrNull()
                }
            } else {
                null
            }

            if (online) {
                val traffic = wifiResolver.finishTrafficAndLatency(
                    network = wifi.network,
                    linkSpeedMbps = wifi.linkSpeedMbps,
                    startSample = startSample,
                    knownLatencyMs = latencyMs
                )
                NetworkStatus(
                    hasWifi = true,
                    localIp = wifi.ipv4,
                    gateway = wifi.gateway,
                    dnsServers = wifi.dnsServers,
                    isVpnActive = wifi.isVpnActive,
                    isValidatedBySystem = wifi.isValidatedBySystem,
                    isOnline = true,
                    detectedPortalHost = null,
                    pillText = traffic.pillText,
                    speedText = traffic.speedText,
                    latencyText = traffic.latencyText,
                    summaryText = traffic.summaryText,
                    radioText = "${wifi.radioMetrics.bandAndStandardText} · ${wifi.radioMetrics.signalSummaryText}"
                )
            } else {
                NetworkStatus(
                    hasWifi = true,
                    localIp = wifi.ipv4,
                    gateway = wifi.gateway,
                    dnsServers = wifi.dnsServers,
                    isVpnActive = wifi.isVpnActive,
                    isValidatedBySystem = wifi.isValidatedBySystem,
                    isOnline = false,
                    detectedPortalHost = portalHost,
                    pillText = "点此联网",
                    speedText = wifiResolver.formatMaskedIp(wifi.ipv4),
                    latencyText = "未放行",
                    summaryText = "--",
                    radioText = "${wifi.radioMetrics.bandAndStandardText} · ${wifi.radioMetrics.signalSummaryText}"
                )
            }
        }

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
        val speedText = if (wifi.linkSpeedMbps > 0) "${wifi.linkSpeedMbps}M" else "--"
        val vpnText = if (wifi.isVpnActive) "开启中（已强制物理直连旁路）" else "未开启"
        lines.add("1. 物理 Wi-Fi：IP=${wifi.ipv4}，速率=$speedText，网关=$gwText，DNS=$dnsText")
        lines.add("   无线链路：${wifi.radioMetrics.bandAndStandardText}，${wifi.radioMetrics.signalSummaryText}")
        lines.add("2. 代理/VPN 状态：$vpnText")
        lines.forEach { logStore.append("[体检] $it") }

        val allowedRegex = compileAllowedRegex(config.allowedPortalRegex)
        val tcpRtt = probeTcp443Parallel(wifi.network)
        // TCP 只当加速用：443 被掐但网页正常时，也要靠正文可核对的探针给出结论。
        val latencyMs = testOnlineLatency(wifi.network, config, allowedRegex, tcpRtt)
        val step3 = when {
            latencyMs > 0 -> "3. 外网连通性：正常通畅（TCP 延迟 ${latencyMs}ms，无需认证）"
            tcpRtt > 0 -> "3. 外网连通性：TCP 443 可通，但 HTTP 被门禁拦截（待认证）"
            else -> "3. 外网连通性：未放行（TCP 443 不可达）"
        }
        lines.add(step3)
        logStore.append("[体检] $step3")

        val redirectUrl = discoverPortalRedirectUrl(wifi.network, config, allowedRegex, wifi.gateway)
        var targetHost = config.defaultPortalHost
        var targetPort = config.defaultPortalPort
        val step4 = if (!redirectUrl.isNullOrBlank()) {
            val uri = Uri.parse(redirectUrl)
            targetHost = uri.host.orEmpty().ifEmpty { config.defaultPortalHost }
            targetPort = if (uri.port > 0) uri.port else if (uri.scheme == "https") 443 else 80
            val trusted = allowedRegex.matches(targetHost)
            val mac = uri.getQueryParameter("usermac") ?: "--"
            "4. 门禁重定向：已捕获 $targetHost:$targetPort，白名单=${if (trusted) "通过" else "拦截"}，MAC=$mac"
        } else {
            val cachedMac = config.fallbackMac.ifBlank { "未缓存" }
            val gwHint = wifi.gateway?.takeIf { it.isNotBlank() } ?: "无"
            "4. 门禁重定向：未捕获跳转，将使用兜底网关 $targetHost:$targetPort（本地网关=$gwHint，缓存 MAC=$cachedMac）"
        }
        lines.add(step4)
        logStore.append("[体检] $step4")

        val portalReachable = testTcpPort(wifi.network, targetHost, targetPort, 1500)
        val step5 = if (portalReachable) {
            "5. 认证端口探测：$targetHost:$targetPort 物理可达"
        } else if (wifi.ipv4.startsWith("192.168.")) {
            "5. 认证端口探测：$targetHost:$targetPort 不可达，且 IP=${wifi.ipv4} 疑似临时假租约，建议开关 Wi-Fi 重连"
        } else {
            "5. 认证端口探测：$targetHost:$targetPort 不可达（请确认已连入校园网 Wi-Fi）"
        }
        lines.add(step5)
        logStore.append("[体检] $step5")
        val pref = statsStore.orderedMethods(wifi.ssid).first()
        val step6 = "6. 认证策略：${config.strategyMode.shortTitle}（当前 Wi-Fi 学习优选：方法${pref.stepIndex}·${pref.shortTitle}）"
        lines.add(step6)
        logStore.append("[体检] $step6")
        logStore.append("[体检] ===== 诊断结束 =====")

        lines
    }

    suspend fun login(
        config: AppConfig,
        sourceTag: String = "App",
        maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
        autoMode: Boolean = false
    ): LoginResult = withContext(Dispatchers.IO) {
        val requestKey = LoginRequestKey(config, maxAttempts)
        val (sharedResult, isOwner) = loginRequestMutex.withLock {
            activeLogins[requestKey]?.takeIf { !it.isCompleted }?.let { it to false } ?: run {
                val deferred = CompletableDeferred<LoginResult>()
                activeLogins[requestKey] = deferred
                deferred to true
            }
        }

        if (!isOwner) {
            logStore.append("[$sourceTag] 相同认证正在执行，本次请求已合并，不再重复发包。")
            return@withContext sharedResult.await()
        }

        sLoginInFlight = true
        try {
            val result = authMutex.withLock {
            val startSample = wifiResolver.beginTrafficSample()
            val (result, measuredLatencyMs) = runBoundedLogin(config, sourceTag, maxAttempts, autoMode)
            val costMs = System.currentTimeMillis() - startSample.timestampMs

            val isOk = result is LoginResult.Success || result is LoginResult.AlreadyOnline
            if (result !is LoginResult.AlreadyOnline &&
                result !is LoginResult.NoWifi &&
                result !is LoginResult.MissingCredentials &&
                result !is LoginResult.UntrustedWifi
            ) {
                statsStore.recordLoginResult(success = isOk, costMs = costMs)
            }
            val wifi = wifiResolver.findActiveWifi(timeoutMs = 150L)
            if (isOk && wifi != null) {
                val traffic = wifiResolver.finishTrafficAndLatency(
                    network = wifi.network,
                    linkSpeedMbps = wifi.linkSpeedMbps,
                    startSample = startSample,
                    knownLatencyMs = measuredLatencyMs
                )
                credentialStore.updateLastResult(
                    statusLabel = "已连接",
                    isConnected = true,
                    pillText = traffic.pillText,
                    badgeStyle = WidgetBadgeStyle.OK,
                    speedText = traffic.speedText,
                    latencyText = traffic.latencyText
                )
                logStore.append("[$sourceTag] 本次耗时 ${costMs}ms (${traffic.summaryText})。")
            } else if (result is LoginResult.NoWifi || wifi == null) {
                credentialStore.updateLastResult(
                    statusLabel = "未连Wi-Fi",
                    isConnected = false,
                    pillText = "去连接",
                    badgeStyle = WidgetBadgeStyle.NEUTRAL,
                    speedText = "点击打开Wi-Fi",
                    latencyText = "--"
                )
            } else {
                credentialStore.updateLastResult(
                    statusLabel = "待认证",
                    isConnected = false,
                    pillText = "点此联网",
                    badgeStyle = WidgetBadgeStyle.WARN,
                    speedText = wifiResolver.formatMaskedIp(wifi.ipv4),
                    latencyText = "未放行"
                )
            }
            CampusWidgetProvider.refreshAllWidgets(appContext)
            result
            }
            sharedResult.complete(result)
            result
        } catch (error: Throwable) {
            // 认证链路上任何意外异常都不再向上抛：调用方（守护服务、磁贴、快捷接管、小组件）
            // 都跑在各自的协程里，一旦抛出去就会直接崩进程。
            val fallback = LoginResult.Error(error.message ?: error.javaClass.simpleName)
            runCatching { logStore.append("[$sourceTag] 【异常】${error.javaClass.simpleName}: ${error.message}") }
            runCatching { sharedResult.complete(fallback) }
            if (error is kotlinx.coroutines.CancellationException) throw error
            fallback
        } finally {
            sLoginInFlight = false
            loginRequestMutex.withLock {
                if (activeLogins[requestKey] === sharedResult) {
                    activeLogins.remove(requestKey)
                }
            }
        }
    }

    /**
     * 给整轮认证一个硬预算：网络抖动时单个方法可能长时间挂住，
     * 旧版会让所有后续请求一直“合并”在当前任务上，看起来就是点了没反应。
     */
    private suspend fun runBoundedLogin(
        config: AppConfig,
        sourceTag: String,
        maxAttempts: Int,
        autoMode: Boolean
    ): Pair<LoginResult, Int> {
        return try {
            withTimeout(LOGIN_TOTAL_BUDGET_MS) {
                var outcome = performLoginLocked(config, sourceTag, maxAttempts, autoMode)
                var healRound = 0
                var renewRejected = false
                // 对应电脑端脚本的“链路自愈”，两类未就绪分开处理：
                // · 192.168.x 是光猫临时租约，只能靠重新协商 DHCP 救，节奏要快、重连要早；
                // · 校园租约但网关无响应，多半是门禁刚重启，节奏放缓、以等待为主。
                while (true) {
                    if (!isNotReady(outcome.first)) break
                    val badLease = outcome.first is LoginResult.PortalNotReadyBadDhcp
                    val limit = when {
                        badLease -> SELF_HEAL_MAX_ROUNDS_BAD_LEASE
                        autoMode -> SELF_HEAL_MAX_ROUNDS
                        else -> SELF_HEAL_MAX_ROUNDS_MANUAL
                    }
                    if (healRound >= limit) break
                    healRound++
                    val interval = if (badLease) SELF_HEAL_INTERVAL_BAD_LEASE_MS else SELF_HEAL_INTERVAL_MS
                    val renewEvery = if (badLease) SELF_HEAL_RENEW_EVERY_BAD_LEASE else SELF_HEAL_RENEW_EVERY
                    CampusWidgetProvider.showConnectingState(
                        appContext,
                        statusText = if (badLease) "等新租约" else "等网就绪",
                        pillText = "自愈 $healRound/$limit",
                        detailText = if (badLease) "临时租约，正在重新协商地址..." else "网关未响应，正在重新核验..."
                    )
                    delay(interval)
                    val currentIp = wifiResolver.findActiveWifi(150L)?.ipv4 ?: "--"
                    logStore.append(
                        "[$sourceTag] 【链路自愈】第 $healRound/$limit 次（${if (badLease) "临时租约" else "网关未响应"}）：当前 IP=$currentIp。"
                    )
                    if (healRound % renewEvery == 0) {
                        renewRejected = !requestWifiRenew(appContext, sourceTag)
                    }
                    // 自愈轮只走最快的一条策略，避免对同一个未就绪网关反复发四种包。
                    outcome = performLoginLocked(config, sourceTag, maxAttempts = 1, autoMode = autoMode)
                    if (outcome.first is LoginResult.Failed && isFatalFailure(outcome.first.detailMessage)) break
                }
                if (isNotReady(outcome.first) && renewRejected) {
                    logStore.append("[$sourceTag] 【链路自愈】系统拒绝了主动重连，需要手动开关一次 Wi-Fi 才能拿到新租约。")
                }
                outcome
            }
        } catch (_: TimeoutCancellationException) {
            val seconds = LOGIN_TOTAL_BUDGET_MS / 1000
            logStore.append("[$sourceTag] 本轮认证超过 ${seconds}s 仍未完成，已中止并释放排队请求。")
            LoginResult.Failed("本轮认证超过 ${seconds}s 未完成，已自动中止；网络稳定后会自动重试。") to -1
        }
    }

    private fun isNotReady(result: LoginResult): Boolean =
        result is LoginResult.PortalNotReadyBadDhcp || result is LoginResult.PortalNotReady

    /** Android 不能像电脑那样 ipconfig /release /renew，只能请求系统重新协商一次当前 Wi-Fi。 */
    private fun requestWifiRenew(context: Context, sourceTag: String): Boolean {
        try {
            val wm = context.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
            if (wm == null) {
                logStore.append("[$sourceTag] 【链路自愈】系统未提供 Wi-Fi 服务，跳过重连请求。")
                return false
            }
            @Suppress("DEPRECATION")
            val ok = wm.reconnect()
            logStore.append(
                if (ok) "[$sourceTag] 【链路自愈】已请求系统重新协商租约（对应电脑端的 renew DHCP）。"
                else "[$sourceTag] 【链路自愈】系统拒绝了重连请求（Android 10 起限制应用主动重连），继续等待。"
            )
            return ok
        } catch (e: Exception) {
            logStore.append("[$sourceTag] 【链路自愈】重连请求失败：${e.message ?: e.javaClass.simpleName}")
            return false
        }
    }

    private suspend fun performLoginLocked(
        config: AppConfig,
        sourceTag: String,
        maxAttempts: Int,
        autoMode: Boolean
    ): Pair<LoginResult, Int> {
        if (!config.hasCredentials) {
            logStore.append("[$sourceTag] 未配置账号或密码，已取消认证。")
            return LoginResult.MissingCredentials to -1
        }

        val wifi = wifiResolver.findActiveWifi()
        if (wifi == null) {
            logStore.append("[$sourceTag] 未检测到有效物理 Wi-Fi 连接。")
            return LoginResult.NoWifi to -1
        }
        val allowedRegex = compileAllowedRegex(config.allowedPortalRegex)
        val hasTrustedFilter = autoMode && config.trustedSsids.isNotEmpty()
        val ssidExplicitlyUntrusted = hasTrustedFilter &&
            wifi.ssid.isNotBlank() &&
            config.trustedSsids.none { it.equals(wifi.ssid, ignoreCase = true) }
        if (ssidExplicitlyUntrusted) {
            logStore.append("[安全][$sourceTag] 当前 SSID ${wifi.ssid} 不在受信名单，已阻止自动认证。")
            return LoginResult.UntrustedWifi(wifi.ssid) to -1
        }
        val needPortalWhitelistFallback = hasTrustedFilter && wifi.ssid.isBlank()

        val vpnHint = if (wifi.isVpnActive) " [已旁路VPN]" else ""
        logStore.append("[$sourceTag] 开始检测 Wi-Fi (${wifi.ipv4})$vpnHint 联网状态...")

        val preCheck = fastPreCheckOrCapture(wifi.network, config, allowedRegex, wifi.gateway)
        if (preCheck is FastPreCheck.Online) {
            refreshAndroidConnectivity(wifi.network)
            logStore.append("[$sourceTag] 当前 Wi-Fi 已正常在线（${preCheck.latencyMs}ms），已同步系统状态。")
            return LoginResult.AlreadyOnline to preCheck.latencyMs
        }
        val prefetchedRedirect = (preCheck as? FastPreCheck.Captive)?.redirectUrl
        if (needPortalWhitelistFallback) {
            val redirectHost = prefetchedRedirect?.let { runCatching { Uri.parse(it).host }.getOrNull() }.orEmpty()
            val gatewayHost = wifi.gateway?.trim().orEmpty()
            val portalLikeRedirect = looksLikePortalUrl(prefetchedRedirect)
            val trustedGateway = redirectHost.isNotEmpty() && (
                allowedRegex.matches(redirectHost) ||
                    (isLanOrCgnatHost(redirectHost) && portalLikeRedirect) ||
                    (gatewayHost.isNotEmpty() && redirectHost == gatewayHost && portalLikeRedirect)
                )
            if (!trustedGateway) {
                logStore.append("[安全][$sourceTag] 后台无法读取 SSID 且未命中校园网网关，已阻止自动认证。")
                return LoginResult.UntrustedWifi("") to -1
            }
            logStore.append("[安全][$sourceTag] 后台无法读取 SSID，已通过白名单网关 $redirectHost 验真放行。")
        }

        // 自动模式下，未捕获门禁且默认网关不可达通常表示 DHCP/路由仍在收敛。
        // 此时直接等待下一次网络事件，避免四种策略对同一未就绪网关连续发包。
        if (autoMode && prefetchedRedirect == null) {
            // 先看本地网关是否有门户端口（换校区后写死的公网网关常常整段不可达，
            // 若只按默认网关判断，就会一直卡在“网关未就绪”而不去试真正的本地门户）。
            val gatewayHost = wifi.gateway?.trim()?.takeIf { it.isNotEmpty() }
            // 192.168.x 多为光猫/路由器刚下发的临时租约，此时“网关端口开着”不代表那是校园门户，
            // 仍按租约未就绪等待，避免对光猫连发四种认证。
            val campusLease = !wifi.ipv4.startsWith("192.168.")
            val gatewayPortalReachable = campusLease && gatewayHost != null && listOf(80, 9090, 8080).any {
                testTcpPort(wifi.network, gatewayHost, it, 700)
            }
            val defaultPortalReachable = gatewayPortalReachable ||
                testTcpPort(wifi.network, config.defaultPortalHost, config.defaultPortalPort, 900)
            if (!defaultPortalReachable) {
                val latestIp = wifiResolver.refreshIpv4(wifi.network) ?: wifi.ipv4
                val result = if (latestIp.startsWith("192.168.")) {
                    LoginResult.PortalNotReadyBadDhcp(latestIp)
                } else {
                    LoginResult.PortalNotReady(config.defaultPortalHost, config.defaultPortalPort)
                }
                logStore.append(
                    "[$sourceTag] ${result.shortStatus}，默认网关与本地网关 ${gatewayHost ?: "无"} 均无认证端口，等待网络收敛；本轮不切换策略、不重复认证。"
                )
                return result to -1
            }
        }

        var lastResult: LoginResult = LoginResult.PortalNotReady(
            config.defaultPortalHost,
            config.defaultPortalPort
        )
        var finalLatency = -1

        // AUTO 按当前 SSID 的历史成功率与成功耗时排序；无记录时回退到默认顺序。
        val methods: List<AuthStrategyMode> = if (config.strategyMode == AuthStrategyMode.AUTO) {
            statsStore.orderedMethods(wifi.ssid)
        } else {
            listOf(config.strategyMode)
        }
        val rounds = when {
            autoMode -> 1
            methods.size > 1 -> 2
            else -> maxAttempts.coerceIn(1, 5)
        }
        val startMs = System.currentTimeMillis()
        var total = 0
        var winningMethod: AuthStrategyMode? = null

        outer@ for (round in 1..rounds) {
            for (method in methods) {
                // 浮点/网络抖动可能让单个方法长时间挂住，超过预算不再启动新方法。
                if (System.currentTimeMillis() - startMs > METHOD_SWITCH_BUDGET_MS && total > 0) {
                    logStore.append("[$sourceTag] 已用 ${System.currentTimeMillis() - startMs}ms，停止启动新方法，先交还本轮结果。")
                    break@outer
                }
                total++
                val latestConfig = if (total == 1) config else credentialStore.loadConfig().copy(
                    username = config.username,
                    password = config.password,
                    allowedPortalRegex = config.allowedPortalRegex,
                    strategyMode = config.strategyMode
                )
                val currentWifi = wifiResolver.refreshIpv4(wifi.network)?.let { ip ->
                    if (ip != wifi.ipv4) wifi.copy(ipv4 = ip) else wifi
                } ?: wifi
                if (total > 1) {
                    CampusWidgetProvider.showConnectingState(
                        appContext,
                        statusText = "切换中...",
                        pillText = method.shortTitle,
                        detailText = "自动换方法${method.stepIndex}连接..."
                    )
                }
                logStore.append("[$sourceTag] 尝试方法${method.stepIndex}「${method.shortTitle}」(第${round}轮)...")
                val methodStartMs = System.currentTimeMillis()
                statsStore.recordMethodAttempt(wifi.ssid, method)
                val attemptOutcome = executeSingleAttempt(
                    wifi = currentWifi,
                    config = latestConfig,
                    allowedRegex = allowedRegex,
                    sourceTag = sourceTag,
                    attempt = total,
                    totalAttempts = rounds * methods.size,
                    method = method,
                    prefetchedRedirect = if (total == 1) prefetchedRedirect else null
                )
                lastResult = attemptOutcome.first
                finalLatency = attemptOutcome.second

                if (lastResult is LoginResult.Success) {
                    val methodCostMs = System.currentTimeMillis() - methodStartMs
                    statsStore.recordMethodSuccess(wifi.ssid, method, methodCostMs)
                    credentialStore.recordWinningMethod(method, System.currentTimeMillis() - startMs)
                    winningMethod = method
                    break@outer
                }
                if (lastResult is LoginResult.UntrustedPortal) break@outer

                // 失败后先探活：有些网关已放行但回包异常（或提示"用户已在线"）
                val probeLatency = testOnlineLatency(currentWifi.network, latestConfig, allowedRegex)
                if (probeLatency > 0) {
                    finalLatency = probeLatency
                    refreshAndroidConnectivity(currentWifi.network)
                    statsStore.recordMethodSuccess(
                        wifi.ssid,
                        method,
                        System.currentTimeMillis() - methodStartMs
                    )
                    credentialStore.recordWinningMethod(method, System.currentTimeMillis() - startMs)
                    logStore.append("[$sourceTag] 【成功】探活确认已放行（方法${method.stepIndex}）。")
                    lastResult = LoginResult.Success
                    winningMethod = method
                    break@outer
                }
                // 账号密码错/欠费/设备数满：换方法无意义，立即停止
                if (lastResult is LoginResult.Failed && isFatalFailure(lastResult.detailMessage)) break@outer
                // 自动守护模式：网关完全不可达且未捕获门禁，大概率不是校园网，不再白白消耗
                if (autoMode && total == 1 && prefetchedRedirect == null &&
                    (lastResult is LoginResult.PortalNotReady || lastResult is LoginResult.PortalNotReadyBadDhcp)
                ) break@outer

                logStore.append("[$sourceTag] 方法${method.stepIndex}未成功：${lastResult.shortStatus}，自动切换下一方法...")
                delay(if (lastResult is LoginResult.PortalNotReady || lastResult is LoginResult.PortalNotReadyBadDhcp) RETRY_DELAY_MS else 300L)
            }
        }

        // 认证成功后立即返回（零阻塞），并在后台 1.8 秒后异步复核防闪断自动补登
        val winner = winningMethod
        if (lastResult is LoginResult.Success && winner != null) {
            schedulePostLoginWatchdog(wifi, config, allowedRegex, winner, sourceTag)
        }

        return lastResult to finalLatency
    }

    /** 这些原因换方法、换轮次都无解，继续发包只会把网关的防刷触发出来。 */
    private fun isFatalFailure(msg: String): Boolean {
        val keywords = listOf(
            "密码", "欠费", "停机", "余额",
            "终端数", "设备数", "在线数", "同时在线",
            "拒绝", "Rejected", "校验 MAC", "MAC 未通过"
        )
        return keywords.any { msg.contains(it, ignoreCase = true) }
    }

    private suspend fun executeSingleAttempt(
        wifi: WifiNetworkInfo,
        config: AppConfig,
        allowedRegex: Regex,
        sourceTag: String,
        attempt: Int,
        totalAttempts: Int,
        method: AuthStrategyMode = AuthStrategyMode.FAST_DIRECT,
        prefetchedRedirect: String? = null
    ): Pair<LoginResult, Int> {
        if (method == AuthStrategyMode.BOUND_RECONSTRUCT) {
            return wifiResolver.withProcessBoundToWifi(wifi.network) {
                executeSingleAttemptInner(wifi, config, allowedRegex, sourceTag, attempt, totalAttempts, method, prefetchedRedirect)
            }
        }
        return executeSingleAttemptInner(wifi, config, allowedRegex, sourceTag, attempt, totalAttempts, method, prefetchedRedirect)
    }

    /** 一条连通性探针：要么期望 204 空响应，要么期望正文里出现固定文案。 */
    private data class OnlineProbe(
        val url: String,
        val expectEmpty204: Boolean = false,
        val expectedBody: String? = null
    )

    private sealed interface FastPreCheck {
        data class Online(val latencyMs: Int) : FastPreCheck
        data class Captive(val redirectUrl: String?) : FastPreCheck
    }

    /**
     * 极速并发预检：同时赛跑「外网探活」与「门禁重定向抓取」。
     * - 若已在线：约 30~60ms 立即返回 Online；
     * - 若未认证被门禁拦截：局域网 AC 约 15~40ms 返回 302 跳转，立即取消 TCP 443 超时等待并直接带着 redirectUrl 进入认证！
     */
    private suspend fun fastPreCheckOrCapture(
        network: Network,
        config: AppConfig,
        allowedRegex: Regex,
        gatewayHost: String? = null
    ): FastPreCheck {
        val outcome = CompletableDeferred<FastPreCheck>()
        val redirectJob = probeScope.launch {
            val captured = runCatching {
                discoverPortalRedirectUrl(network, config, allowedRegex, gatewayHost)
            }.getOrNull()
            if (!captured.isNullOrBlank()) {
                outcome.complete(FastPreCheck.Captive(captured))
            }
        }
        val onlineJob = probeScope.launch {
            val rtt = runCatching {
                testOnlineLatency(network, config, allowedRegex)
            }.getOrDefault(-1)
            if (rtt > 0) {
                outcome.complete(FastPreCheck.Online(rtt))
            } else {
                redirectJob.join()
                outcome.complete(FastPreCheck.Captive(null))
            }
        }
        return try {
            outcome.await()
        } finally {
            redirectJob.cancel()
            onlineJob.cancel()
        }
    }

    private fun schedulePostLoginWatchdog(
        wifi: WifiNetworkInfo,
        config: AppConfig,
        allowedRegex: Regex,
        winner: AuthStrategyMode,
        sourceTag: String
    ) {
        probeScope.launch {
            delay(1800L)
            if (authMutex.isLocked) return@launch
            val verify = runCatching { testOnlineLatency(wifi.network, config, allowedRegex) }.getOrDefault(-1)
            if (verify > 0) return@launch

            val activeWifi = wifiResolver.findActiveWifi(timeoutMs = 200L) ?: return@launch
            if (activeWifi.network != wifi.network) return@launch

            authMutex.withLock {
                val doubleCheck = testOnlineLatency(activeWifi.network, config, allowedRegex)
                if (doubleCheck > 0) return@withLock
                logStore.append("[$sourceTag] 后台复核发现网关闪断，自动无感补登（方法${winner.stepIndex}）...")
                val latestCfg = credentialStore.loadConfig().copy(
                    username = config.username,
                    password = config.password,
                    allowedPortalRegex = config.allowedPortalRegex
                )
                executeSingleAttempt(
                    wifi = activeWifi,
                    config = latestCfg,
                    allowedRegex = allowedRegex,
                    sourceTag = "$sourceTag-补登",
                    attempt = 1,
                    totalAttempts = 1,
                    method = winner
                )
                val again = testOnlineLatency(activeWifi.network, latestCfg, allowedRegex)
                if (again > 0) {
                    refreshAndroidConnectivity(activeWifi.network)
                    val pill = if (activeWifi.linkSpeedMbps > 0) "${activeWifi.linkSpeedMbps}M" else "在线"
                    credentialStore.updateLastResult(
                        statusLabel = "已连接",
                        isConnected = true,
                        pillText = pill,
                        badgeStyle = WidgetBadgeStyle.OK,
                        speedText = credentialStore.loadLastResult().speedText,
                        latencyText = "${again}ms"
                    )
                    CampusWidgetProvider.refreshAllWidgets(appContext)
                    logStore.append("[$sourceTag] 自动补登成功（${again}ms），连接已稳固。")
                }
            }
        }
    }

    private suspend fun executeSingleAttemptInner(
        wifi: WifiNetworkInfo,
        config: AppConfig,
        allowedRegex: Regex,
        sourceTag: String,
        attempt: Int,
        totalAttempts: Int,
        method: AuthStrategyMode,
        prefetchedRedirect: String? = null
    ): Pair<LoginResult, Int> {
        var portalScheme = "http"
        var portalHost = config.defaultPortalHost
        var portalPort = config.defaultPortalPort

        val capturedRedirect = prefetchedRedirect
            ?: discoverPortalRedirectUrl(wifi.network, config, allowedRegex, wifi.gateway)
        val redirectUrl = if (!capturedRedirect.isNullOrBlank()) {
            val uri = Uri.parse(capturedRedirect)
            val scheme = uri.scheme?.lowercase().orEmpty()
            val host = uri.host.orEmpty()
            val lanGatewayHost = wifi.gateway?.trim().orEmpty()
            // 公网域名必须命中白名单；本地网关与内网/CGNAT 门户按物理网段放行。
            // 内网地址不再无条件信任：必须是带门户特征的地址，
            // 否则宿舍里任意一台 192.168.x 设备搭个假首页就能骗到账号密码。
            val portalLikeUrl = looksLikePortalUrl(capturedRedirect)
            val trustedPortal = allowedRegex.matches(host) ||
                (isLanOrCgnatHost(host) && portalLikeUrl) ||
                (lanGatewayHost.isNotEmpty() && host == lanGatewayHost && portalLikeUrl)
            if (scheme !in setOf("http", "https") || !trustedPortal) {
                logStore.append("[$sourceTag] 【安全拦截】非白名单网关：$host")
                return LoginResult.UntrustedPortal(host.ifEmpty { capturedRedirect }) to -1
            }
            portalScheme = scheme
            portalHost = host
            portalPort = if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80

            val discoveredMac = uri.getQueryParameter("usermac")
            val discoveredAc = uri.getQueryParameter("wlanacname")
            val discoveredNas = uri.getQueryParameter("nasip")
            if (portalLikeUrl || allowedRegex.matches(host)) {
                credentialStore.cacheDiscoveredPortalParams(
                    userMac = discoveredMac,
                    wlanAcName = discoveredAc,
                    nasIp = discoveredNas,
                    portalHost = portalHost,
                    portalPort = portalPort
                )
            }

            if (attempt == 1) {
                val macHint = discoveredMac?.let { " (已缓存 MAC: $it)" }.orEmpty()
                logStore.append("[$sourceTag] 已捕获认证网关：$portalScheme://$portalHost:$portalPort$macHint")
            }
            capturedRedirect
        } else {
            // 没有抓到跳转时，优先把本地网关当作门户：换校区/换网段后写死的公网网关往往整段不可达。
            val gatewayPortal = wifi.gateway?.trim()?.takeIf { it.isNotEmpty() }
            var gatewaySwitched = false
            // 光猫/路由器临时租约下不要把网关当成校园门户，否则只会对着光猫反复失败。
            if (gatewayPortal != null && gatewayPortal != portalHost && !wifi.ipv4.startsWith("192.168.")) {
                val gwPort = listOf(80, 9090, 8080).firstOrNull {
                    testTcpPort(wifi.network, gatewayPortal, it, 800)
                }
                // 端口开着不等于那是门户：先看一眼首页是不是登录页，
                // 否则会把账号密码 POST 到路由器/光猫的管理页面上。
                val gwLooksLikePortal = if (gwPort == null) false else runCatching {
                    val probe = openWifiHttpConnection(wifi.network, "http://$gatewayPortal:$gwPort/", "GET", 1000)
                    val body = readSnippet(probe, 4096)
                    probe.disconnect()
                    looksLikePortalPage(body)
                }.getOrDefault(false)
                if (gwPort != null && gwLooksLikePortal) {
                    portalHost = gatewayPortal
                    portalPort = gwPort
                    gatewaySwitched = true
                    if (attempt == 1) {
                        logStore.append("[$sourceTag] 未捕获跳转，改用本地网关门户 $portalHost:$portalPort。")
                    }
                } else if (gwPort != null && attempt == 1) {
                    logStore.append("[$sourceTag] 本地网关 $gatewayPortal:$gwPort 开着但不是登录页，仍按默认门户 $portalHost:$portalPort 提交。")
                }
            }
            if (!gatewaySwitched && attempt == 1) {
                logStore.append("[$sourceTag] 未捕获重定向，使用缓存参数直连 $portalHost:$portalPort（本地网关=${gatewayPortal ?: "无"}）。")
            }

            val acName = config.cachedWlanAcName.ifBlank { AppConfig.DEFAULT_WLAN_AC_NAME }
            val nasIp = config.cachedNasIp.ifBlank { AppConfig.DEFAULT_NAS_IP }
            val macStr = config.fallbackMac.trim()
            if (attempt == 1 && macStr.isEmpty()) {
                logStore.append(
                    "[$sourceTag] 本机 MAC 未缓存（可能是系统随机 MAC），本次不带 usermac 提交；" +
                        "若网关要求 MAC 绑定，请断开重连 Wi-Fi 触发一次门户跳转以学习真实 MAC。"
                )
            }
            buildString {
                append("http://").append(portalHost).append(':').append(portalPort)
                append("/?wlanacname=").append(acName)
                append("&nasip=").append(nasIp)
                append("&userip=").append(wifi.ipv4)
                if (macStr.isNotEmpty()) append("&usermac=").append(macStr)
                append("&url=http://www.msftconnecttest.com/redirect")
            }
        }

        if (method == AuthStrategyMode.BOUND_RECONSTRUCT && !testTcpPort(wifi.network, portalHost, portalPort, 1200)) {
            // 备选端口：部分网关同时监听 80/8080
            listOf(80, 8080, 9090).firstOrNull { it != portalPort && testTcpPort(wifi.network, portalHost, it, 800) }?.let {
                logStore.append("[$sourceTag] 主端口不通，切换备选端口 $it")
                portalPort = it
            }
        }

        val prewarmCookies = if (method == AuthStrategyMode.SESSION_PREWARM) {
            val cookies = prewarmPortalSession(wifi.network, redirectUrl, allowedRegex)
            // 先把这个 MAC 上的旧会话清掉再登录：反复开关 Wi-Fi 后最容易残留旧会话，
            // 表现就是“怎么点都失败”，而浏览器里手动点一次却能用。
            clearStalePortalSession(wifi.network, redirectUrl, cookies, allowedRegex, sourceTag)
            cookies
        } else {
            ""
        }

        if (method != AuthStrategyMode.FAST_DIRECT && !testTcpPort(wifi.network, portalHost, portalPort, timeoutMs = 1200)) {
            return if (wifi.ipv4.startsWith("192.168.")) {
                if (attempt == totalAttempts) {
                    logStore.append("[$sourceTag] 网关不可达且 IP=${wifi.ipv4} 疑似临时租约。")
                }
                LoginResult.PortalNotReadyBadDhcp(wifi.ipv4) to -1
            } else {
                if (attempt == totalAttempts) {
                    logStore.append("[$sourceTag] 认证网关 $portalHost:$portalPort 暂不可达。")
                }
                LoginResult.PortalNotReady(portalHost, portalPort) to -1
            }
        }

        val postUrl = "$portalScheme://$portalHost:$portalPort/web/connect"
        val isJson = method == AuthStrategyMode.COMPAT_JSON
        val postBody = if (isJson) {
            org.json.JSONObject().apply {
                put("web-auth-user", config.username)
                put("web-auth-password", config.password)
                put("remember-credentials", true)
                put("redirect-url", redirectUrl)
            }.toString()
        } else buildString {
            append("web-auth-user=").append(encodeForm(config.username))
            append("&web-auth-password=").append(encodeForm(config.password))
            append("&remember-credentials=true")
            append("&redirect-url=").append(encodeForm(redirectUrl))
        }
        val safeRedirect = redirectUrl.replace("\r", "").replace("\n", "")
        val cookieHeader = if (prewarmCookies.isNotBlank()) {
            "$prewarmCookies; redirect-url=$safeRedirect"
        } else {
            "redirect-url=$safeRedirect"
        }

        return try {
            val responseText = sendDirectPost(
                network = wifi.network,
                urlStr = postUrl,
                postBody = postBody,
                cookieHeader = cookieHeader,
                refererUrl = redirectUrl,
                method = method
            )
            when {
                isSuccessResponse(responseText) -> {
                    refreshAndroidConnectivity(wifi.network)
                    val latency = probeTcp443Parallel(wifi.network)
                    logStore.append("[$sourceTag] 【成功】校园网认证成功！")
                    LoginResult.Success to latency
                }

                else -> {
                    val errorMatch = ERROR_REGEX.find(responseText)
                    if (errorMatch == null) {
                        // 某些网关可能返回非标准成功页，二次探活确认是否实际已放行
                        val verifyLatency = testOnlineLatency(wifi.network, config, allowedRegex)
                        if (verifyLatency > 0) {
                            refreshAndroidConnectivity(wifi.network)
                            logStore.append("[$sourceTag] 【成功】校园网认证成功（二次探活确认放行）！")
                            return LoginResult.Success to verifyLatency
                        }
                    }
                    val descMatch = ERROR_DESC_REGEX.find(responseText)?.groupValues?.getOrNull(1)
                        ?.takeIf { it.isNotBlank() }
                    val codeValue = errorMatch?.groupValues?.getOrNull(1)
                    val rawReason = listOfNotNull(
                        descMatch,
                        codeValue?.let { "error=$it" }
                    ).joinToString(" | ").ifBlank {
                        responseText.trim().take(120).ifEmpty { "服务器返回空响应" }
                    }
                    var friendly = translateGatewayError(rawReason)
                    if (needsHardwareMacHint(friendly) && looksLikeRandomMac(config.fallbackMac)) {
                        friendly += "（本机是随机 MAC，建议把 WLAN 隐私改成「使用设备 MAC」后再试）"
                    }
                    logStore.append("[$sourceTag] 【失败】$friendly")
                    LoginResult.Failed(friendly) to -1
                }
            }
        } catch (e: java.net.NoRouteToHostException) {
            if (wifi.ipv4.startsWith("192.168.")) {
                LoginResult.PortalNotReadyBadDhcp(wifi.ipv4) to -1
            } else {
                LoginResult.PortalNotReady(portalHost, portalPort) to -1
            }
        } catch (e: java.net.ConnectException) {
            if (wifi.ipv4.startsWith("192.168.")) {
                LoginResult.PortalNotReadyBadDhcp(wifi.ipv4) to -1
            } else {
                LoginResult.PortalNotReady(portalHost, portalPort) to -1
            }
        } catch (e: java.net.SocketTimeoutException) {
            if (wifi.ipv4.startsWith("192.168.")) {
                LoginResult.PortalNotReadyBadDhcp(wifi.ipv4) to -1
            } else {
                LoginResult.PortalNotReady(portalHost, portalPort) to -1
            }
        } catch (e: java.net.SocketException) {
            if (wifi.ipv4.startsWith("192.168.")) {
                LoginResult.PortalNotReadyBadDhcp(wifi.ipv4) to -1
            } else {
                LoginResult.PortalNotReady(portalHost, portalPort) to -1
            }
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            if (attempt == totalAttempts) {
                logStore.append("[$sourceTag] 【异常】$msg")
            }
            LoginResult.Error(msg) to -1
        }
    }

    private fun looksLikePortalUrl(url: String?): Boolean = Companion.looksLikePortalUrl(url)

    private fun looksLikePortalPage(body: String): Boolean = Companion.looksLikePortalPage(body)

    private fun needsHardwareMacHint(message: String): Boolean =
        message.contains("MAC") || message.contains("终端") || message.contains("拒绝")

    private fun looksLikeRandomMac(mac: String): Boolean = Companion.looksLikeRandomMac(mac)

    private fun isSuccessResponse(responseText: String): Boolean {
        return responseText.contains("\"session\"") ||
            responseText.contains("\"context\"") ||
            responseText.contains("session-context") ||
            responseText.contains("\"success\":true") ||
            responseText.contains("\"success\": true")
    }

    private fun translateGatewayError(raw: String): String = Companion.translateGatewayError(raw)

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
            setRequestProperty("Connection", "close")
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

    private suspend fun probeTcp443Parallel(network: Network): Int {
        return firstNonNullParallel(listOf("223.5.5.5", "119.29.29.29")) { host ->
            val start = System.currentTimeMillis()
            if (testTcpPort(network, host, 443, 800)) {
                (System.currentTimeMillis() - start).toInt().coerceAtLeast(1)
            } else {
                null
            }
        } ?: -1
    }

    private suspend fun testOnlineLatency(
        network: Network,
        config: AppConfig,
        allowedRegex: Regex,
        knownTcpRtt: Int = -1
    ): Int {
        // 以前这两步是串联的：TCP 443 打不通就直接判“没网”，连正文可核对的 HTTP 探针都不跑。
        // 但有些校园网/运营商把到公共 DNS 的 443 直接掐掉（防 DoH），网页却完全正常，
        // 结果就是 App 一直以为自己没网、反复认证。现在 TCP 只用来“加速”，不再是否决条件。
        val tcpRtt = if (knownTcpRtt > 0) knownTcpRtt else probeTcp443Parallel(network)
        val httpStartMs = System.currentTimeMillis()

        val httpOk = firstNonNullParallel(ONLINE_HTTP_PROBES) { probe ->
            var conn: HttpURLConnection? = null
            try {
                conn = openWifiHttpConnection(network, probe.url, "GET", 1200)
                val code = conn.responseCode
                val loc = conn.getHeaderField("Location")
                if (isPortalRedirect(loc, config, allowedRegex)) {
                    return@firstNonNullParallel null
                }
                val body = if (code in 200..299) readSnippet(conn, 4096) else ""
                if (code in 200..299) {
                    if (extractRedirectFromHtml(body, config, allowedRegex) != null) {
                        return@firstNonNullParallel null
                    }
                    // 有些门禁直接回 200 + 登录页，且表单 action 是相对路径，
                    // 上面的“绝对链接”扫描会漏判成“已在线”，这里补一层正文特征。
                    if (looksLikePortalPage(body)) {
                        return@firstNonNullParallel null
                    }
                }
                // 只有内容能对上的探针才算“已放行”：门禁把 http 全劫持时，
                // 回一个 200 空白页/拦截页不再被当成在线（浏览器说没网、App 说正常的根因）。
                when {
                    probe.expectEmpty204 -> if (code == 204 || (code == 200 && body.isBlank())) true else null
                    probe.expectedBody != null ->
                        if (code in 200..299 && body.contains(probe.expectedBody, ignoreCase = true)) true else null
                    else -> if (code in 200..299) true else null
                }
            } catch (_: Exception) {
                null
            } finally {
                conn?.disconnect()
            }
        } ?: false

        if (!httpOk) return -1
        if (tcpRtt > 0) return tcpRtt
        return (System.currentTimeMillis() - httpStartMs).toInt().coerceIn(1, 1500)
    }

    private suspend fun discoverPortalRedirectUrl(
        network: Network,
        config: AppConfig,
        allowedRegex: Regex,
        gatewayHost: String? = null
    ): String? {
        val gw = gatewayHost?.trim()?.takeIf { it.isNotEmpty() }
        if (gw != null) {
            // 本地网关优先：换校区/换网段时认证门户通常就在默认网关上，
            // 不依赖任何写死的公网 IP，也不必先等公网探针超时。
            val gatewayProbes = listOf(
                "http://$gw/",
                "http://$gw:9090/",
                "http://$gw:8080/"
            )
            firstNonNullParallel(gatewayProbes) { probeUrl ->
                // 网关根路径只认真正的 302 跳转，避免把路由器首页里的普通链接当成门户。
                probeRedirectOnce(network, probeUrl, 900, config, allowedRegex, gw, allowHtmlScan = false)
            }?.let { return it }
        }

        firstNonNullParallel(PORTAL_DISCOVERY_PROBES) { probeUrl ->
            probeRedirectOnce(network, probeUrl, 900, config, allowedRegex, gw)
        }?.let { return it }

        return firstNonNullParallel(PORTAL_FALLBACK_PROBES) { probeUrl ->
            probeRedirectOnce(network, probeUrl, 1000, config, allowedRegex, gw)
        }
    }

    /**
     * 并发赛跑：任一探针拿到结果立即返回，不再等待其余仍在超时中的阻塞连接（旧版会被最慢探针拖慢）。
     */
    private suspend fun <T, R> firstNonNullParallel(
        items: List<T>,
        block: suspend (T) -> R?
    ): R? {
        if (items.isEmpty()) return null
        val winner = CompletableDeferred<R?>()
        val remaining = AtomicInteger(items.size)
        val jobs = items.map { item ->
            probeScope.launch {
                val res = runCatching { block(item) }.getOrNull()
                if (res != null) {
                    winner.complete(res)
                } else if (remaining.decrementAndGet() == 0) {
                    winner.complete(null)
                }
            }
        }
        return try {
            winner.await()
        } finally {
            jobs.forEach { it.cancel() }
        }
    }

    private fun probeRedirectOnce(
        network: Network,
        probeUrl: String,
        timeoutMs: Int,
        config: AppConfig,
        allowedRegex: Regex,
        gatewayHost: String? = null,
        allowHtmlScan: Boolean = true
    ): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = openWifiHttpConnection(network, probeUrl, "GET", timeoutMs)
            val code = conn.responseCode
            val loc = conn.getHeaderField("Location")
            if (isPortalRedirect(loc, config, allowedRegex, gatewayHost)) {
                return loc
            }
            if (allowHtmlScan && code in 200..399) {
                val html = readSnippet(conn, 8192)
                extractRedirectFromHtml(html, config, allowedRegex, gatewayHost)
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
                // 一次 read(buf) 只保证“至少一个字符”，分块传输时经常只拿到几十字节，
                // 后面真正的登录表单/跳转链接就扫不到，会误判成“已在线”。
                val buf = CharArray(maxChars)
                var total = 0
                while (total < maxChars) {
                    val read = reader.read(buf, total, maxChars - total)
                    if (read <= 0) break
                    total += read
                }
                if (total > 0) String(buf, 0, total) else ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    private fun extractRedirectFromHtml(
        html: String,
        config: AppConfig,
        allowedRegex: Regex,
        gatewayHost: String? = null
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
            isPortalRedirect(url, config, allowedRegex, gatewayHost)
        }
    }

    private fun isPortalRedirect(
        location: String?,
        config: AppConfig,
        allowedRegex: Regex,
        gatewayHost: String? = null
    ): Boolean {
        if (location.isNullOrBlank()) return false
        if (location.contains(config.defaultPortalHost) ||
            location.contains(":9090") ||
            location.contains(":${config.defaultPortalPort}") ||
            location.contains("/web") ||
            location.contains("wlanacname")
        ) {
            return true
        }
        val host = runCatching { Uri.parse(location).host }.getOrNull().orEmpty()
        if (host.isEmpty()) return false
        // 公网域名仍必须命中白名单，防止被伪造门户钓鱼。
        if (allowedRegex.matches(host)) return true
        // 本地网关与内网/CGNAT 地址是校园/运营商门户的正常落点，
        // 不能因为不在写死的白名单里就把真实门户丢掉（旧版会因此一直连不上）。
        return isLanOrCgnatHost(host) || (gatewayHost != null && host == gatewayHost.trim())
    }

    /** 判断是否为内网或运营商级 NAT 地址（校园网常见 10.x / 172.16-31.x / 192.168.x / 100.64-127.x）。 */
    private fun isLanOrCgnatHost(host: String): Boolean {
        val parts = host.split(".")
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        return when {
            a == 10 -> true
            a == 127 -> true
            a == 192 && b == 168 -> true
            a == 172 && b in 16..31 -> true
            a == 100 && b in 64..127 -> true
            a == 169 && b == 254 -> true
            else -> false
        }
    }

    private fun sendDirectPost(
        network: Network,
        urlStr: String,
        postBody: String,
        cookieHeader: String,
        refererUrl: String,
        method: AuthStrategyMode = AuthStrategyMode.FAST_DIRECT
    ): String {
        val bytes = postBody.toByteArray(StandardCharsets.UTF_8)
        val conn = openWifiHttpConnection(network, urlStr, "POST", 5000).apply {
            doOutput = true
            doInput = true
            if (method == AuthStrategyMode.COMPAT_JSON) {
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            } else {
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            }
            if (method != AuthStrategyMode.FAST_DIRECT) {
                setRequestProperty("X-Requested-With", "XMLHttpRequest")
                setRequestProperty("Accept", "application/json, text/javascript, */*; q=0.01")
                runCatching { Uri.parse(refererUrl) }.getOrNull()?.let { u ->
                    if (!u.host.isNullOrBlank()) setRequestProperty("Origin", "${u.scheme}://${u.host}${if (u.port > 0) ":" + u.port else ""}")
                }
            }
            if (method == AuthStrategyMode.SESSION_PREWARM) {
                setRequestProperty("User-Agent", DESKTOP_UA)
            }
            setRequestProperty("Cookie", cookieHeader)
            setRequestProperty("Referer", refererUrl)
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

    /** 方法二：先 GET 认证页（跟随最多 3 跳且逐跳校验白名单正则）并收集服务端 Set-Cookie 会话凭据 */
    /** 在门户首页找下线链接并调用一次，清掉同一 MAC 上残留的旧会话。 */
    private fun clearStalePortalSession(
        network: Network,
        startUrl: String,
        cookies: String,
        allowedRegex: Regex,
        sourceTag: String
    ) {
        var page: HttpURLConnection? = null
        try {
            page = openWifiHttpConnection(network, startUrl, "GET", 1300)
            page.setRequestProperty("User-Agent", DESKTOP_UA)
            page.setRequestProperty("Cookie", cookies.ifBlank { "redirect-url=$startUrl" })
            val html = readSnippet(page, 8192)
            page.disconnect()
            page = null
            if (html.isBlank()) return
            val logoutUrl = LOGOUT_URL_REGEX.findAll(html)
                .map { it.value }
                .firstOrNull { url ->
                    val host = runCatching { Uri.parse(url).host }.getOrNull().orEmpty()
                    host.isNotEmpty() && (allowedRegex.matches(host) || isLanOrCgnatHost(host))
                } ?: return
            val conn = openWifiHttpConnection(network, logoutUrl, "GET", 1300)
            try {
                conn.setRequestProperty("Cookie", cookies)
                val code = conn.responseCode
                logStore.append("[$sourceTag] 已请求门户清理同 MAC 旧会话（logout HTTP $code）。")
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
        } finally {
            runCatching { page?.disconnect() }
        }
    }

    private fun prewarmPortalSession(network: Network, startUrl: String, allowedRegex: Regex): String {
        var url = startUrl
        val cookieMap = linkedMapOf<String, String>()
        repeat(3) {
            var conn: HttpURLConnection? = null
            try {
                conn = openWifiHttpConnection(network, url, "GET", 1300)
                conn.setRequestProperty("User-Agent", DESKTOP_UA)
                val reqCookies = (cookieMap.entries.map { "${it.key}=${it.value}" } + "redirect-url=$startUrl")
                    .joinToString("; ")
                conn.setRequestProperty("Cookie", reqCookies)
                val code = conn.responseCode
                conn.headerFields?.forEach { (headerKey, values) ->
                    if (headerKey != null && headerKey.equals("Set-Cookie", ignoreCase = true)) {
                        values?.forEach { rawCookie ->
                            val pair = rawCookie.substringBefore(';').trim()
                            val eq = pair.indexOf('=')
                            if (eq > 0) {
                                cookieMap[pair.substring(0, eq).trim()] = pair.substring(eq + 1).trim()
                            }
                        }
                    }
                }
                val loc = conn.getHeaderField("Location")
                if (code in 300..399 && !loc.isNullOrBlank()) {
                    val nextUrl = URL(URL(url), loc).toString()
                    val nextUri = Uri.parse(nextUrl)
                    val nextHost = nextUri.host.orEmpty()
                    val nextScheme = nextUri.scheme?.lowercase().orEmpty()
                    val nextTrusted = allowedRegex.matches(nextHost) ||
                        (isLanOrCgnatHost(nextHost) && looksLikePortalUrl(nextUrl))
                    if (nextScheme !in setOf("http", "https") || !nextTrusted) {
                        return cookieMap.entries.joinToString("; ") { "${it.key}=${it.value}" }
                    }
                    url = nextUrl
                } else {
                    readSnippet(conn, 2048)
                    return cookieMap.entries.joinToString("; ") { "${it.key}=${it.value}" }
                }
            } catch (_: Exception) {
                return cookieMap.entries.joinToString("; ") { "${it.key}=${it.value}" }
            } finally {
                conn?.disconnect()
            }
        }
        return cookieMap.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    /** 通知系统重新验证网络（消除「无法访问互联网」与门禁通知），204 探针后台异步发送，不阻塞认证流程 */
    private fun refreshAndroidConnectivity(network: Network) {
        wifiResolver.reportConnectivityRestored(network)
        CONNECTIVITY_REFRESH_PROBES.forEach { probeUrl ->
            probeScope.launch {
                var conn: HttpURLConnection? = null
                try {
                    conn = openWifiHttpConnection(network, probeUrl, "GET", 1500)
                    conn.responseCode
                } catch (_: Exception) {
                } finally {
                    conn?.disconnect()
                }
            }
        }
    }

    private fun encodeForm(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")

    companion object {
        private val authMutex = Mutex()
        private val loginRequestMutex = Mutex()
        private val activeLogins = mutableMapOf<LoginRequestKey, CompletableDeferred<LoginResult>>()
        private val probeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /**
         * 是否正有一轮认证在跑。界面/小组件据此避免在认证途中把状态刷回“待认证”，
         * 也避免认证中再叠一轮自动认证。
         */
        @Volatile
        private var sLoginInFlight = false

        val isLoginInFlight: Boolean
            get() = sLoginInFlight

        /** 门户地址一般自带 AC/NAS/MAC 参数或 /web 路径。 */
        internal fun looksLikePortalUrl(url: String?): Boolean {
            if (url.isNullOrBlank()) return false
            val lower = url.lowercase()
            return lower.contains("wlanacname") || lower.contains("usermac") ||
                lower.contains("wlanuserip") || lower.contains("/web") || lower.contains("nasip")
        }

        /** 正文里出现这些字段，说明这是门禁登录页而不是真正的联网成功。 */
        internal fun looksLikePortalPage(body: String): Boolean {
            if (body.isBlank()) return false
            val lower = body.lowercase()
            val markers = listOf("web-auth-user", "web-auth-password", "wlanacname", "usermac", "wlanuserip")
            if (markers.any { lower.contains(it) }) return true
            return lower.contains("<form") && (lower.contains("password") || lower.contains("登录"))
        }

        /** 按 IEEE 802 本地管理位（首字节 bit1 = 1）识别全部 Android 随机 MAC。 */
        internal fun looksLikeRandomMac(mac: String): Boolean {
            val value = mac.trim().lowercase()
            if (value.isEmpty() || value.startsWith("00:00:00")) return true
            val firstOctet = value.substringBefore(':').substringBefore('-')
                .takeIf { it.length == 2 }
                ?.toIntOrNull(16) ?: return false
            return (firstOctet and 0x02) != 0
        }

        internal fun translateGatewayError(raw: String): String {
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

                lower.contains("reject") || raw.contains("109026004") || raw.contains("109020233") ||
                    lower.contains("already online") || lower.contains("user online") || raw.contains("已在线") ->
                    "网关拒绝了本次认证：同账号可能已在电脑或旧设备上线，终端数也有上限。先在旧设备下线再试（网关提示：$raw）"

                lower.contains("mac") ->
                    "网关校验 MAC 未通过，请断开重连 Wi-Fi 或在高级设置核对备用 MAC（网关提示：$raw）"

                lower.contains("time") || raw.contains("时段") || raw.contains("禁网") ->
                    "当前可能处于校园网断网时段（网关提示：$raw）"

                else -> "认证失败：$raw"
            }
        }
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        private const val DEFAULT_MAX_ATTEMPTS = 3
        private const val RETRY_DELAY_MS = 1200L
        private const val LOGIN_TOTAL_BUDGET_MS = 60_000L
        private const val METHOD_SWITCH_BUDGET_MS = 30_000L
        private const val SELF_HEAL_MAX_ROUNDS = 8
        private const val SELF_HEAL_MAX_ROUNDS_MANUAL = 3
        private const val SELF_HEAL_MAX_ROUNDS_BAD_LEASE = 10
        private const val SELF_HEAL_INTERVAL_BAD_LEASE_MS = 1_500L
        private const val SELF_HEAL_RENEW_EVERY_BAD_LEASE = 2
        private const val SELF_HEAL_INTERVAL_MS = 2_500L
        private const val SELF_HEAL_RENEW_EVERY = 3
        private const val POST_LOGIN_VERIFY_DELAY_MS = 800L
        private val ERROR_REGEX = Regex(""""error"\s*:\s*"([^"]+)"""")
        private val ERROR_DESC_REGEX = Regex(""""error_description"\s*:\s*"([^"]*)"""")
        private val LOGOUT_URL_REGEX = Regex("""https?://[^\s"'<>]*(?:logout|Logout|LOGOUT|disconnect|下线)[^\s"'<>]*""")
        private val META_REFRESH_REGEX = Regex(
            """http-equiv\s*=\s*["']?refresh["']?[^>]*content\s*=\s*["'][^"']*url\s*=\s*([^"'\s>]+)""",
            RegexOption.IGNORE_CASE
        )
        private val JS_REDIRECT_REGEX = Regex(
            """(?:location(?:\.href)?\s*=|location\.replace\()\s*["'](https?://[^"']+)["']""",
            RegexOption.IGNORE_CASE
        )
        private val ANY_HTTP_URL_REGEX = Regex("""https?://[^\s"'<>]+""")

        /**
         * 探活只放“内容可核对”的地址：generate_204 必须回 204（或 200 空体），
         * Apple / 微软的连通性检测页必须回固定文案。纯 IP 探针只要回 200 就算通过，
         * 被门禁劫持成拦截页时会误判成已在线，因此不再作为在线依据。
         */
        private val ONLINE_HTTP_PROBES = listOf(
            OnlineProbe("http://connect.rom.miui.com/generate_204", expectEmpty204 = true),
            OnlineProbe("http://connectivitycheck.gstatic.com/generate_204", expectEmpty204 = true),
            OnlineProbe("http://wifi.vivo.com.cn/generate_204", expectEmpty204 = true),
            OnlineProbe("http://connectivitycheck.platform.hicloud.com/generate_204", expectEmpty204 = true),
            OnlineProbe("http://captive.apple.com/hotspot-detect.html", expectedBody = "Success"),
            OnlineProbe("http://www.msftconnecttest.com/connecttest.txt", expectedBody = "Microsoft Connect Test")
        )

        private val PORTAL_DISCOVERY_PROBES = listOf(
            "http://223.5.5.5/",
            "http://1.1.1.1/",
            "http://119.29.29.29/",
            "http://1.2.3.4/"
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
