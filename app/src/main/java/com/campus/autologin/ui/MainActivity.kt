package com.campus.autologin.ui

import android.app.StatusBarManager
import android.app.TimePickerDialog
import android.appwidget.AppWidgetManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.drawable.Icon
import android.net.TrafficStats
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.ColorRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.campus.autologin.R
import com.campus.autologin.core.CampusLoginEngine
import com.campus.autologin.core.CurrentSsidStatus
import com.campus.autologin.core.LoginResult
import com.campus.autologin.core.NetworkStatus
import com.campus.autologin.core.WifiNetworkResolver
import com.campus.autologin.data.AppConfig
import com.campus.autologin.data.AccountProfile
import com.campus.autologin.data.AuthStrategyMode
import com.campus.autologin.data.ConfigBackupManager
import com.campus.autologin.data.ConnectionStatsStore
import com.campus.autologin.data.LogStore
import com.campus.autologin.data.SecureCredentialStore
import com.campus.autologin.data.WidgetBadgeStyle
import com.campus.autologin.databinding.ActivityMainBinding
import com.campus.autologin.databinding.ItemStrategyBinding
import com.campus.autologin.service.CampusGuardService
import com.campus.autologin.tile.CampusLoginTileService
import com.campus.autologin.widget.CampusWidgetProvider
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 分层界面主 Activity：
 * ① 一级首页（连接状态主卡 + 两个二级入口）
 * ② 二级页：账号与认证策略
 * ③ 二级页：服务 · 工具 · 日志
 * ④ 三级页：高级网关设置
 */
class MainActivity : AppCompatActivity() {

    private enum class Page { HOME, ACCOUNT, TOOLS, ADVANCED, QUIET_HOURS }
    private enum class PrimaryAction { AUTHENTICATE, CHECK_NETWORK, OPEN_WIFI, EDIT_ACCOUNT }

    private lateinit var binding: ActivityMainBinding
    private lateinit var credentialStore: SecureCredentialStore
    private val statsStore: ConnectionStatsStore by lazy { ConnectionStatsStore(applicationContext) }
    private val trafficResolver: WifiNetworkResolver by lazy { WifiNetworkResolver(applicationContext) }
    private lateinit var logStore: LogStore
    private lateinit var loginEngine: CampusLoginEngine

