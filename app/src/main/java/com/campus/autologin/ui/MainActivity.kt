package com.campus.autologin.ui

import android.app.StatusBarManager
import android.appwidget.AppWidgetManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.annotation.ColorRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.campus.autologin.R
import com.campus.autologin.core.CampusLoginEngine
import com.campus.autologin.core.LoginResult
import com.campus.autologin.core.NetworkStatus
import com.campus.autologin.data.AppConfig
import com.campus.autologin.data.AuthStrategyMode
import com.campus.autologin.data.LogStore
import com.campus.autologin.data.SecureCredentialStore
import com.campus.autologin.data.WidgetBadgeStyle
import com.campus.autologin.databinding.ActivityMainBinding
import com.campus.autologin.databinding.DialogAdvancedSettingsBinding
import com.campus.autologin.service.CampusGuardService
import com.campus.autologin.tile.CampusLoginTileService
import com.campus.autologin.widget.CampusWidgetProvider
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var credentialStore: SecureCredentialStore
    private lateinit var logStore: LogStore
    private lateinit var loginEngine: CampusLoginEngine

    private var currentConfig: AppConfig = AppConfig()
    private var isBusy = false
    private var autoLoginConsumedThisSession = false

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
        setupListeners()
        setupQuickAccessCard()
        setupStrategyChips()
        refreshGuardCardUi()
        CampusGuardService.syncGuardState(this)
        refreshBatteryOptButton()
        refreshSavedAccountChips()
        refreshLogsView()
    }

    override fun onResume() {
        super.onResume()
        val latest = credentialStore.loadConfig()
        currentConfig = currentConfig.copy(autoGuardEnabled = latest.autoGuardEnabled)
        refreshGuardCardUi()
        refreshSavedAccountChips()
        refreshLogsView()
        refreshBatteryOptButton()
        if (!isBusy) {
            val allowAutoLogin = !autoLoginConsumedThisSession &&
                currentConfig.autoLoginOnOpen &&
                currentConfig.hasCredentials
            runNetworkCheck(silent = true, triggerAutoLoginIfNeeded = allowAutoLogin)
        }
    }

    private fun applySystemBarInsets() {
        val baseTop = binding.rootScroll.paddingTop
        val baseBottom = binding.rootScroll.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootScroll) { view, insets ->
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
            binding.tvGuardTitle.text = "● 自动联网服务：运行中（在校）"
            binding.tvGuardTitle.setTextColor(ContextCompat.getColor(this, R.color.status_online_fg))
            binding.tvGuardSubtitle.text = "连上校园网自动认证 · 桌面小组件实时刷新"
            binding.btnToggleGuard.text = "关闭服务"
            binding.btnToggleGuard.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.status_error_bg))
            binding.btnToggleGuard.setTextColor(ContextCompat.getColor(this, R.color.status_error_fg))
        } else {
            binding.tvGuardTitle.text = "○ 自动联网服务：已关闭（离校省电）"
            binding.tvGuardTitle.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            binding.tvGuardSubtitle.text = "后台服务已完全停止，不在学校时零驻留零耗电"
            binding.btnToggleGuard.text = "开启服务"
            binding.btnToggleGuard.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.brand_primary))
            binding.btnToggleGuard.setTextColor(ContextCompat.getColor(this, R.color.brand_on_primary))
        }
    }

    private fun setupListeners() {
        binding.btnLogin.setOnClickListener {
            if (isBusy) return@setOnClickListener
            val config = collectConfigFromUi()
            if (!config.hasCredentials) {
                showToast("请先输入校园网账号和密码")
                return@setOnClickListener
            }
            currentConfig = config
            credentialStore.saveConfig(config)
            CampusGuardService.resetCooldownAndCheck(this)
            refreshSavedAccountChips()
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
            CampusWidgetProvider.refreshAllWidgets(this)
            logStore.append("[配置] 账号与加密密码已更新 (${config.username})。")
            refreshLogsView()
            showToast("凭据已加密保存")
        }

        binding.btnAdvanced.setOnClickListener {
            showAdvancedDialog()
        }

        binding.btnCopyLogs.setOnClickListener {
            val text = logStore.getFormattedText()
            if (text.isBlank()) {
                showToast("暂无日志可复制")
                return@setOnClickListener
            }
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("CampusLoginLogs", text))
            showToast("已复制运行日志")
        }

        binding.btnClearLogs.setOnClickListener {
            logStore.clear()
            refreshLogsView()
            showToast("日志已清空")
        }
    }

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

    private fun setupStrategyChips() {
        val group = binding.chipGroupStrategy
        group.removeAllViews()
        AuthStrategyMode.entries.forEach { mode ->
            val chip = Chip(this).apply {
                text = if (mode == AuthStrategyMode.AUTO) "智能自动" else "${mode.stepIndex}·${mode.shortTitle}"
                isCheckable = true
                isChecked = currentConfig.strategyMode == mode
                setOnClickListener {
                    currentConfig = currentConfig.copy(strategyMode = mode)
                    credentialStore.setStrategyMode(mode)
                    showToast(if (mode == AuthStrategyMode.AUTO) "已开启智能换方法" else "固定使用：${mode.shortTitle}")
                }
            }
            group.addView(chip)
        }
    }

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

    private fun updateTelemetryTiles(rate: String, latency: String, speed: String, online: Boolean) {
        binding.tvMetricRate.text = rate
        binding.tvMetricLatency.text = latency
        binding.tvMetricLatency.setTextColor(
            ContextCompat.getColor(
                this,
                if (online) R.color.status_online_fg else R.color.text_secondary
            )
        )
        binding.tvMetricSpeed.text = speed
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

    private fun formatWifiHeaderLine(status: NetworkStatus): String {
        if (!status.hasWifi) return "Wi-Fi IP: 未连接"
        val gwPart = status.gateway?.let { " · 网关 $it" }.orEmpty()
        val speedPart = if (status.isOnline) " · ${status.summaryText}" else ""
        val vpnPart = if (status.isVpnActive) " · 旁路VPN" else ""
        return "IP: ${status.localIp}$gwPart$speedPart$vpnPart"
    }

    private fun runNetworkCheck(silent: Boolean, triggerAutoLoginIfNeeded: Boolean) {
        setBusy(true, badgeText = "检测中", detail = "正在通过物理 Wi-Fi 网卡检测连通性...")
        lifecycleScope.launch {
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
                            badge = "未连 Wi-Fi",
                            bgRes = R.color.status_neutral_bg,
                            fgRes = R.color.status_neutral_fg,
                            detail = "请先连接到校园网 Wi-Fi，再点击一键认证。"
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
                            badge = "已在线",
                            bgRes = R.color.status_online_bg,
                            fgRes = R.color.status_online_fg,
                            detail = "当前 Wi-Fi 已正常连通互联网（${status.summaryText}）。"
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
                        val portalHint = status.detectedPortalHost?.let {
                            "检测到认证网关：$it，点击下方按钮即可一键认证。"
                        } ?: "当前 Wi-Fi 尚未放行外网，点击下方按钮尝试认证。"
                        applyStatus(
                            badge = "待认证",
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
            } finally {
                setBusy(false)
            }

            if (shouldTriggerAutoLogin) {
                runLogin(currentConfig, sourceTag = "启动自动")
            }
        }
    }

    private fun runLogin(config: AppConfig, sourceTag: String = "App") {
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
                refreshLogsView()
            } finally {
                setBusy(false)
            }
        }
    }

    private fun runFullDiagnostics() {
        setBusy(true, badgeText = "体检中", detail = "正在逐项检测 Wi-Fi、VPN 旁路、门禁跳转与端口可达性...")
        lifecycleScope.launch {
            try {
                val report = loginEngine.runDiagnostics(currentConfig)
                refreshLogsView()
                MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle("网络全链路体检结果")
                    .setMessage(report.joinToString("\n\n"))
                    .setPositiveButton("知道了", null)
                    .show()
            } finally {
                setBusy(false)
                runNetworkCheck(silent = true, triggerAutoLoginIfNeeded = false)
            }
        }
    }

    private fun showAdvancedDialog() {
        val dialogBinding = DialogAdvancedSettingsBinding.inflate(LayoutInflater.from(this))
        val macText = currentConfig.fallbackMac.ifBlank { "尚未缓存（首次成功抓包后自动记录）" }
        dialogBinding.tvLearnedParams.text =
            "自动学习缓存：\nMAC=$macText\nAC=${currentConfig.cachedWlanAcName} | NAS=${currentConfig.cachedNasIp}"

        dialogBinding.etPortalRegex.setText(currentConfig.allowedPortalRegex)
        dialogBinding.etDefaultHost.setText(currentConfig.defaultPortalHost)
        dialogBinding.etDefaultPort.setText(currentConfig.defaultPortalPort.toString())
        dialogBinding.etFallbackMac.setText(currentConfig.fallbackMac)

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_advanced_title)
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.btn_confirm) { _, _ ->
                val regexStr = dialogBinding.etPortalRegex.text?.toString()?.trim().orEmpty()
                if (regexStr.isNotEmpty()) {
                    try {
                        Regex(regexStr)
                    } catch (_: Exception) {
                        showToast("正则表达式语法无效，未保存")
                        return@setPositiveButton
                    }
                }
                val host = dialogBinding.etDefaultHost.text?.toString()?.trim()
                    .orEmpty()
                    .ifEmpty { AppConfig.DEFAULT_PORTAL_HOST }
                val port = dialogBinding.etDefaultPort.text?.toString()?.trim()
                    ?.toIntOrNull()
                    ?.takeIf { it in 1..65535 }
                    ?: AppConfig.DEFAULT_PORTAL_PORT
                val mac = dialogBinding.etFallbackMac.text?.toString()?.trim().orEmpty()

                currentConfig = collectConfigFromUi().copy(
                    allowedPortalRegex = regexStr.ifEmpty { AppConfig.DEFAULT_ALLOWED_PORTAL_REGEX },
                    defaultPortalHost = host,
                    defaultPortalPort = port,
                    fallbackMac = mac
                )
                credentialStore.saveConfig(currentConfig, rememberAccount = currentConfig.hasCredentials)
                logStore.append("[配置] 高级网关参数已保存 ($host:$port)。")
                refreshLogsView()
                showToast("高级设置已保存")
            }
            .setNeutralButton(R.string.btn_reset_default) { _, _ ->
                currentConfig = collectConfigFromUi().copy(
                    allowedPortalRegex = AppConfig.DEFAULT_ALLOWED_PORTAL_REGEX,
                    defaultPortalHost = AppConfig.DEFAULT_PORTAL_HOST,
                    defaultPortalPort = AppConfig.DEFAULT_PORTAL_PORT,
                    fallbackMac = "",
                    cachedWlanAcName = AppConfig.DEFAULT_WLAN_AC_NAME,
                    cachedNasIp = AppConfig.DEFAULT_NAS_IP
                )
                credentialStore.saveConfig(currentConfig, rememberAccount = false)
                showToast("已恢复默认网关参数")
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .create()

        dialogBinding.btnImportConfig.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
            if (clipText.isNullOrBlank()) {
                showToast("剪贴板为空，请先复制电脑端 config.json 内容")
                return@setOnClickListener
            }
            try {
                val (imported, hasPass) = credentialStore.importDesktopConfigJson(clipText)
                currentConfig = imported
                binding.etUsername.setText(imported.username)
                if (hasPass) {
                    binding.etPassword.setText(imported.password)
                }
                dialogBinding.etPortalRegex.setText(imported.allowedPortalRegex)
                refreshSavedAccountChips()
                logStore.append("[配置] 已导入电脑端 config.json (${imported.username})。")
                refreshLogsView()
                dialog.dismiss()
                if (hasPass) {
                    showToast("导入成功：账号、密码及网关正则已同步")
                } else {
                    showToast("已导入账号「${imported.username}」与网关正则（电脑端密码为 DPAPI 密文，请补充输入一次密码）")
                }
            } catch (_: Exception) {
                showToast("剪贴板内容不是有效的 config.json")
            }
        }

        dialog.show()
    }

    private fun setBusy(busy: Boolean, badgeText: String? = null, detail: String? = null) {
        isBusy = busy
        binding.btnLogin.isEnabled = !busy
        binding.btnCheck.isEnabled = !busy
        binding.btnDiagnose.isEnabled = !busy
        binding.progressBar.visibility = if (busy) View.VISIBLE else View.GONE
        if (busy && badgeText != null) {
            applyStatus(
                badge = badgeText,
                bgRes = R.color.status_neutral_bg,
                fgRes = R.color.status_neutral_fg,
                detail = detail.orEmpty()
            )
        }
    }

    private fun applyStatus(
        badge: String,
        @ColorRes bgRes: Int,
        @ColorRes fgRes: Int,
        detail: String
    ) {
        binding.tvStatusBadge.text = badge
        binding.tvStatusBadge.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, bgRes))
        binding.tvStatusBadge.setTextColor(ContextCompat.getColor(this, fgRes))
        binding.tvStatusDetail.text = detail
        binding.ivStatusIcon.setImageResource(
            if (bgRes == R.color.status_online_bg) R.drawable.ic_widget_wifi_on else R.drawable.ic_widget_wifi_off
        )
    }

    private fun refreshLogsView() {
        val text = logStore.getFormattedText()
        binding.tvLogs.text = if (text.isBlank()) getString(R.string.logs_empty) else text
    }

    private fun showToast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
