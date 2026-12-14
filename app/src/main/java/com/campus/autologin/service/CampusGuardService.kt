package com.campus.autologin.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.CaptivePortal
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.TrafficStats
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.campus.autologin.R
import com.campus.autologin.core.CampusLoginEngine
import com.campus.autologin.core.LoginResult
import com.campus.autologin.core.WifiNetworkResolver
import com.campus.autologin.core.isEffectivelyOnline
import com.campus.autologin.data.AppConfig
import com.campus.autologin.data.LogStore
import com.campus.autologin.data.AuthStrategyMode
import com.campus.autologin.data.SecureCredentialStore
import com.campus.autologin.data.WidgetBadgeStyle
import com.campus.autologin.ui.MainActivity
import com.campus.autologin.widget.CampusWidgetProvider
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 全自动无感校园网守护与桌面小组件实时刷新服务：
 * 1. 事件驱动自动联网：连入校园网 Wi-Fi 或出现门禁弹窗状态（CAPTIVE_PORTAL / 未放行）时毫秒级自动认证，无需手动点击。
 * 2. 桌面小组件实时同步：亮屏且存在桌面小组件时每 3 秒轻量采样本地网卡速率与延迟；息屏彻底休眠零轮询耗电。
 * 3. 原地直连执行器：承接桌面小组件点击与系统门禁通知，全程零界面跳转、零灰屏弹窗。
 */