    private var currentConfig: AppConfig = AppConfig()
    private var pendingBackupPassword = ""
    private val exportBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            if (pendingBackupPassword.isNotEmpty()) {
                writeEncryptedBackup(uri)
            } else {
                showToast("页面已重置，请重新点击导出备份并输入密码")
            }
        }
    }
    private val importBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) showBackupPasswordDialog(exporting = false, uri = uri)
    }
    private var isBusy = false
    private var silentCheckJob: Job? = null
    private var autoLoginConsumedThisSession = false
    private var currentPage = Page.HOME
    private var pendingQuietStart = 23 * 60
    private var pendingQuietEnd = 7 * 60
    private var detectedSsid: String = ""
    private var currentSsidStatus = CurrentSsidStatus.UNAVAILABLE
    private var hasSsidPermission = false
    private var primaryAction = PrimaryAction.AUTHENTICATE
    private val foregroundRefreshHandler = Handler(Looper.getMainLooper())

    /** 页面是否在前台：onResume 置真、onPause 置假，用来掐掉已排队但还没跑的自循环。 */
    @Volatile
    private var isUiForeground = false

    private val foregroundRefreshRunnable = object : Runnable {
        override fun run() {
            if (!isUiForeground) return
            if (!isBusy && currentPage == Page.HOME) {
                runNetworkCheck(silent = true, triggerAutoLoginIfNeeded = false)
            }
            foregroundRefreshHandler.postDelayed(this, FOREGROUND_REFRESH_INTERVAL_MS)
        }
    }
    private var previousTrafficRx = -1L
    private var previousTrafficTx = -1L
    private var previousTrafficAt = 0L
    private var lastLiveSpeedText: String? = null
    private val liveSpeedRunnable = object : Runnable {
        override fun run() {
            if (!isUiForeground) return
            sampleLiveSpeed()
            foregroundRefreshHandler.postDelayed(this, LIVE_SPEED_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarInsets()

        credentialStore = SecureCredentialStore(this)
        logStore = LogStore(this)
        loginEngine = CampusLoginEngine(this)

        loadSavedConfigToUi()
        setupNavigation()
        setupListeners()
        setupQuickAccessCard()
        renderStrategyList()
        refreshGuardCardUi()
        refreshAccountSubtitle()
        fillAdvancedFields()
        CampusGuardService.syncGuardState(this)
        refreshBatteryOptButton()
        refreshSavedAccountChips()
        refreshLogsView()
        refreshQualityStats()
        showPage(Page.HOME)
        if (!currentConfig.hasCredentials) setPrimaryAction(PrimaryAction.EDIT_ACCOUNT)
    }

    override fun onResume() {
        super.onResume()
        isUiForeground = true
        val latest = credentialStore.loadConfig()
        currentConfig = currentConfig.copy(
            autoGuardEnabled = latest.autoGuardEnabled,
            fallbackMac = latest.fallbackMac,
            cachedWlanAcName = latest.cachedWlanAcName,
            cachedNasIp = latest.cachedNasIp,
            defaultPortalHost = latest.defaultPortalHost,
            defaultPortalPort = latest.defaultPortalPort,
            trustedSsids = latest.trustedSsids,
            widgetGlassEnabled = latest.widgetGlassEnabled,
            quietHoursEnabled = latest.quietHoursEnabled,
            quietStartMinutes = latest.quietStartMinutes,
            quietEndMinutes = latest.quietEndMinutes
        )
        refreshGuardCardUi()
        refreshSavedAccountChips()
        refreshAccountSubtitle()
        refreshLogsView()
        refreshQualityStats()
        refreshBatteryOptButton()
        refreshWidgetStyleUi()
        refreshQuietEntry()
        if (currentPage == Page.QUIET_HOURS) refreshQuietHoursUi()
        if (currentPage == Page.ADVANCED) refreshCurrentSsid()
        if (!isBusy) {
            val allowAutoLogin = !autoLoginConsumedThisSession &&
                currentConfig.autoLoginOnOpen &&
                currentConfig.hasCredentials &&
                !currentConfig.isQuietHoursNow()
            runNetworkCheck(silent = true, triggerAutoLoginIfNeeded = allowAutoLogin)
        }
        foregroundRefreshHandler.removeCallbacks(foregroundRefreshRunnable)
        foregroundRefreshHandler.postDelayed(foregroundRefreshRunnable, FOREGROUND_REFRESH_INTERVAL_MS)
        foregroundRefreshHandler.removeCallbacks(liveSpeedRunnable)
        resetLiveTrafficSample()
        foregroundRefreshHandler.post(liveSpeedRunnable)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_LOCATION_FOR_SSID) refreshCurrentSsid()
    }

    override fun onPause() {
        isUiForeground = false
        foregroundRefreshHandler.removeCallbacks(foregroundRefreshRunnable)
        foregroundRefreshHandler.removeCallbacks(liveSpeedRunnable)
        super.onPause()
    }

    override fun onDestroy() {
        isUiForeground = false
        foregroundRefreshHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ==================== 页面与导航 ====================

    private fun applySystemBarInsets() {
        val baseTop = binding.rootContainer.paddingTop
        val baseBottom = binding.rootContainer.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(
                view.paddingLeft,
                baseTop + bars.top,
                view.paddingRight,
                baseBottom + bars.bottom
            )
            insets
        }
    }

    private fun setupNavigation() {
        binding.navAccount.setOnClickListener { showPage(Page.ACCOUNT) }
        binding.navTools.setOnClickListener { showPage(Page.TOOLS) }
        binding.tvHomeGuardPill.setOnClickListener { showPage(Page.TOOLS) }
        binding.btnBackAccount.setOnClickListener { showPage(Page.HOME) }
        binding.btnBackTools.setOnClickListener { showPage(Page.HOME) }
        binding.btnBackAdvanced.setOnClickListener { showPage(Page.ACCOUNT) }
        binding.btnBackQuietHours.setOnClickListener { showPage(Page.TOOLS) }
        binding.btnAdvanced.setOnClickListener { showPage(Page.ADVANCED) }
        binding.btnQuietHours.setOnClickListener { showPage(Page.QUIET_HOURS) }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when (currentPage) {
                    Page.HOME -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }

                    Page.ACCOUNT, Page.TOOLS -> showPage(Page.HOME)
                    Page.ADVANCED -> showPage(Page.ACCOUNT)
                    Page.QUIET_HOURS -> showPage(Page.TOOLS)
                }
            }
        })
    }

    private fun showPage(page: Page) {
        currentPage = page
        binding.pageHome.visibility = if (page == Page.HOME) View.VISIBLE else View.GONE
        binding.pageAccount.visibility = if (page == Page.ACCOUNT) View.VISIBLE else View.GONE
        binding.pageTools.visibility = if (page == Page.TOOLS) View.VISIBLE else View.GONE
        binding.pageAdvanced.visibility = if (page == Page.ADVANCED) View.VISIBLE else View.GONE
        binding.pageQuietHours.visibility = if (page == Page.QUIET_HOURS) View.VISIBLE else View.GONE
        if (page == Page.HOME && primaryAction == PrimaryAction.EDIT_ACCOUNT && currentConfig.hasCredentials) {
            setPrimaryAction(PrimaryAction.AUTHENTICATE)
        }
        val target = when (page) {
            Page.HOME -> binding.pageHome
            Page.ACCOUNT -> binding.pageAccount
            Page.TOOLS -> binding.pageTools
            Page.ADVANCED -> binding.pageAdvanced
            Page.QUIET_HOURS -> binding.pageQuietHours
        }
        target.scrollTo(0, 0)
        if (page == Page.ACCOUNT) refreshAccountSubtitle()
        if (page == Page.TOOLS) {
            refreshQualityStats()
            refreshLogsView()
            refreshWidgetStyleUi()
            refreshQuietEntry()
        }
        if (page == Page.QUIET_HOURS) refreshQuietHoursUi()
        if (page == Page.ADVANCED) {
            fillAdvancedFields()
            refreshCurrentSsid()
        }
    }

    // ==================== 配置读写 ====================

    private fun loadSavedConfigToUi() {
        currentConfig = credentialStore.loadConfig()
        binding.etUsername.setText(currentConfig.username)
        binding.etPassword.setText(currentConfig.password)
        binding.switchAutoOnOpen.isChecked = currentConfig.autoLoginOnOpen
        refreshGuardCardUi()
    }

    private fun collectConfigFromUi(): AppConfig {
        return currentConfig.copy(
            username = binding.etUsername.text?.toString()?.trim().orEmpty(),
            password = binding.etPassword.text?.toString()?.trim().orEmpty(),
            autoLoginOnOpen = binding.switchAutoOnOpen.isChecked
        )
    }

    private fun refreshGuardCardUi() {
        val enabled = currentConfig.autoGuardEnabled
        if (enabled) {
            binding.tvGuardState.text = getString(R.string.guard_state_on)
            binding.tvGuardState.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.status_online_bg))
            binding.tvGuardState.setTextColor(ContextCompat.getColor(this, R.color.status_online_fg))
            binding.tvHomeGuardPill.text = getString(R.string.guard_state_on)
            binding.tvHomeGuardPill.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.status_online_bg))
            binding.tvHomeGuardPill.setTextColor(ContextCompat.getColor(this, R.color.status_online_fg))
            binding.viewGuardDot.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.status_online_fg))
            binding.tvGuardSubtitle.text = getString(R.string.guard_subtitle_on)
            binding.btnToggleGuard.text = getString(R.string.guard_btn_off)
            binding.btnToggleGuard.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.status_error_bg))
            binding.btnToggleGuard.setTextColor(ContextCompat.getColor(this, R.color.status_error_fg))
            binding.tvToolsSubtitle.text = getString(R.string.nav_tools_subtitle_on)
        } else {
            binding.tvGuardState.text = getString(R.string.guard_state_off)
            binding.tvGuardState.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.status_neutral_bg))
            binding.tvGuardState.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            binding.tvHomeGuardPill.text = getString(R.string.guard_state_off)
            binding.tvHomeGuardPill.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.status_neutral_bg))
            binding.tvHomeGuardPill.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            binding.viewGuardDot.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.text_secondary))
            binding.tvGuardSubtitle.text = getString(R.string.guard_subtitle_off)
            binding.btnToggleGuard.text = getString(R.string.guard_btn_on)
            binding.btnToggleGuard.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.brand_primary))
            binding.btnToggleGuard.setTextColor(ContextCompat.getColor(this, R.color.brand_on_primary))
            binding.tvToolsSubtitle.text = getString(R.string.nav_tools_subtitle_off)
        }
    }

    private fun refreshAccountSubtitle() {
        val account = currentConfig.username.ifBlank { "未配置账号" }
        val maskedAccount = if (account == "未配置账号") account else maskAccount(account)
        binding.tvAccountSubtitle.text = "$maskedAccount · ${strategyShortName(currentConfig.strategyMode)}"
    }

    private fun maskAccount(account: String): String {
        return if (account.length <= 7) {
            "${account.take(1)}****${account.takeLast(1)}"
        } else {
            "${account.take(3)}****${account.takeLast(4)}"
        }
    }

    private fun fillAdvancedFields() {
        val macText = currentConfig.fallbackMac.ifBlank { "尚未缓存（首次成功抓包后自动记录）" }
        binding.tvLearnedParams.text = buildString {
            append("自动学习缓存参数\n")
            append("MAC : ").append(macText).append('\n')
            append("AC  : ").append(currentConfig.cachedWlanAcName).append('\n')
            append("NAS : ").append(currentConfig.cachedNasIp)
        }
        binding.etAdvRegex.setText(currentConfig.allowedPortalRegex)
        binding.etAdvHost.setText(currentConfig.defaultPortalHost)
        binding.etAdvPort.setText(currentConfig.defaultPortalPort.toString())
        binding.etAdvMac.setText(currentConfig.fallbackMac)
        binding.etTrustedSsids.setText(currentConfig.trustedSsids.joinToString("，"))
    }

    private fun refreshCurrentSsid() {
        hasSsidPermission = ContextCompat.checkSelfPermission(
            this,
            android.Manifest.permission.ACCESS_FINE_LOCATION
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val result = if (hasSsidPermission) trafficResolver.readCurrentSsid() else null
        detectedSsid = result?.ssid.orEmpty()
        currentSsidStatus = result?.status ?: CurrentSsidStatus.UNAVAILABLE
        val trusted = detectedSsid.isNotBlank() && detectedSsid in currentConfig.trustedSsids
        binding.tvCurrentSsid.text = when {
            !hasSsidPermission -> "当前 Wi-Fi：需要定位权限"
            detectedSsid.isNotBlank() && trusted -> "当前 Wi-Fi：$detectedSsid（已受信）"
            detectedSsid.isNotBlank() -> "当前 Wi-Fi：$detectedSsid"
            currentSsidStatus == CurrentSsidStatus.LOCATION_DISABLED -> "当前 Wi-Fi：系统定位未开启"
            currentSsidStatus == CurrentSsidStatus.NO_WIFI -> "当前 Wi-Fi：未连接"
            else -> "当前 Wi-Fi：系统未返回名称，可手动输入"
        }
        binding.btnTrustCurrentSsid.text = when {
            trusted -> "已受信"
            !hasSsidPermission -> "允许定位"
            currentSsidStatus == CurrentSsidStatus.LOCATION_DISABLED -> "打开定位"
            currentSsidStatus == CurrentSsidStatus.NO_WIFI -> "打开 Wi-Fi"
            detectedSsid.isBlank() -> "重新读取"
            else -> getString(R.string.btn_trust_current)
        }
        binding.btnTrustCurrentSsid.isEnabled = !trusted
    }

    // ==================== 小组件外观与断网免打扰 ====================

    private fun refreshWidgetStyleUi() {
        binding.widgetStyleGroup.check(
            if (currentConfig.widgetGlassEnabled) R.id.btnWidgetStyleGlass else R.id.btnWidgetStyleClassic
        )
    }

    private fun refreshQuietEntry() {
        binding.btnQuietHours.text = if (currentConfig.quietHoursEnabled) {
            "断网免打扰时段 · ${formatMinutes(currentConfig.quietStartMinutes)}–${formatMinutes(currentConfig.quietEndMinutes)}"
        } else {
            getString(R.string.quiet_entry)
        }
    }

    private fun refreshQuietHoursUi() {
        pendingQuietStart = currentConfig.quietStartMinutes
        pendingQuietEnd = currentConfig.quietEndMinutes
        binding.switchQuietHours.isChecked = currentConfig.quietHoursEnabled
        binding.btnQuietStart.text = "开始 ${formatMinutes(pendingQuietStart)}"
        binding.btnQuietEnd.text = "结束 ${formatMinutes(pendingQuietEnd)}"
        updateQuietSummary()
    }

    private fun updateQuietSummary() {
        val range = "${formatMinutes(pendingQuietStart)} 至 ${formatMinutes(pendingQuietEnd)}"
        val crossDay = if (pendingQuietStart > pendingQuietEnd) "（跨天）" else ""
        binding.tvQuietSummary.text = if (binding.switchQuietHours.isChecked) {
            "已选择启用：$range$crossDay\n保存后，时段内仅暂停断网自动认证。"
        } else {
            "当前未启用：$range$crossDay\n自动认证保持原设置。"
        }
    }

    private fun showQuietTimePicker(isStart: Boolean) {
        val initial = if (isStart) pendingQuietStart else pendingQuietEnd
        TimePickerDialog(
            this,
            { _, hour, minute ->
                val value = hour * 60 + minute
                if (isStart) {
                    pendingQuietStart = value
                    binding.btnQuietStart.text = "开始 ${formatMinutes(value)}"
                } else {
                    pendingQuietEnd = value
                    binding.btnQuietEnd.text = "结束 ${formatMinutes(value)}"
                }
                updateQuietSummary()
            },
            initial / 60,
            initial % 60,
            true
        ).show()
    }

    private fun formatMinutes(minutes: Int): String =
        String.format(Locale.CHINA, "%02d:%02d", minutes / 60, minutes % 60)

    // ==================== 连接方法列表 ====================

    private fun strategyTitle(mode: AuthStrategyMode): String = when (mode) {
        AuthStrategyMode.AUTO -> "智能自动换方法（推荐）"
        AuthStrategyMode.FAST_DIRECT -> "1 · 极速并发直连"
        AuthStrategyMode.SESSION_PREWARM -> "2 · 会话预热仿真"
        AuthStrategyMode.BOUND_RECONSTRUCT -> "3 · 物理网卡强绑"
        AuthStrategyMode.COMPAT_JSON -> "4 · JSON 兼容穿透"
    }

    private fun strategyDesc(mode: AuthStrategyMode): String = when (mode) {
        AuthStrategyMode.AUTO -> getString(R.string.strategy_auto_desc)
        AuthStrategyMode.FAST_DIRECT -> getString(R.string.strategy_fast_desc)
        AuthStrategyMode.SESSION_PREWARM -> getString(R.string.strategy_prewarm_desc)
        AuthStrategyMode.BOUND_RECONSTRUCT -> getString(R.string.strategy_bound_desc)
        AuthStrategyMode.COMPAT_JSON -> getString(R.string.strategy_compat_desc)
    }

    private fun strategyShortName(mode: AuthStrategyMode): String = when (mode) {
        AuthStrategyMode.AUTO -> "智能自动"
        AuthStrategyMode.FAST_DIRECT -> "极速直连"
        AuthStrategyMode.SESSION_PREWARM -> "会话预热"
        AuthStrategyMode.BOUND_RECONSTRUCT -> "网卡强绑"
        AuthStrategyMode.COMPAT_JSON -> "兼容穿透"
    }

    private fun renderStrategyList() {
        val container = binding.layoutStrategyList
        container.removeAllViews()
        AuthStrategyMode.entries.forEach { mode ->
            val row = ItemStrategyBinding.inflate(layoutInflater, container, false)
            val active = currentConfig.strategyMode == mode
            row.tvStrategyTitle.text = strategyTitle(mode)
            row.tvStrategyTitle.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (active) R.color.brand_primary else R.color.text_primary
                )
            )
            row.tvStrategyDesc.text = strategyDesc(mode)
            row.rbStrategy.isChecked = active
            row.root.setOnClickListener {
                currentConfig = currentConfig.copy(strategyMode = mode)
                credentialStore.setStrategyMode(mode)
                renderStrategyList()
                refreshAccountSubtitle()
                showToast(
                    if (mode == AuthStrategyMode.AUTO) "已开启智能换方法"
                    else "固定使用：${mode.shortTitle}"
                )
            }
            container.addView(row.root)
        }
    }

    // ==================== 事件绑定 ====================

    private fun setupListeners() {
        binding.widgetStyleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val glassEnabled = checkedId == R.id.btnWidgetStyleGlass
            if (glassEnabled == currentConfig.widgetGlassEnabled) return@addOnButtonCheckedListener
            currentConfig = currentConfig.copy(widgetGlassEnabled = glassEnabled)
            credentialStore.setWidgetGlassEnabled(glassEnabled)
            CampusWidgetProvider.refreshAllWidgets(this)
            showToast(if (glassEnabled) "已切换为透明毛玻璃小组件" else "已恢复经典卡片小组件")
        }

        binding.btnQuietStart.setOnClickListener { showQuietTimePicker(isStart = true) }
        binding.btnQuietEnd.setOnClickListener { showQuietTimePicker(isStart = false) }
        binding.switchQuietHours.setOnCheckedChangeListener { _, _ -> updateQuietSummary() }
        binding.btnSaveQuietHours.setOnClickListener {
            if (binding.switchQuietHours.isChecked && pendingQuietStart == pendingQuietEnd) {
                showToast("开始与结束时间不能相同")
                return@setOnClickListener
            }
            val enabled = binding.switchQuietHours.isChecked
            credentialStore.setQuietHours(enabled, pendingQuietStart, pendingQuietEnd)
            currentConfig = currentConfig.copy(
                quietHoursEnabled = enabled,
                quietStartMinutes = pendingQuietStart,
                quietEndMinutes = pendingQuietEnd
            )
            refreshQuietEntry()
            updateQuietSummary()
            logStore.append(
                if (enabled) {
                    "[服务] 断网免打扰已启用：${formatMinutes(pendingQuietStart)}–${formatMinutes(pendingQuietEnd)}。"
                } else {
                    "[服务] 断网免打扰已关闭。"
                }
            )
            CampusGuardService.resetCooldownAndCheck(this)
            showToast("断网免打扰设置已保存")
        }

        binding.btnLogin.setOnClickListener {
            if (isBusy) return@setOnClickListener
            when (primaryAction) {
                PrimaryAction.CHECK_NETWORK -> {
                    runNetworkCheck(silent = false, triggerAutoLoginIfNeeded = false)
                    return@setOnClickListener
                }
                PrimaryAction.OPEN_WIFI -> {
                    openWifiPanel()
                    return@setOnClickListener
                }
                PrimaryAction.EDIT_ACCOUNT -> {
                    showPage(Page.ACCOUNT)
                    return@setOnClickListener
                }
                PrimaryAction.AUTHENTICATE -> Unit
            }
            val config = collectConfigFromUi()
            if (!config.hasCredentials) {
                showToast("请先输入校园网账号和密码")
                showPage(Page.ACCOUNT)
                return@setOnClickListener
            }
            currentConfig = config
            credentialStore.saveConfig(config)
            CampusGuardService.resetCooldownAndCheck(this)
            refreshSavedAccountChips()
            refreshAccountSubtitle()
            CampusWidgetProvider.refreshAllWidgets(this)
            runLogin(config)
        }

        binding.btnCheck.setOnClickListener {
            if (isBusy) return@setOnClickListener
            runNetworkCheck(silent = false, triggerAutoLoginIfNeeded = false)
        }

        binding.btnDiagnose.setOnClickListener {
            if (isBusy) return@setOnClickListener
            runFullDiagnostics()
        }

        binding.btnWifiPanel.setOnClickListener {
            openWifiPanel()
        }

        binding.btnToggleGuard.setOnClickListener {
            val nextEnabled = !currentConfig.autoGuardEnabled
            currentConfig = currentConfig.copy(autoGuardEnabled = nextEnabled)
            credentialStore.setAutoGuardEnabled(nextEnabled)
            refreshGuardCardUi()
            refreshBatteryOptButton()
            if (nextEnabled) {
                CampusGuardService.resetCooldownAndCheck(this)
                logStore.append("[服务] 已开启自动联网守护服务（在校模式）。")
                showToast("已开启自动联网服务")
            } else {
                CampusGuardService.syncGuardState(this)
                logStore.append("[服务] 已关闭自动联网守护服务（离校零后台模式）。")
                showToast("已关闭自动服务（后台已彻底退出）")
            }
            refreshLogsView()
        }

        binding.btnBatteryOpt.setOnClickListener {
            requestIgnoreBatteryOptimizations()
        }

        binding.switchAutoOnOpen.setOnCheckedChangeListener { _, isChecked ->
            currentConfig = currentConfig.copy(autoLoginOnOpen = isChecked)
            credentialStore.setAutoLoginOnOpen(isChecked)
        }

        binding.btnSave.setOnClickListener {
            val config = collectConfigFromUi()
            if (!config.hasCredentials) {
                showToast("账号和密码不能为空")
                return@setOnClickListener
            }
            currentConfig = config
            credentialStore.saveConfig(config)
            CampusGuardService.resetCooldownAndCheck(this)
            refreshSavedAccountChips()
            refreshAccountSubtitle()
            CampusWidgetProvider.refreshAllWidgets(this)
            logStore.append("[配置] 账号与加密密码已更新 (${maskAccount(config.username)})。")
            refreshLogsView()
            showToast("凭据已加密保存")
        }

        binding.btnAdvSave.setOnClickListener { saveAdvancedSettings() }

        binding.btnTrustCurrentSsid.setOnClickListener {
            if (detectedSsid.isBlank()) {
                when {
                    !hasSsidPermission -> requestPermissions(
                        arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION),
                        REQUEST_LOCATION_FOR_SSID
                    )

                    currentSsidStatus == CurrentSsidStatus.LOCATION_DISABLED -> {
                        startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                        showToast("请开启系统定位，返回后会自动重新读取")
                    }

                    currentSsidStatus == CurrentSsidStatus.NO_WIFI -> openWifiPanel()

                    else -> {
                        refreshCurrentSsid()
                        if (detectedSsid.isBlank()) {
                            showToast("系统仍未返回名称，请在上方手动输入 Wi-Fi 名称")
                        }
                    }
                }
                return@setOnClickListener
            }
            val trusted = currentConfig.trustedSsids.toMutableSet().apply { add(detectedSsid) }
            binding.etTrustedSsids.setText(trusted.joinToString(", "))
            saveAdvancedSettings("已将 ${detectedSsid} 设为受信 Wi-Fi")
            refreshCurrentSsid()
        }

        binding.btnAdvReset.setOnClickListener { resetAdvancedSettings() }

        binding.btnImportConfig.setOnClickListener { importDesktopConfig() }
        binding.btnExportBackup.setOnClickListener {
            if (!currentConfig.hasCredentials) {
                showToast("请先保存上网账号，再导出备份")
            } else {
                showBackupPasswordDialog(exporting = true)
            }
        }
        binding.btnImportEncryptedBackup.setOnClickListener {
            importBackupLauncher.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
        }

        binding.btnCopyLogs.setOnClickListener {
            val text = logStore.getFormattedText()
            if (text.isBlank()) {
                showToast("暂无日志可复制")
                return@setOnClickListener
            }
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("CampusLoginLogs", redactSensitiveLogs(text)))
            showToast("已复制脱敏日志（账号、IP、MAC 已隐藏）")
        }

        binding.btnClearLogs.setOnClickListener {
            logStore.clear()
            refreshLogsView()
            showToast("日志已清空")
        }
    }

    // ==================== 高级网关（三级页） ====================

    private fun saveAdvancedSettings(successMessage: String = "高级设置已保存") {
        val regexStr = binding.etAdvRegex.text?.toString()?.trim().orEmpty()
        if (regexStr.isNotEmpty()) {
            try {
                Regex(regexStr)
            } catch (_: Exception) {
                showToast("正则表达式语法无效，未保存")
                return
            }
        }
        val host = binding.etAdvHost.text?.toString()?.trim().orEmpty()
            .ifEmpty { AppConfig.DEFAULT_PORTAL_HOST }
        val port = binding.etAdvPort.text?.toString()?.trim()
            ?.toIntOrNull()
            ?.takeIf { it in 1..65535 }
            ?: AppConfig.DEFAULT_PORTAL_PORT
        val mac = binding.etAdvMac.text?.toString()?.trim().orEmpty()
        val trustedSsids = binding.etTrustedSsids.text?.toString().orEmpty()
            .split(Regex("[,，\\n]"))
            .map { it.trim().removeSurrounding("\"") }
            .filter { it.isNotEmpty() }
            .toSet()

        currentConfig = collectConfigFromUi().copy(
            allowedPortalRegex = regexStr.ifEmpty { AppConfig.DEFAULT_ALLOWED_PORTAL_REGEX },
            defaultPortalHost = host,
            defaultPortalPort = port,
            fallbackMac = mac,
            trustedSsids = trustedSsids
        )
        credentialStore.saveConfig(currentConfig, rememberAccount = currentConfig.hasCredentials)
        if (trustedSsids.isNotEmpty() && ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.ACCESS_FINE_LOCATION
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION),
                REQUEST_LOCATION_FOR_SSID
            )
        }
        logStore.append("[配置] 高级网关参数已保存 ($host:$port)，受信 SSID ${trustedSsids.size} 个。")
        refreshLogsView()
        fillAdvancedFields()
        refreshAccountSubtitle()
        showToast(successMessage)
    }

    private fun resetAdvancedSettings() {
        currentConfig = collectConfigFromUi().copy(
            allowedPortalRegex = AppConfig.DEFAULT_ALLOWED_PORTAL_REGEX,
            defaultPortalHost = AppConfig.DEFAULT_PORTAL_HOST,
            defaultPortalPort = AppConfig.DEFAULT_PORTAL_PORT,
            fallbackMac = "",
            trustedSsids = emptySet(),
            cachedWlanAcName = AppConfig.DEFAULT_WLAN_AC_NAME,
            cachedNasIp = AppConfig.DEFAULT_NAS_IP
        )
        credentialStore.saveConfig(currentConfig, rememberAccount = false)
        fillAdvancedFields()
        showToast("已恢复默认网关参数")
    }

    private fun importDesktopConfig() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clipText = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
        if (clipText.isNullOrBlank()) {
            showToast("剪贴板为空，请先复制电脑端 config.json 内容")
            return
        }
        try {
            val (imported, hasPass) = credentialStore.importDesktopConfigJson(clipText)
            currentConfig = imported
            binding.etUsername.setText(imported.username)
            if (hasPass) {
                binding.etPassword.setText(imported.password)
            }
            fillAdvancedFields()
            refreshSavedAccountChips()
            refreshAccountSubtitle()
            logStore.append("[配置] 已导入电脑端 config.json (${maskAccount(imported.username)})。")
            refreshLogsView()
            showToast(
                if (hasPass) "导入成功：账号、密码及网关正则已同步"
                else "已导入账号「${imported.username}」与网关正则（电脑端密码为 DPAPI 密文，请补充输入一次密码）"
            )
        } catch (_: Exception) {
            showToast("剪贴板内容不是有效的 config.json")
        }
    }

    private fun showBackupPasswordDialog(exporting: Boolean, uri: Uri? = null) {
        val input = EditText(this).apply {
            hint = "至少 6 位备份密码"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
        }
        val confirmInput = EditText(this).apply {
            hint = "再次输入备份密码"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val horizontal = (24 * resources.displayMetrics.density).toInt()
            setPadding(horizontal, 0, horizontal, 0)
            addView(input)
            if (exporting) addView(confirmInput)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(if (exporting) "设置备份密码" else "输入备份密码")
            .setMessage(if (exporting) "两次输入需一致。密码只用于加密备份，不会上传或另行保存。" else "将使用此密码解密并恢复全部账号、策略及网关配置。")
            .setView(container)
            .setNegativeButton("取消", null)
            .setPositiveButton(if (exporting) "选择保存位置" else "开始恢复") { _, _ ->
                val password = input.text?.toString().orEmpty()
                if (exporting) {
                    when {
                        password.length < 6 -> showToast("备份密码至少需要 6 位")
                        password != confirmInput.text?.toString().orEmpty() -> showToast("两次输入的密码不一致")
                        else -> {
                            pendingBackupPassword = password
                            exportBackupLauncher.launch("campus-login-backup.json")
                        }
                    }
                } else if (uri != null) {
                    readEncryptedBackup(uri, password)
                }
            }
            .show()
    }

    private fun writeEncryptedBackup(uri: Uri) {
        val password = pendingBackupPassword
        pendingBackupPassword = ""
        lifecycleScope.launch {
            try {
                val sourceConfig = credentialStore.loadConfig()
                val sourceAccounts = credentialStore.loadSavedAccounts()
                val expectedAccounts = (
                    listOf(AccountProfile(sourceConfig.username.trim(), sourceConfig.password.trim())) + sourceAccounts
                    ).map { it.copy(username = it.username.trim(), password = it.password.trim()) }
                    .filter { it.username.isNotBlank() && it.password.isNotBlank() }
                    .distinctBy { it.username }
                val verified = withContext(Dispatchers.IO) {
                    val encrypted = ConfigBackupManager.encrypt(sourceConfig, password, sourceAccounts)
                    val outStream = runCatching { contentResolver.openOutputStream(uri, "wt") }.getOrNull()
                        ?: contentResolver.openOutputStream(uri, "w")
                        ?: throw IllegalStateException("无法写入所选文件")
                    outStream.bufferedWriter().use { it.write(encrypted) }
                    val savedRaw = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                        ?: throw IllegalStateException("无法重新读取备份文件")
                    ConfigBackupManager.decryptBundle(savedRaw, password)
                }
                check(verified.config == sourceConfig && verified.accounts == expectedAccounts) {
                    "备份校验失败，请重新导出"
                }
                showToast("加密备份已保存并通过校验（${verified.accounts.size} 个账号）")
            } catch (error: Exception) {
                showToast("备份失败：${error.message ?: "未知错误"}")
            }
        }
    }

    private fun readEncryptedBackup(uri: Uri, password: String) {
        lifecycleScope.launch {
            try {
                val bundle = withContext(Dispatchers.IO) {
                    val raw = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                        ?: throw IllegalArgumentException("无法读取所选文件")
                    ConfigBackupManager.decryptBundle(raw, password)
                }
                val imported = bundle.config
                credentialStore.saveConfig(imported, rememberAccount = false)
                credentialStore.replaceSavedAccounts(bundle.accounts)
                currentConfig = imported
                loadSavedConfigToUi()
                renderStrategyList()
                refreshBatteryOptButton()
                fillAdvancedFields()
                refreshSavedAccountChips()
                refreshAccountSubtitle()
                refreshQualityStats()
                CampusGuardService.syncGuardState(this@MainActivity)
                showToast("加密备份恢复成功（${bundle.accounts.size} 个账号）")
            } catch (error: Exception) {
                showToast(error.message ?: "备份恢复失败")
            }
        }
    }

    private fun refreshQualityStats() {
        val stats = statsStore.snapshot()
        if (stats.totalAttempts == 0) {
            binding.tvQualityStats.setText(R.string.quality_empty)
            return
        }
        binding.tvQualityStats.text = buildString {
            append("今日认证 ").append(stats.todayAttempts).append(" 次 · 成功率 ")
                .append(stats.todaySuccessRate).append("%\n")
            append("累计 ").append(stats.totalAttempts).append(" 次 · 总成功率 ")
                .append(stats.totalSuccessRate).append("%")
            if (stats.averageSuccessCostMs > 0L) {
                append("\n平均成功耗时 ")
                append(String.format(Locale.getDefault(), "%.1f", stats.averageSuccessCostMs / 1000.0))
                append(" 秒")
            }
            stats.mostUsedMethod?.let {
                append("\n最常用策略：").append(it.shortTitle)
            }
            append("\n已学习 Wi-Fi：").append(stats.trackedNetworks).append(" 个（数据仅在本机）")
        }
    }

    // ==================== 账号记忆 ====================

    private fun refreshSavedAccountChips() {
        val accounts = credentialStore.loadSavedAccounts()
        val group = binding.chipGroupAccounts
        group.removeAllViews()

        if (accounts.size <= 1 && accounts.firstOrNull()?.username == currentConfig.username) {
            binding.layoutSavedAccounts.visibility = View.GONE
            return
        }
        if (accounts.isEmpty()) {
            binding.layoutSavedAccounts.visibility = View.GONE
            return
        }

        binding.layoutSavedAccounts.visibility = View.VISIBLE
        for (acc in accounts) {
            val chip = Chip(this).apply {
                text = acc.username
                isCheckable = true
                isChecked = acc.username == currentConfig.username
                setOnClickListener {
                    val switched = credentialStore.switchAccount(acc.username) ?: return@setOnClickListener
                    currentConfig = switched
                    binding.etUsername.setText(switched.username)
                    binding.etPassword.setText(switched.password)
                    CampusGuardService.resetCooldownAndCheck(this@MainActivity)
                    refreshSavedAccountChips()
                    refreshAccountSubtitle()
                    CampusWidgetProvider.refreshAllWidgets(this@MainActivity)
                    showToast("已切换账号：${switched.username}")
                }
                setOnLongClickListener {
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setTitle("删除账号记忆")
                        .setMessage("确定移除保存的账号「${acc.username}」吗？")
                        .setPositiveButton("删除") { _, _ ->
                            credentialStore.removeAccount(acc.username)
                            refreshSavedAccountChips()
                            showToast("已移除 ${acc.username}")
                        }
                        .setNegativeButton("取消", null)
                        .show()
                    true
                }
            }
            group.addView(chip)
        }
    }

    // ==================== 快捷磁贴 / 桌面微件 ====================

    private fun setupQuickAccessCard() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            binding.btnAddTile.visibility = View.VISIBLE
            binding.btnAddTile.setOnClickListener {
                requestAddQuickSettingsTile()
            }
        } else {
            binding.btnAddTile.visibility = View.GONE
            binding.tvTileDesc.text =
                "${getString(R.string.tile_desc)}\n\n${getString(R.string.tile_manual_hint)}"
        }

        binding.btnAddWidget.setOnClickListener {
            requestPinHomeWidget()
        }
    }

    private fun requestAddQuickSettingsTile() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val statusBarManager = getSystemService(StatusBarManager::class.java) ?: return
        statusBarManager.requestAddTileService(
            ComponentName(this, CampusLoginTileService::class.java),
            getString(R.string.tile_label),
            Icon.createWithResource(this, R.drawable.ic_tile_wifi),
            mainExecutor
        ) { result ->
            when (result) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ->
                    showToast("已添加「校园网联网」到下拉快捷开关")

                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                    showToast("快捷开关已在下拉面板中")

                else ->
                    showToast("未添加，也可在下拉控制中心手动编辑添加")
            }
        }
    }

    private fun requestPinHomeWidget() {
        val manager = AppWidgetManager.getInstance(this)
        if (manager == null || !manager.isRequestPinAppWidgetSupported) {
            showToast("当前桌面不支持一键添加，请在桌面双指捏合 → 添加小组件中选择「校园网快连」")
            return
        }
        val component = ComponentName(this, CampusWidgetProvider::class.java)
        val requested = manager.requestPinAppWidget(component, null, null)
        if (!requested) {
            showToast("请直接在桌面小组件列表添加「校园网快连」")
        }
    }

    // ==================== 电池保活 ====================

    private fun refreshBatteryOptButton() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val ignoring = pm?.isIgnoringBatteryOptimizations(packageName) == true
        binding.btnBatteryOpt.visibility =
            if (currentConfig.autoGuardEnabled && !ignoring) View.VISIBLE else View.GONE
    }

    @android.annotation.SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                showToast("请在系统设置 → 应用设置 → 省电策略中设为「无限制」")
            }
        }
    }

    // ==================== 网络检测与认证 ====================

    private fun updateTelemetryTiles(rate: String, latency: String, speed: String, online: Boolean) {
        binding.tvMetricRate.text = rate
        binding.tvMetricLatency.text = latency
        binding.tvMetricLatency.setTextColor(
            ContextCompat.getColor(
                this,
                if (online) R.color.status_online_fg else R.color.text_secondary
            )
        )
        if (!online) lastLiveSpeedText = null
        val effectiveSpeed = if (online) lastLiveSpeedText ?: speed else speed
        val normalizedSpeed = effectiveSpeed.replace('\n', ' ')
        val downSpeed = normalizedSpeed.substringBefore(' ').trim()
        val upSpeed = normalizedSpeed.substringAfter(' ', "").trim()
        binding.tvMetricSpeed.text = if (upSpeed.isBlank()) downSpeed else "$downSpeed\n$upSpeed"
    }

    private fun openWifiPanel() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_WIFI)
        } else {
            Intent(Settings.ACTION_WIFI_SETTINGS)
        }
        try {
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
            } catch (_: Exception) {
                showToast("无法打开系统 Wi-Fi 设置，请手动下拉开关 Wi-Fi")
            }
        }
    }

    private fun resetLiveTrafficSample() {
        val counters = readDeviceTrafficCounters()
        previousTrafficRx = counters?.first ?: -1L
        previousTrafficTx = counters?.second ?: -1L
        previousTrafficAt = System.currentTimeMillis()
    }

    private fun sampleLiveSpeed() {
        val counters = readDeviceTrafficCounters() ?: return
        val now = System.currentTimeMillis()
        val elapsedMs = now - previousTrafficAt
        if (previousTrafficRx >= 0L && previousTrafficTx >= 0L && elapsedMs >= 500L) {
            val downBps = if (counters.first >= previousTrafficRx) {
                (counters.first - previousTrafficRx) * 1000L / elapsedMs
            } else 0L
            val upBps = if (counters.second >= previousTrafficTx) {
                (counters.second - previousTrafficTx) * 1000L / elapsedMs
            } else 0L
            if (currentPage == Page.HOME && primaryAction == PrimaryAction.CHECK_NETWORK) {
                val liveText = "↓${trafficResolver.formatCompactRate(downBps)}\n↑${trafficResolver.formatCompactRate(upBps)}"
                lastLiveSpeedText = liveText
                binding.tvMetricSpeed.text = liveText
            }
        }
        previousTrafficRx = counters.first
        previousTrafficTx = counters.second
        previousTrafficAt = now
    }

    private fun readDeviceTrafficCounters(): Pair<Long, Long>? {
        val rx = TrafficStats.getTotalRxBytes()
        val tx = TrafficStats.getTotalTxBytes()
        if (rx >= 0L && tx >= 0L) return rx to tx
        return runCatching {
            var totalRx = 0L
            var totalTx = 0L
            var found = false
            File("/proc/net/dev").forEachLine { line ->
                val parts = line.split(':', limit = 2)
                if (parts.size != 2 || parts[0].trim() == "lo") return@forEachLine
                val values = parts[1].trim().split(Regex("\\s+"))
                if (values.size >= 9) {
                    totalRx += values[0].toLongOrNull() ?: 0L
                    totalTx += values[8].toLongOrNull() ?: 0L
                    found = true
                }
            }
            if (found) totalRx to totalTx else null
        }.getOrNull()
    }

    private fun formatWifiHeaderLine(status: NetworkStatus): String {
        if (!status.hasWifi) return "未连接 Wi-Fi"
        val ip = status.localIp ?: "--"
        return "IP $ip · ${status.pillText}"
    }

    private fun runNetworkCheck(silent: Boolean, triggerAutoLoginIfNeeded: Boolean) {
        if (silent) {
            if (isBusy || silentCheckJob?.isActive == true) return
        } else {
            silentCheckJob?.cancel()
            setBusy(
                true,
                badgeText = "检测中",
                detail = "正在通过物理 Wi-Fi 网卡检测连通性..."
            )
        }
        val job = lifecycleScope.launch {
            var shouldTriggerAutoLogin = false
            try {
                val status = loginEngine.inspectNetwork(currentConfig)
                binding.tvWifiIp.text = formatWifiHeaderLine(status)
                binding.tvRadioInfo.text = status.radioText
                binding.tvRadioInfo.visibility = if (status.radioText.isNotBlank()) View.VISIBLE else View.GONE
                updateTelemetryTiles(
                    rate = if (status.hasWifi) status.pillText else "--",
                    latency = status.latencyText,
                    speed = if (status.isOnline) status.speedText else if (status.hasWifi) "待放行" else "--",
                    online = status.isOnline
                )

                when {
                    !status.hasWifi -> {
                        binding.btnWifiPanel.visibility = View.VISIBLE
                        credentialStore.updateLastResult(
                            statusLabel = "未连Wi-Fi",
                            isConnected = false,
                            pillText = status.pillText,
                            badgeStyle = WidgetBadgeStyle.NEUTRAL,
                            speedText = status.speedText,
                            latencyText = status.latencyText
                        )
                        CampusWidgetProvider.refreshAllWidgets(this@MainActivity)
                        applyStatus(
                            badge = "未连接 Wi-Fi",
                            bgRes = R.color.status_neutral_bg,
                            fgRes = R.color.status_neutral_fg,
                            detail = "点击下方按钮连接校园网 Wi-Fi。"
                        )
                    }

                    status.isOnline -> {
                        binding.btnWifiPanel.visibility = View.GONE
                        credentialStore.updateLastResult(
                            statusLabel = "已连接",
                            isConnected = true,
                            pillText = status.pillText,
                            badgeStyle = WidgetBadgeStyle.OK,
                            speedText = status.speedText,
                            latencyText = status.latencyText
                        )
                        CampusWidgetProvider.refreshAllWidgets(this@MainActivity)
                        applyStatus(
                            badge = "已连通校园网",
                            bgRes = R.color.status_online_bg,
                            fgRes = R.color.status_online_fg,
                            detail = "当前 Wi-Fi 已正常连通互联网。"
                        )
                    }

                    else -> {
                        binding.btnWifiPanel.visibility = View.GONE
                        credentialStore.updateLastResult(
                            statusLabel = "待认证",
                            isConnected = false,
                            pillText = status.pillText,
                            badgeStyle = WidgetBadgeStyle.WARN,
                            speedText = status.speedText,
                            latencyText = status.latencyText
                        )
                        CampusWidgetProvider.refreshAllWidgets(this@MainActivity)
                        val portalHint = if (!currentConfig.hasCredentials) {
                            "尚未保存上网账号，请先完成账号配置。"
                        } else {
                            status.detectedPortalHost?.let {
                                "检测到认证网关：$it，点击下方按钮即可一键认证。"
                            } ?: "当前 Wi-Fi 尚未放行外网，点击下方按钮尝试认证。"
                        }
                        applyStatus(
                            badge = "校园网待认证",
                            bgRes = R.color.status_pending_bg,
                            fgRes = R.color.status_pending_fg,
                            detail = portalHint
                        )
                        if (triggerAutoLoginIfNeeded) {
                            autoLoginConsumedThisSession = true
                            shouldTriggerAutoLogin = true
                        }
                    }
                }

                if (!silent) {
                    val summary = when {
                        !status.hasWifi -> "未连接 Wi-Fi"
                        status.isOnline -> "已在线 (${status.localIp})"
                        else -> "未放行外网 (${status.localIp})"
                    }
                    logStore.append("[检测] $summary")
                    refreshLogsView()
                }
            } catch (error: Throwable) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                binding.tvWifiIp.text = "检测异常：${error.message ?: error.javaClass.simpleName}"
            } finally {
                if (!silent) setBusy(false)
            }

            if (shouldTriggerAutoLogin && !isBusy) {
                runLogin(currentConfig, sourceTag = "启动自动")
            }
        }
        if (silent) {
            silentCheckJob = job
        }
    }

    private fun runLogin(config: AppConfig, sourceTag: String = "App") {
        silentCheckJob?.cancel()
        autoLoginConsumedThisSession = true
        setBusy(true, badgeText = "认证中", detail = "正在绑定物理 Wi-Fi 网卡向校园网网关发起认证...")
        lifecycleScope.launch {
            try {
                val result = loginEngine.login(config = config, sourceTag = sourceTag)
                currentConfig = credentialStore.loadConfig()
                val last = credentialStore.loadLastResult()
                updateTelemetryTiles(
                    rate = last.pillText,
                    latency = last.latencyText,
                    speed = if (last.isConnected) last.speedText else "未放行",
                    online = last.isConnected
                )
                val needWifiAction = result is LoginResult.NoWifi ||
                    result is LoginResult.PortalNotReadyBadDhcp ||
                    result is LoginResult.PortalNotReady
                binding.btnWifiPanel.visibility = if (needWifiAction) View.VISIBLE else View.GONE
                when (result) {
                    is LoginResult.Success,
                    is LoginResult.AlreadyOnline -> {
                        applyStatus(
                            badge = result.shortStatus,
                            bgRes = R.color.status_online_bg,
                            fgRes = R.color.status_online_fg,
                            detail = result.detailMessage
                        )
                    }

                    is LoginResult.NoWifi,
                    is LoginResult.MissingCredentials -> {
                        applyStatus(
                            badge = result.shortStatus,
                            bgRes = R.color.status_pending_bg,
                            fgRes = R.color.status_pending_fg,
                            detail = result.detailMessage
                        )
                    }

                    else -> {
                        applyStatus(
                            badge = result.shortStatus,
                            bgRes = R.color.status_error_bg,
                            fgRes = R.color.status_error_fg,
                            detail = result.detailMessage
                        )
                    }
                }
                fillAdvancedFields()
                refreshLogsView()
                refreshQualityStats()
            } catch (error: Throwable) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                applyStatus(
                    badge = "异常",
                    bgRes = R.color.status_error_bg,
                    fgRes = R.color.status_error_fg,
                    detail = "认证过程异常：${error.message ?: error.javaClass.simpleName}"
                )
            } finally {
                setBusy(false)
            }
        }
    }

    private fun runFullDiagnostics() {
        silentCheckJob?.cancel()
        setBusy(true, badgeText = "体检中", detail = "正在逐项检测 Wi-Fi、VPN 旁路、门禁跳转与端口可达性...")
        lifecycleScope.launch {
            try {
                val report = loginEngine.runDiagnostics(currentConfig)
                binding.tvDiagResult.text = report.joinToString("\n\n")
                refreshLogsView()
                showToast("全链路体检完成")
            } catch (error: Throwable) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                binding.tvDiagResult.text = "体检过程异常：${error.message ?: error.javaClass.simpleName}"
            } finally {
                setBusy(false)
                runNetworkCheck(silent = true, triggerAutoLoginIfNeeded = false)
            }
        }
    }

    // ==================== 状态渲染 ====================

    private fun setBusy(busy: Boolean, badgeText: String? = null, detail: String? = null) {
        isBusy = busy
        binding.btnLogin.isEnabled = !busy
        binding.btnCheck.isEnabled = !busy
        binding.btnDiagnose.isEnabled = !busy
        binding.progressBar.visibility = if (busy) View.VISIBLE else View.GONE
        if (busy && badgeText != null) {
            binding.btnLogin.text = if (badgeText == "认证中") "正在认证…" else "正在检测…"
            applyStatus(
                badge = badgeText,
                bgRes = R.color.status_neutral_bg,
                fgRes = R.color.status_neutral_fg,
                detail = detail.orEmpty(),
                updateAction = false
            )
        } else if (!busy) {
            setPrimaryAction(primaryAction)
        }
    }

    private fun applyStatus(
        badge: String,
        @ColorRes bgRes: Int,
        @ColorRes fgRes: Int,
        detail: String,
        updateAction: Boolean = true
    ) {
        binding.tvHeroTitle.text = badge
        binding.tvHeroTitle.setTextColor(ContextCompat.getColor(this, fgRes))
        binding.tvStatusDetail.text = detail
        if (updateAction) {
            val nextAction = when {
                bgRes == R.color.status_online_bg -> PrimaryAction.CHECK_NETWORK
                badge == "未连接 Wi-Fi" || badge == "未连 Wi-Fi" -> PrimaryAction.OPEN_WIFI
                badge == "未配置" || (bgRes == R.color.status_pending_bg && !currentConfig.hasCredentials) ->
                    PrimaryAction.EDIT_ACCOUNT
                else -> PrimaryAction.AUTHENTICATE
            }
            setPrimaryAction(nextAction)
            val online = bgRes == R.color.status_online_bg
            binding.btnCheck.visibility = if (online) View.GONE else View.VISIBLE
            binding.actionButtonGap.visibility = if (online) View.GONE else View.VISIBLE
            binding.tvStatusUpdatedAt.text = getString(
                R.string.status_updated_at,
                SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            )
            binding.tvStatusUpdatedAt.visibility = View.VISIBLE
        }
        binding.ivStatusIcon.setImageResource(
            if (bgRes == R.color.status_online_bg) R.drawable.ic_widget_wifi_on else R.drawable.ic_widget_wifi_off
        )
    }

    private fun setPrimaryAction(action: PrimaryAction) {
        primaryAction = action
        binding.btnLogin.setText(
            when (action) {
                PrimaryAction.AUTHENTICATE -> R.string.btn_login_now
                PrimaryAction.CHECK_NETWORK -> R.string.btn_check_network
                PrimaryAction.OPEN_WIFI -> R.string.btn_connect_campus_wifi
                PrimaryAction.EDIT_ACCOUNT -> R.string.btn_setup_account
            }
        )
    }

    private fun redactSensitiveLogs(raw: String): String {
        var text = raw
        val accounts = (credentialStore.loadSavedAccounts().map { it.username } + currentConfig.username)
            .filter { it.length >= 3 }
            .distinct()
        accounts.forEach { account -> text = text.replace(account, maskAccount(account)) }
        text = Regex("\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b").replace(text) { match ->
            val parts = match.value.split('.')
            "${parts[0]}.${parts[1]}.*.*"
        }
        return Regex("(?i)\\b[0-9a-f]{2}([:-][0-9a-f]{2}){5}\\b").replace(text) { match ->
            val separator = if (match.value.contains(':')) ':' else '-'
            val parts = match.value.split(separator)
            listOf(parts[0], parts[1], "**", "**", parts[4], parts[5]).joinToString(separator.toString())
        }
    }

    private fun refreshLogsView() {
        val text = logStore.getFormattedText()
        binding.tvLogs.text = if (text.isBlank()) getString(R.string.logs_empty) else text
    }

    private fun showToast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val FOREGROUND_REFRESH_INTERVAL_MS = 15_000L
        private const val LIVE_SPEED_INTERVAL_MS = 1_000L
        private const val REQUEST_LOCATION_FOR_SSID = 72
    }
}
