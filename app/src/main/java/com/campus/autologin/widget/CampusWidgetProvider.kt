package com.campus.autologin.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Process
import android.graphics.Color
import android.widget.RemoteViews
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.campus.autologin.CampusApp
import com.campus.autologin.R
import com.campus.autologin.core.CampusLoginEngine
import com.campus.autologin.core.LoginResult
import com.campus.autologin.core.WifiNetworkResolver
import com.campus.autologin.core.isEffectivelyOnline
import com.campus.autologin.data.AuthStrategyMode
import com.campus.autologin.data.SecureCredentialStore
import com.campus.autologin.data.WidgetBadgeStyle
import com.campus.autologin.service.CampusGuardService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 横向 1x2 桌面快捷微件（原地直连版，零页面跳转、零弹窗遮挡）：
 * - 点击小组件直接通过广播在后台原地发起极速认证，并在小组件卡片上实时显示「连接中... / 切换中... / 已连接」
 * - 配合 CampusGuardService 在亮屏时自动刷新实时网速与外网延迟，Wi-Fi 状态变化时秒级自动更新
 */
class CampusWidgetProvider : AppWidgetProvider() {

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        syncFromLocalSnapshot(context)
        refreshAllWidgets(context)
        CampusGuardService.syncGuardState(context)
        CampusGuardService.requestImmediateWidgetRefresh(context)
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        syncFromLocalSnapshot(context)
        for (appWidgetId in appWidgetIds) {
            updateWidget(context, appWidgetManager, appWidgetId)
        }
        CampusGuardService.syncGuardState(context)
        CampusGuardService.requestImmediateWidgetRefresh(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_WIDGET_TAP) {
            // receiver 是 exported 的，只接受本应用自己的 PendingIntent 触发，
            // 避免任意第三方应用发同 action 广播来反复触发认证。
            if (Build.VERSION.SDK_INT >= 34 && sentFromUid != Process.myUid()) return
            handleWidgetTapInPlace(context)
        }
    }

    private fun handleWidgetTapInPlace(context: Context) {
        val appCtx = context.applicationContext
        val store = SecureCredentialStore(appCtx)
        val config = store.loadConfig()

        if (!config.hasCredentials) {
            Toast.makeText(
                appCtx,
                "请先打开「校园网快连」填写并保存账号密码",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        // 0ms 原地反馈：直接在桌面小组件上切换为「连接中...」，绝不跳转任何界面
        showConnectingState(
            context = appCtx,
            statusText = "连接中...",
            pillText = "认证中",
            detailText = "正在原地极速连接..."
        )

        val delegated = CampusGuardService.triggerDirectLogin(
            context = appCtx,
            sourceTag = "桌面小组件",
            showToast = true
        )
        if (delegated) {
            // 交给服务后如果服务被系统掐掉（前台启动被拒、进程被杀），小组件会一直停在
            // “连接中...”，这里补一次延迟回读，最迟 15 秒内把真实状态刷回来。
            // 若此时认证/链路自愈仍在进行，则不覆盖正在展示的自愈进度。
            CampusApp.applicationScope.launch {
                delay(15_000L)
                if (CampusLoginEngine.isLoginInFlight) return@launch
                runCatching {
                    syncFromLocalSnapshot(appCtx)
                    refreshAllWidgets(appCtx)
                }
            }
        } else {
            val pendingResult = goAsync()
            CampusApp.applicationScope.launch {
                try {
                    // 广播接收器只有 10 秒窗口，这里必须限时，不能跑满整轮自愈预算。
                    val result = withTimeoutOrNull(8_000L) {
                        CampusLoginEngine(appCtx).login(
                            config = config,
                            sourceTag = "桌面小组件",
                            maxAttempts = 1
                        )
                    } ?: LoginResult.Error("广播超时，请点开应用连接")
                    val last = store.loadLastResult()
                    val toastMsg = if (last.isConnected) {
                        val method = AuthStrategyMode.fromId(last.lastSuccessMethodId)
                        val suffix = if (result is LoginResult.Success) " · ${method.shortTitle}" else ""
                        "${last.statusLabel} · ${last.pillText} · ${last.latencyText}$suffix"
                    } else {
                        result.detailMessage
                    }
                    withContext(Dispatchers.Main) {
                        Toast.makeText(appCtx, toastMsg, Toast.LENGTH_SHORT).show()
                    }
                } finally {
                    runCatching { pendingResult.finish() }
                }
            }
        }
    }

    companion object {
        const val ACTION_WIDGET_TAP = "com.campus.autologin.ACTION_WIDGET_TAP"

        fun hasAnyWidget(context: Context): Boolean {
            val appCtx = context.applicationContext
            val manager = AppWidgetManager.getInstance(appCtx) ?: return false
            val ids = runCatching {
                manager.getAppWidgetIds(ComponentName(appCtx, CampusWidgetProvider::class.java))
            }.getOrNull()
            return ids != null && ids.isNotEmpty()
        }

        fun showConnectingState(
            context: Context,
            statusText: String = "连接中...",
            pillText: String = "认证中",
            detailText: String = "正在自动连接..."
        ) {
            val appCtx = context.applicationContext
            val manager = AppWidgetManager.getInstance(appCtx) ?: return
            val ids = runCatching {
                manager.getAppWidgetIds(ComponentName(appCtx, CampusWidgetProvider::class.java))
            }.getOrNull() ?: return
            if (ids.isEmpty()) return

            val statusColor = ContextCompat.getColor(appCtx, R.color.brand_primary)
            val pillFg = ContextCompat.getColor(appCtx, R.color.status_pending_fg)
            val secondaryColor = ContextCompat.getColor(appCtx, R.color.text_secondary)

            for (id in ids) {
                val pendingIntent = buildTapPendingIntent(appCtx, id)
                val views = RemoteViews(appCtx.packageName, R.layout.appwidget_campus_login).apply {
                    setImageViewResource(R.id.ivWidgetIcon, R.drawable.ic_widget_wifi_on)
                    setTextViewText(R.id.tvWidgetStatus, statusText)
                    setTextColor(R.id.tvWidgetStatus, statusColor)
                    setTextViewText(R.id.tvWidgetPill, pillText)
                    setTextColor(R.id.tvWidgetPill, pillFg)
                    setInt(R.id.tvWidgetPill, "setBackgroundResource", R.drawable.bg_widget_pill_warn)
                    setTextViewText(R.id.tvWidgetSpeed, detailText)
                    setTextViewText(R.id.tvWidgetLatency, "...")
                    setTextColor(R.id.tvWidgetLatency, secondaryColor)
                    setOnClickPendingIntent(R.id.widgetRoot, pendingIntent)
                }
                applyWidgetAppearance(
                    context = appCtx,
                    views = views,
                    glassEnabled = SecureCredentialStore(appCtx).isWidgetGlassEnabled(),
                    connected = false
                )
                manager.updateAppWidget(id, views)
            }
        }

        fun syncFromLocalSnapshot(context: Context) {
            // 认证途中的状态由认证流程自己收尾，这里拿系统标记去覆盖只会把
            // “连接中/已连接”翻回“待认证”，桌面跟着一跳一跳的。
            if (CampusLoginEngine.isLoginInFlight) return
            val resolver = WifiNetworkResolver(context)
            val store = SecureCredentialStore(context)
            val snapshot = resolver.inspectLocalWifiSnapshot()
            val last = store.loadLastResult()

            when {
                snapshot.isEffectivelyOnline(last) -> {
                    val pill = if (snapshot.linkSpeedMbps > 0) "${snapshot.linkSpeedMbps}M" else "在线"
                    val keepRecentSpeed = last.isConnected &&
                        (System.currentTimeMillis() - last.updatedAtMillis) < 15_000L
                    store.updateLastResult(
                        statusLabel = "已连接",
                        isConnected = true,
                        pillText = pill,
                        badgeStyle = WidgetBadgeStyle.OK,
                        speedText = if (keepRecentSpeed) last.speedText else "↓0K/s ↑0K/s",
                        latencyText = last.latencyText.takeIf { it != "--" && it != "未放行" } ?: "在线"
                    )
                }

                snapshot.hasWifi -> {
                    store.updateLastResult(
                        statusLabel = "待认证",
                        isConnected = false,
                        pillText = "点此联网",
                        badgeStyle = WidgetBadgeStyle.WARN,
                        speedText = resolver.formatMaskedIp(snapshot.ipv4),
                        latencyText = "未放行"
                    )
                }

                else -> {
                    store.updateLastResult(
                        statusLabel = "未连Wi-Fi",
                        isConnected = false,
                        pillText = "去连接",
                        badgeStyle = WidgetBadgeStyle.NEUTRAL,
                        speedText = "点击连接或开Wi-Fi",
                        latencyText = "--"
                    )
                }
            }
        }

        fun refreshAllWidgets(context: Context) {
            val appContext = context.applicationContext
            val manager = AppWidgetManager.getInstance(appContext) ?: return
            val component = ComponentName(appContext, CampusWidgetProvider::class.java)
            val ids = runCatching { manager.getAppWidgetIds(component) }.getOrNull() ?: return
            if (ids.isEmpty()) return
            for (id in ids) {
                updateWidget(appContext, manager, id)
            }
        }

        /** 保留原有两行信息结构，仅替换承载卡片和网络图标，不改动经典样式资源。 */
        private fun applyWidgetAppearance(
            context: Context,
            views: RemoteViews,
            glassEnabled: Boolean,
            connected: Boolean
        ) {
            views.setInt(
                R.id.widgetCard,
                "setBackgroundResource",
                if (glassEnabled) R.drawable.bg_widget_card_glass else R.drawable.bg_widget_card
            )
            if (!glassEnabled) {
                views.setInt(R.id.ivWidgetIcon, "setImageAlpha", 255)
                return
            }

            val nightMode = context.resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            views.setImageViewResource(
                R.id.ivWidgetIcon,
                if (nightMode) R.drawable.ic_widget_wifi_glass_dark else R.drawable.ic_widget_wifi_glass_light
            )
            views.setInt(R.id.ivWidgetIcon, "setImageAlpha", if (connected) 210 else 140)

            val primary = if (nightMode) Color.WHITE else Color.rgb(28, 28, 30)
            val secondary = if (nightMode) {
                Color.argb(190, 255, 255, 255)
            } else {
                Color.argb(190, 28, 28, 30)
            }
            // 未连接时保留调用方给的状态色（“待认证”是警示色），
            // 全强制成黑/白会在浅色壁纸上糊成一片。
            if (connected) {
                views.setTextColor(R.id.tvWidgetStatus, primary)
            }
            views.setTextColor(R.id.tvWidgetSpeed, secondary)
        }

        private fun buildTapPendingIntent(context: Context, appWidgetId: Int): PendingIntent {
            val tapIntent = Intent(context, CampusWidgetProvider::class.java).apply {
                action = ACTION_WIDGET_TAP
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
            }
            return PendingIntent.getBroadcast(
                context,
                appWidgetId,
                tapIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun updateWidget(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int
        ) {
            val store = SecureCredentialStore(context)
            val last = store.loadLastResult()

            val iconRes = if (last.isConnected) {
                R.drawable.ic_widget_wifi_on
            } else {
                R.drawable.ic_widget_wifi_off
            }
            val statusColor = ContextCompat.getColor(
                context,
                if (last.isConnected) R.color.text_primary else R.color.text_secondary
            )
            val latencyColor = ContextCompat.getColor(
                context,
                if (last.isConnected) R.color.status_online_fg else R.color.text_secondary
            )

            val (pillBgRes, pillFgColorRes) = when (last.badgeStyle) {
                WidgetBadgeStyle.OK -> R.drawable.bg_widget_pill_ok to R.color.status_online_fg
                WidgetBadgeStyle.WARN -> R.drawable.bg_widget_pill_warn to R.color.status_pending_fg
                WidgetBadgeStyle.NEUTRAL -> R.drawable.bg_widget_pill_neutral to R.color.status_neutral_fg
            }
            val pillFgColor = ContextCompat.getColor(context, pillFgColorRes)
            val pendingIntent = buildTapPendingIntent(context, appWidgetId)

            val views = RemoteViews(context.packageName, R.layout.appwidget_campus_login).apply {
                setImageViewResource(R.id.ivWidgetIcon, iconRes)
                setTextViewText(R.id.tvWidgetStatus, last.statusLabel)
                setTextColor(R.id.tvWidgetStatus, statusColor)
                setTextViewText(R.id.tvWidgetPill, last.pillText)
                setTextColor(R.id.tvWidgetPill, pillFgColor)
                setInt(R.id.tvWidgetPill, "setBackgroundResource", pillBgRes)
                setTextViewText(R.id.tvWidgetSpeed, last.speedText)
                setTextViewText(R.id.tvWidgetLatency, last.latencyText)
                setTextColor(R.id.tvWidgetLatency, latencyColor)
                setOnClickPendingIntent(R.id.widgetRoot, pendingIntent)
            }

            applyWidgetAppearance(context, views, store.isWidgetGlassEnabled(), last.isConnected)
            appWidgetManager.updateAppWidget(appWidgetId, views)
        }
    }
}