class CampusGuardService : Service() {

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, error ->
            runCatching {
                LogStore(applicationContext).append(
                    "[服务] 协程异常已拦截：${error.javaClass.simpleName}: ${error.message}"
                )
            }
        }
    )
    private lateinit var store: SecureCredentialStore
    private lateinit var resolver: WifiNetworkResolver
    private lateinit var engine: CampusLoginEngine
    private lateinit var logStore: LogStore

    private var wifiCallbackRegistered = false
    private var screenReceiverRegistered = false
    private var isForegroundActive = false
    private var screenTickerJob: Job? = null
    private var autoAuthJob: Job? = null
    private var directLoginJob: Job? = null
    private var delayedHealJob: Job? = null
    private var lastManualRejoinNotifyMs = 0L
    private var quietEndJob: Job? = null

    @Volatile
    private var pendingWifiRecheck: Boolean = false

    @Volatile
    private var lastAutoAttemptIp: String? = null

    @Volatile
    private var lastAutoAttemptTimeMs: Long = 0L

    @Volatile
    private var lastFatalFailTimeMs: Long = 0L

    @Volatile
    private var consecutiveFatalFailures: Int = 0

    @Volatile
    private var lastCaptiveFlag: Boolean = false

    /** 认证进行中又来了手动点击：只排一次队，本轮结束后自动补跑。 */
    @Volatile
    private var pendingDirectRecheck = false

    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            onWifiEvent(triggerAutoAuth = true, forceBypassCooldown = false, tag = "Wi-Fi连入")
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            val currentIp = resolver.refreshIpv4(network)
            val ipChanged = !currentIp.isNullOrBlank() && currentIp != lastAutoAttemptIp
            onWifiEvent(triggerAutoAuth = true, forceBypassCooldown = ipChanged, tag = "DHCP就绪")
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val isCaptive = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
            val isValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val newlyCaptive = isCaptive && !lastCaptiveFlag
            lastCaptiveFlag = isCaptive

            if (isValidated && !isCaptive) {
                scope.launch {
                    refreshWidgetTelemetryOnce(measureLatency = true)
                    updateForegroundNotification("校园网守护中 · 已在线")
                }
            } else {
                onWifiEvent(
                    triggerAutoAuth = true,
                    forceBypassCooldown = newlyCaptive,
                    tag = if (isCaptive) "门禁触发" else "状态待认证"
                )
            }
        }

        override fun onLost(network: Network) {
            lastCaptiveFlag = false
            delayedHealJob?.cancel()
            scope.launch {
                delay(150L)
                val snap = resolver.inspectLocalWifiSnapshot()
                if (!snap.hasWifi) {
                    store.updateLastResult(
                        statusLabel = "未连Wi-Fi",
                        isConnected = false,
                        pillText = "去连接",
                        badgeStyle = WidgetBadgeStyle.NEUTRAL,
                        speedText = "点击连接或开Wi-Fi",
                        latencyText = "--"
                    )
                    CampusWidgetProvider.refreshAllWidgets(applicationContext)
                    updateForegroundNotification("等待连接校园网 Wi-Fi")
                }
            }
        }
    }

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> {
                    startScreenTickerIfNeeded()
                }

                Intent.ACTION_USER_PRESENT -> {
                    startScreenTickerIfNeeded()
                    onWifiEvent(triggerAutoAuth = true, forceBypassCooldown = true, tag = "解锁唤醒")
                }

                Intent.ACTION_SCREEN_OFF -> {
                    stopScreenTicker()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        store = SecureCredentialStore(applicationContext)
        resolver = WifiNetworkResolver(applicationContext)
        engine = CampusLoginEngine(applicationContext)
        logStore = LogStore(applicationContext)

        ensureNotificationChannel()
        startForegroundSafely("校园网无感自动守护运行中")
        registerWifiCallback()
        registerScreenReceiver()
        WifiAutoJobService.schedule(applicationContext)

        if (isScreenInteractive()) {
            startScreenTickerIfNeeded()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_GUARD -> {
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_DISABLE_FROM_NOTIFICATION -> {
                store.setAutoGuardEnabled(false)
                WifiAutoJobService.cancel(applicationContext)
                CampusWidgetProvider.syncFromLocalSnapshot(applicationContext)
                CampusWidgetProvider.refreshAllWidgets(applicationContext)
                Toast.makeText(
                    applicationContext,
                    "已关闭校园网自动守护服务（离校零后台）",
                    Toast.LENGTH_SHORT
                ).show()
                stopSelf()
                return START_NOT_STICKY
            }
        }

        if (!isForegroundActive) {
            startForegroundSafely(null)
        }

        when (intent?.action) {
            ACTION_FORCE_RESET_AND_CHECK -> {
                lastFatalFailTimeMs = 0L
                lastAutoAttemptTimeMs = 0L
                lastAutoAttemptIp = null
                quietEndJob?.cancel()
                quietEndJob = null
                if (isScreenInteractive()) {
                    startScreenTickerIfNeeded()
                }
                onWifiEvent(triggerAutoAuth = true, forceBypassCooldown = true, tag = "手动开启/更新")
            }

            ACTION_TRIGGER_LOGIN -> {
                val sourceTag = intent.getStringExtra(EXTRA_SOURCE_TAG) ?: "快捷触发"
                val showToast = intent.getBooleanExtra(EXTRA_SHOW_TOAST, true)
                @Suppress("DEPRECATION")
                val captivePortal = runCatching {
                    intent.getParcelableExtra<CaptivePortal>(EXTRA_CAPTIVE_PORTAL)
                }.getOrNull()
                handleDirectLoginCommand(sourceTag, showToast, captivePortal)
            }

            ACTION_REFRESH_WIDGET_NOW -> {
                scope.launch {
                    refreshWidgetTelemetryOnce(measureLatency = true)
                }
            }

            else -> {
                if (isScreenInteractive()) {
                    startScreenTickerIfNeeded()
                }
                onWifiEvent(triggerAutoAuth = true, forceBypassCooldown = false, tag = "状态同步")
            }
        }

        val keepResident = store.loadConfig().autoGuardEnabled
        return if (keepResident) START_STICKY else START_NOT_STICKY
    }

    private fun handleDirectLoginCommand(
        sourceTag: String,
        showToast: Boolean,
        captivePortal: CaptivePortal?
    ) {
        val running = directLoginJob
        if (running?.isActive == true) {
            // 以前这里直接 return：一轮认证最长可跑 60 秒，用户在小组件/磁贴/门禁弹窗上
            // 连点好几次都毫无反应，看起来就是“点了没用”。现在给一句反馈，
            // 并在本轮结束后自动补跑一次（只排一次队，不会无限叠加）。
            pendingDirectRecheck = true
            logStore.append("[$sourceTag] 已有认证正在执行，本次点击已排队，本轮结束后自动重试。")
            if (showToast) {
                scope.launch { showMainToast("正在认证中，本轮结束后自动重试…") }
            }
            scope.launch {
                running.join()
                if (!pendingDirectRecheck) return@launch
                pendingDirectRecheck = false
                if (directLoginJob?.isActive == true) return@launch
                logStore.append("[$sourceTag] 上一轮认证已结束，开始执行排队中的点击。")
                handleDirectLoginCommand("$sourceTag-排队", showToast, null)
            }
            return
        }
        pendingDirectRecheck = false
        directLoginJob = scope.launch {
            val config = store.loadConfig()
            if (!config.hasCredentials) {
                CampusWidgetProvider.syncFromLocalSnapshot(applicationContext)
                CampusWidgetProvider.refreshAllWidgets(applicationContext)
                if (showToast) {
                    showMainToast("请先打开「校园网快连」保存账号密码")
                }
                stopIfOneShot(config.autoGuardEnabled)
                return@launch
            }

            CampusWidgetProvider.showConnectingState(
                context = applicationContext,
                statusText = "连接中...",
                pillText = "认证中",
                detailText = "正在自动认证校园网..."
            )
            updateForegroundNotification("正在认证校园网...")

            val result = engine.login(
                config = config,
                sourceTag = sourceTag,
                autoMode = false
            )
            val isOk = result is LoginResult.Success || result is LoginResult.AlreadyOnline
            if (isOk) {
                runCatching { captivePortal?.reportCaptivePortalDismissed() }
                val last = store.loadLastResult()
                updateForegroundNotification("校园网守护中 · ${last.statusLabel} (${last.latencyText})")
                if (showToast) {
                    val method = AuthStrategyMode.fromId(last.lastSuccessMethodId)
                    val suffix = if (result is LoginResult.Success) " · ${method.shortTitle}" else ""
                    showMainToast("${last.statusLabel} · ${last.pillText} · ${last.latencyText}$suffix")
                }
            } else {
                updateForegroundNotification("校园网守护中 · ${result.shortStatus}")
                if (showToast) {
                    showMainToast(result.detailMessage)
                }
            }

            stopIfOneShot(store.loadConfig().autoGuardEnabled)
        }
    }

    private fun onWifiEvent(
        triggerAutoAuth: Boolean,
        forceBypassCooldown: Boolean,
        tag: String
    ) {
        scope.launch {
            val snap = resolver.inspectLocalWifiSnapshot()
            CampusWidgetProvider.syncFromLocalSnapshot(applicationContext)
            CampusWidgetProvider.refreshAllWidgets(applicationContext)

            if (!snap.hasWifi) {
                updateForegroundNotification("等待连接校园网 Wi-Fi")
                return@launch
            }

            val config = store.loadConfig()
            if (!triggerAutoAuth || !config.autoGuardEnabled || !config.hasCredentials) {
                if (snap.isValidated) {
                    refreshWidgetTelemetryOnce(measureLatency = true)
                }
                return@launch
            }

            // 校园网是门禁认证，系统自带探测被劫持后通常永远不置 VALIDATED；
            // 只看 isValidated 会在一轮认证成功后又被判定成“待认证”，反复重跑认证。
            if (snap.isEffectivelyOnline(store.loadLastResult())) {
                refreshWidgetTelemetryOnce(measureLatency = true)
                updateForegroundNotification("校园网守护中 · 已在线")
                return@launch
            }

            if (CampusLoginEngine.isLoginInFlight) {
                logStore.append("[服务] 认证进行中，忽略本次网络事件（$tag）。")
                return@launch
            }

            if (isInQuietHours(config)) {
                scheduleQuietHoursEndCheck(config)
                updateForegroundNotification("断网免打扰中 · ${formatMinutes(config.quietEndMinutes)} 前暂停自动认证")
                store.updateLastResult(
                    statusLabel = "免打扰中",
                    isConnected = false,
                    pillText = "已暂停",
                    badgeStyle = WidgetBadgeStyle.NEUTRAL,
                    speedText = "自动认证已暂停",
                    latencyText = "--"
                )
                CampusWidgetProvider.refreshAllWidgets(applicationContext)
                return@launch
            }

            triggerAutoAuthLocked(snap.ipv4, forceBypassCooldown, tag)
        }
    }

    /**
     * 免打扰期间起点一个一次性定时：到时间点（或跨天后）主动核一次，
     * 否则 07:00 结束后只要没有新的网络事件，就会一直停在未认证状态。
     */
    private fun scheduleQuietHoursEndCheck(config: AppConfig) {
        if (quietEndJob?.isActive == true) return
        val now = java.util.Calendar.getInstance()
        val nowMinutes = now.get(java.util.Calendar.HOUR_OF_DAY) * 60 + now.get(java.util.Calendar.MINUTE)
        var minutesUntilEnd = config.quietEndMinutes - nowMinutes
        if (minutesUntilEnd <= 0) minutesUntilEnd += 24 * 60
        val delayMs = (minutesUntilEnd.coerceAtLeast(1) * 60_000L) + 20_000L
        quietEndJob = scope.launch {
            delay(delayMs)
            val latest = store.loadConfig()
            if (!latest.autoGuardEnabled || latest.isQuietHoursNow()) return@launch
            logStore.append("[服务] 免打扰时段已结束，主动复核一次校园网状态。")
            onWifiEvent(triggerAutoAuth = true, forceBypassCooldown = true, tag = "免打扰结束")
        }
    }

    private fun triggerAutoAuthLocked(
        ipv4: String?,
        forceBypassCooldown: Boolean,
        tag: String
    ) {
        if (autoAuthJob?.isActive == true) {
            // 正在上一轮认证时收到新网卡/DHCP 租约事件（如光猫 192.168.1.2 切换为校园网 100.x）：标记排队，绝不漏检
            if (forceBypassCooldown || (ipv4 != null && ipv4 != lastAutoAttemptIp)) {
                pendingWifiRecheck = true
            }
            return
        }
        val now = System.currentTimeMillis()
        if (!forceBypassCooldown) {
            // 以前只在“IP 与上轮相同”时才判冷却，读不到 IP（ipv4 为空）的网络抖动会直接跳过冷却，
            // 于是一串 CONNECTIVITY_CHANGE 就能连着发起多轮完整认证。
            val sameIp = ipv4 != null && ipv4 == lastAutoAttemptIp
            val ipUnknown = ipv4 == null || lastAutoAttemptIp == null
            if (sameIp || ipUnknown) {
                if (now - lastFatalFailTimeMs < FATAL_COOLDOWN_MS) return
                if (now - lastAutoAttemptTimeMs < AUTO_RETRY_COOLDOWN_MS) return
            }
        }

        delayedHealJob?.cancel()
        autoAuthJob = scope.launch {
            val config = store.loadConfig()
            if (!config.autoGuardEnabled || !config.hasCredentials) return@launch
            if (isInQuietHours(config)) {
                scheduleQuietHoursEndCheck(config)
                updateForegroundNotification("断网免打扰中 · ${formatMinutes(config.quietEndMinutes)} 前暂停自动认证")
                return@launch
            }

            val latestBeforeStart = resolver.inspectLocalWifiSnapshot()
            val attemptIp = latestBeforeStart.ipv4 ?: ipv4
            pendingWifiRecheck = false
            lastAutoAttemptIp = attemptIp
            lastAutoAttemptTimeMs = System.currentTimeMillis()

            CampusWidgetProvider.showConnectingState(
                context = applicationContext,
                statusText = "自动连接...",
                pillText = "认证中",
                detailText = "检测到待认证网络，自动连接中"
            )
            updateForegroundNotification("检测到待认证 Wi-Fi，正在自动连接...")

            val result = engine.login(
                config = config,
                sourceTag = "无感自动($tag)",
                autoMode = true
            )
            when (result) {
                is LoginResult.Success -> {
                    lastFatalFailTimeMs = 0L
                    consecutiveFatalFailures = 0
                    getSystemService(NotificationManager::class.java)?.cancel(ALERT_NOTIFICATION_ID)
                    val last = store.loadLastResult()
                    updateForegroundNotification("已自动联网 · ${last.pillText} · ${last.latencyText}")
                }

                is LoginResult.AlreadyOnline -> {
                    lastFatalFailTimeMs = 0L
                    consecutiveFatalFailures = 0
                    getSystemService(NotificationManager::class.java)?.cancel(ALERT_NOTIFICATION_ID)
                    val last = store.loadLastResult()
                    updateForegroundNotification("校园网守护中 · 已在线 (${last.latencyText})")
                }

                is LoginResult.UntrustedWifi -> {
                    lastFatalFailTimeMs = System.currentTimeMillis()
                    updateForegroundNotification("非受信 Wi-Fi · 已跳过自动认证")
                }

                is LoginResult.Failed,
                is LoginResult.UntrustedPortal -> {
                    lastFatalFailTimeMs = System.currentTimeMillis()
                    consecutiveFatalFailures++
                    updateForegroundNotification("自动连接暂停 · ${result.shortStatus}")
                    if (consecutiveFatalFailures >= 2) notifyRepeatedFailure(result.shortStatus)
                }

                is LoginResult.PortalNotReady,
                is LoginResult.PortalNotReadyBadDhcp -> {
                    updateForegroundNotification("等待校园网网关就绪 (${result.shortStatus})")
                    scheduleDelayedLeaseHealCheck(attemptIp)
                }

                else -> {
                    updateForegroundNotification("校园网守护中 · ${result.shortStatus}")
                }
            }

            // 成功或已在线后清掉认证期间堆积的网络事件，交由 1.8 秒后台复核兜底，避免立刻再跑一轮。
            if (result is LoginResult.Success || result is LoginResult.AlreadyOnline) {
                pendingWifiRecheck = false
                return@launch
            }

            // 认证期间 DHCP 若已切换到新 IP，在当前任务结束后再开启新任务，避免递归调用被自身 active 状态吞掉。
            val latestSnap = resolver.inspectLocalWifiSnapshot()
            val ipSwitched = latestSnap.hasWifi &&
                !latestSnap.isValidated &&
                !latestSnap.ipv4.isNullOrBlank() &&
                latestSnap.ipv4 != attemptIp
            if ((pendingWifiRecheck || ipSwitched) && latestSnap.hasWifi && !latestSnap.isValidated) {
                pendingWifiRecheck = false
                scope.launch {
                    delay(250L)
                    triggerAutoAuthLocked(
                        ipv4 = latestSnap.ipv4,
                        forceBypassCooldown = true,
                        tag = "租约就绪接力"
                    )
                }
            }
        }
    }

    /**
     * 针对临时租约或刚连上 Wi-Fi 路由尚未收敛的情况做有界复查：
     * - 临时 192.168.* 租约只在 IP 真正变化时接力，不在同一地址上反复认证。
     * - 非临时 IP 在 3 秒后补一次网关就绪检查，随后交由网络事件驱动。
     */
    private fun scheduleDelayedLeaseHealCheck(previousIp: String?) {
        delayedHealJob?.cancel()
        delayedHealJob = scope.launch {
            val wasTemporaryLease = previousIp?.startsWith("192.168.") == true
            for (waitMs in listOf(1_500L, 3_000L, 5_000L)) {
                delay(waitMs)
                val cfg = store.loadConfig()
                if (!cfg.autoGuardEnabled || !cfg.hasCredentials) return@launch
                val snap = resolver.inspectLocalWifiSnapshot()
                if (!snap.hasWifi || snap.isValidated) return@launch
                if (autoAuthJob?.isActive == true || directLoginJob?.isActive == true) return@launch

                val ipChanged = !snap.ipv4.isNullOrBlank() && snap.ipv4 != previousIp
                if (ipChanged || (!wasTemporaryLease && waitMs == 3_000L)) {
                    triggerAutoAuthLocked(
                        ipv4 = snap.ipv4,
                        forceBypassCooldown = true,
                        tag = if (ipChanged) "新租约自愈" else "网关就绪复查"
                    )
                    return@launch
                }
            }
            // 等了 9.5 秒还没换到校园网地址：系统大概率不接受应用端主动重连，
            // 这时只能请用户手动开关一次 Wi-Fi，通知里直接给入口。
            if (wasTemporaryLease) {
                notifyManualRejoin(previousIp ?: "--")
            }
        }
    }

    private fun notifyManualRejoin(localIp: String) {
        val now = System.currentTimeMillis()
        if (now - lastManualRejoinNotifyMs < MANUAL_REJOIN_NOTIFY_INTERVAL_MS) return
        lastManualRejoinNotifyMs = now

        val settingsIntent = Intent(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                android.provider.Settings.Panel.ACTION_WIFI
            } else {
                android.provider.Settings.ACTION_WIFI_SETTINGS
            }
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val rejoinIntent = PendingIntent.getActivity(
            this,
            24,
            settingsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_wifi)
            .setContentTitle("校园网还没换到正式地址")
            .setContentText("当前 IP $localIp 属于路由器临时租约，点此重连 Wi-Fi 即可自动认证")
            .setContentIntent(rejoinIntent)
            .addAction(0, "打开 Wi-Fi 设置", rejoinIntent)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        runCatching {
            getSystemService(NotificationManager::class.java)
                ?.notify(MANUAL_REJOIN_NOTIFICATION_ID, notification)
        }
    }

    private fun startScreenTickerIfNeeded() {
        if (screenTickerJob?.isActive == true) return
        screenTickerJob = scope.launch {
            var tickCount = 0
            var prevRx = TrafficStats.getTotalRxBytes()
            var prevTx = TrafficStats.getTotalTxBytes()
            var prevTs = System.currentTimeMillis()

            while (isActive && isScreenInteractive()) {
                val hasWidget = CampusWidgetProvider.hasAnyWidget(applicationContext)
                if (!hasWidget && tickCount > 0) {
                    delay(8_000L)
                    tickCount++
                    continue
                }

                val shouldMeasureLatency = (tickCount % 6 == 0)
                refreshWidgetWithDelta(
                    prevRx = prevRx,
                    prevTx = prevTx,
                    prevTs = prevTs,
                    measureLatency = shouldMeasureLatency
                )

                prevRx = TrafficStats.getTotalRxBytes()
                prevTx = TrafficStats.getTotalTxBytes()
                prevTs = System.currentTimeMillis()
                tickCount++
                delay(WIDGET_LIVE_REFRESH_MS)
            }
        }
    }

    private fun stopScreenTicker() {
        screenTickerJob?.cancel()
        screenTickerJob = null
    }

    private suspend fun refreshWidgetTelemetryOnce(measureLatency: Boolean) {
        val rx1 = TrafficStats.getTotalRxBytes()
        val tx1 = TrafficStats.getTotalTxBytes()
        val t1 = System.currentTimeMillis()
        delay(220L)
        refreshWidgetWithDelta(rx1, tx1, t1, measureLatency)
    }

    private suspend fun refreshWidgetWithDelta(
        prevRx: Long,
        prevTx: Long,
        prevTs: Long,
        measureLatency: Boolean
    ) {
        if (autoAuthJob?.isActive == true || directLoginJob?.isActive == true) return
        val wifi = resolver.findActiveWifi(timeoutMs = 120L)
        if (wifi == null) {
            val prev = store.loadLastResult()
            if (prev.statusLabel != "未连Wi-Fi" || prev.isConnected) {
                store.updateLastResult(
                    statusLabel = "未连Wi-Fi",
                    isConnected = false,
                    pillText = "去连接",
                    badgeStyle = WidgetBadgeStyle.NEUTRAL,
                    speedText = "点击连接或开Wi-Fi",
                    latencyText = "--"
                )
                CampusWidgetProvider.refreshAllWidgets(applicationContext)
            }
            return
        }

        val nowRx = TrafficStats.getTotalRxBytes()
        val nowTx = TrafficStats.getTotalTxBytes()
        val dtMs = (System.currentTimeMillis() - prevTs).coerceAtLeast(1L)
        val unsupported = TrafficStats.UNSUPPORTED.toLong()
        var rxBps = 0L
        var txBps = 0L
        if (prevRx != unsupported && prevTx != unsupported && nowRx != unsupported && nowTx != unsupported) {
            if (nowRx >= prevRx) rxBps = ((nowRx - prevRx) * 1000L) / dtMs
            if (nowTx >= prevTx) txBps = ((nowTx - prevTx) * 1000L) / dtMs
        }
        val liveSpeed = "↓${resolver.formatCompactRate(rxBps)} ↑${resolver.formatCompactRate(txBps)}"
        val pill = if (wifi.linkSpeedMbps > 0) "${wifi.linkSpeedMbps}M" else "在线"

        val prev = store.loadLastResult()
        if (wifi.isValidatedBySystem) {
            val rtt = if (measureLatency) resolver.measureTcpLatencyMs(wifi.network) else -1
            val latencyStr = when {
                rtt > 0 -> "${rtt}ms"
                prev.isConnected && prev.latencyText.endsWith("ms") -> prev.latencyText
                else -> "在线"
            }
            if (prev.statusLabel != "已连接" ||
                !prev.isConnected ||
                prev.pillText != pill ||
                prev.speedText != liveSpeed ||
                prev.latencyText != latencyStr
            ) {
                store.updateLastResult(
                    statusLabel = "已连接",
                    isConnected = true,
                    pillText = pill,
                    badgeStyle = WidgetBadgeStyle.OK,
                    speedText = liveSpeed,
                    latencyText = latencyStr
                )
                CampusWidgetProvider.refreshAllWidgets(applicationContext)
            }
        } else {
            // 系统尚未标记 Validated：定期探测是否实际在线或已掉回门禁需自动重连
            if (measureLatency) {
                val cfg = store.loadConfig()
                if (cfg.autoGuardEnabled && isInQuietHours(cfg)) {
                    scheduleQuietHoursEndCheck(cfg)
                    if (prev.statusLabel != "免打扰中" || prev.isConnected) {
                        store.updateLastResult(
                            statusLabel = "免打扰中",
                            isConnected = false,
                            pillText = "已暂停",
                            badgeStyle = WidgetBadgeStyle.NEUTRAL,
                            speedText = "自动认证已暂停",
                            latencyText = "--"
                        )
                        CampusWidgetProvider.refreshAllWidgets(applicationContext)
                    }
                    return
                }
                val status = engine.inspectNetwork(cfg)
                if (status.isOnline) {
                    store.updateLastResult(
                        statusLabel = "已连接",
                        isConnected = true,
                        pillText = status.pillText,
                        badgeStyle = WidgetBadgeStyle.OK,
                        speedText = liveSpeed,
                        latencyText = status.latencyText
                    )
                    CampusWidgetProvider.refreshAllWidgets(applicationContext)
                } else {
                    store.updateLastResult(
                        statusLabel = "待认证",
                        isConnected = false,
                        pillText = "点此联网",
                        badgeStyle = WidgetBadgeStyle.WARN,
                        speedText = resolver.formatMaskedIp(wifi.ipv4),
                        latencyText = "未放行"
                    )
                    CampusWidgetProvider.refreshAllWidgets(applicationContext)
                    if (cfg.autoGuardEnabled) {
                        triggerAutoAuthLocked(wifi.ipv4, forceBypassCooldown = false, tag = "巡检自愈")
                    }
                }
            } else if (prev.isConnected) {
                // 系统没给 VALIDATED（门户网络很常见），但上一次探针确认过在线：
                // 这里继续刷实时网速，别让小组件第二行一直冻在旧数字上。
                // 每 6 拍仍会用 inspectNetwork 真正探一次，掉线会在 18 秒内翻回“待认证”。
                store.updateLastResult(
                    statusLabel = prev.statusLabel,
                    isConnected = true,
                    pillText = pill,
                    badgeStyle = WidgetBadgeStyle.OK,
                    speedText = liveSpeed,
                    latencyText = prev.latencyText
                )
                CampusWidgetProvider.refreshAllWidgets(applicationContext)
            }
        }
    }

    private fun stopIfOneShot(autoGuardEnabled: Boolean) {
        if (!autoGuardEnabled) {
            stopSelf()
        }
    }

    private suspend fun showMainToast(message: String) {
        withContext(Dispatchers.Main) {
            Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun isScreenInteractive(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        return pm?.isInteractive != false
    }

    private fun registerWifiCallback() {
        if (wifiCallbackRegistered) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        try {
            cm.registerNetworkCallback(req, wifiCallback)
            wifiCallbackRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun unregisterWifiCallback() {
        if (!wifiCallbackRegistered) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        try {
            cm?.unregisterNetworkCallback(wifiCallback)
        } catch (_: Exception) {
        }
        wifiCallbackRegistered = false
    }

    private fun registerScreenReceiver() {
        if (screenReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenStateReceiver, filter)
            }
            screenReceiverRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun unregisterScreenReceiver() {
        if (!screenReceiverRegistered) return
        try {
            unregisterReceiver(screenStateReceiver)
        } catch (_: Exception) {
        }
        screenReceiverRegistered = false
    }

    private fun notifyRepeatedFailure(reason: String) {
        val contentIntent = PendingIntent.getActivity(
            this,
            23,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_wifi)
            .setContentTitle("校园网连续认证失败")
            .setContentText("$reason，请打开应用检查账号或网络")
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        runCatching {
            getSystemService(NotificationManager::class.java)
                ?.notify(ALERT_NOTIFICATION_ID, notification)
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "校园网无感自动连接守护",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "用于保持校园网自动连接与桌面小组件网速实时刷新（静默无打扰）"
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(channel)
            nm.createNotificationChannel(
                NotificationChannel(
                    ALERT_CHANNEL_ID,
                    "校园网异常提醒",
                    NotificationManager.IMPORTANCE_DEFAULT
                )
            )
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, CampusGuardService::class.java).apply {
            action = ACTION_DISABLE_FROM_NOTIFICATION
        }
        val stopPi = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_wifi)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(contentText)
            .setContentIntent(pi)
            .addAction(0, "暂停服务（离校）", stopPi)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun startForegroundSafely(text: String?) {
        val label = text ?: "校园网无感自动守护运行中"
        val notification = buildNotification(label)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isForegroundActive = true
        } catch (error: Exception) {
            // 后台被系统禁止启动前台服务时会抛在这里。此时如果继续跑，
            // 系统 5 秒后会直接抛 RemoteServiceException 把进程干掉，只能优雅退出。
            isForegroundActive = false
            runCatching {
                logStore.append("[服务] 前台服务启动被拒绝：${error.javaClass.simpleName}: ${error.message}")
            }
            stopSelf()
        }
    }

    private fun updateForegroundNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        try {
            nm.notify(NOTIFICATION_ID, buildNotification(text))
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        delayedHealJob?.cancel()
        quietEndJob?.cancel()
        stopScreenTicker()
        unregisterScreenReceiver()
        unregisterWifiCallback()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun isInQuietHours(config: AppConfig): Boolean = config.isQuietHoursNow()

    private fun formatMinutes(minutes: Int): String =
        String.format(java.util.Locale.CHINA, "%02d:%02d", minutes / 60, minutes % 60)

    companion object {
        private const val CHANNEL_ID = "campus_guard_silent_v1"
        private const val ALERT_CHANNEL_ID = "campus_guard_alerts_v1"
        private const val MANUAL_REJOIN_NOTIFICATION_ID = 4243
        private const val MANUAL_REJOIN_NOTIFY_INTERVAL_MS = 5 * 60 * 1000L
        private const val NOTIFICATION_ID = 2026
        private const val ALERT_NOTIFICATION_ID = 2027
        private const val WIDGET_LIVE_REFRESH_MS = 3_000L
        private const val AUTO_RETRY_COOLDOWN_MS = 5_000L
        private const val FATAL_COOLDOWN_MS = 45_000L

        const val ACTION_ENSURE_GUARD = "com.campus.autologin.ACTION_ENSURE_GUARD"
        const val ACTION_STOP_GUARD = "com.campus.autologin.ACTION_STOP_GUARD"
        const val ACTION_DISABLE_FROM_NOTIFICATION = "com.campus.autologin.ACTION_DISABLE_FROM_NOTIFICATION"
        const val ACTION_FORCE_RESET_AND_CHECK = "com.campus.autologin.ACTION_FORCE_RESET_AND_CHECK"
        const val ACTION_TRIGGER_LOGIN = "com.campus.autologin.ACTION_TRIGGER_LOGIN"
        const val ACTION_REFRESH_WIDGET_NOW = "com.campus.autologin.ACTION_REFRESH_WIDGET_NOW"

        const val EXTRA_SOURCE_TAG = "extra_source_tag"
        const val EXTRA_SHOW_TOAST = "extra_show_toast"
        const val EXTRA_CAPTIVE_PORTAL = "extra_captive_portal"

        fun syncGuardState(context: Context): Boolean {
            val appCtx = context.applicationContext
            val cfg = SecureCredentialStore(appCtx).loadConfig()
            return if (cfg.autoGuardEnabled) {
                WifiAutoJobService.schedule(appCtx)
                startActionSafely(appCtx, Intent(appCtx, CampusGuardService::class.java).apply {
                    action = ACTION_ENSURE_GUARD
                })
            } else {
                WifiAutoJobService.cancel(appCtx)
                runCatching {
                    appCtx.stopService(Intent(appCtx, CampusGuardService::class.java))
                }
                true
            }
        }

        fun triggerDirectLogin(
            context: Context,
            sourceTag: String,
            showToast: Boolean = true,
            captivePortal: CaptivePortal? = null
        ): Boolean {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, CampusGuardService::class.java).apply {
                action = ACTION_TRIGGER_LOGIN
                putExtra(EXTRA_SOURCE_TAG, sourceTag)
                putExtra(EXTRA_SHOW_TOAST, showToast)
                if (captivePortal != null) {
                    putExtra(EXTRA_CAPTIVE_PORTAL, captivePortal)
                }
            }
            return startActionSafely(appCtx, intent)
        }

        fun resetCooldownAndCheck(context: Context) {
            val appCtx = context.applicationContext
            val cfg = SecureCredentialStore(appCtx).loadConfig()
            if (cfg.autoGuardEnabled) {
                WifiAutoJobService.schedule(appCtx)
                startActionSafely(appCtx, Intent(appCtx, CampusGuardService::class.java).apply {
                    action = ACTION_FORCE_RESET_AND_CHECK
                })
            }
        }

        fun requestImmediateWidgetRefresh(context: Context) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, CampusGuardService::class.java).apply {
                action = ACTION_REFRESH_WIDGET_NOW
            }
            startActionSafely(appCtx, intent)
        }

        private fun startActionSafely(context: Context, intent: Intent): Boolean {
            return try {
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (_: Exception) {
                try {
                    context.startService(intent)
                    true
                } catch (_: Exception) {
                    false
                }
            }
        }
    }
}
