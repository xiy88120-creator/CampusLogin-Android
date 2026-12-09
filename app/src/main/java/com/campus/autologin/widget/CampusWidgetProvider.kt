package com.campus.autologin.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import com.campus.autologin.R
import com.campus.autologin.core.WifiNetworkResolver
import com.campus.autologin.data.SecureCredentialStore
import com.campus.autologin.data.WidgetBadgeStyle
import com.campus.autologin.ui.QuickLoginActivity

/**
 * 横向 1x2 桌面快捷微件（上下双层左右对齐，外层透明留白与桌面软件图标齐平）：
 * - 第一行：亮/暗 Wi-Fi 圆标 + 连接状态 | 协商速率/操作胶囊
 * - 第二行：上下行实时网速（或脱敏 IP） | 外网延迟 (ms)
 */
class CampusWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        syncFromLocalSnapshot(context)
        for (appWidgetId in appWidgetIds) {
            updateWidget(context, appWidgetManager, appWidgetId)
        }
    }

    companion object {
        fun syncFromLocalSnapshot(context: Context) {
            val resolver = WifiNetworkResolver(context)
            val store = SecureCredentialStore(context)
            val snapshot = resolver.inspectLocalWifiSnapshot()
            val last = store.loadLastResult()

            when {
                snapshot.hasWifi && snapshot.isValidated -> {
                    val keepRecent = last.isConnected &&
                        last.badgeStyle == WidgetBadgeStyle.OK &&
                        (System.currentTimeMillis() - last.updatedAtMillis) < 12_000L
                    if (!keepRecent) {
                        val pill = if (snapshot.linkSpeedMbps > 0) "${snapshot.linkSpeedMbps}M" else "在线"
                        store.updateLastResult(
                            statusLabel = "已连接",
                            isConnected = true,
                            pillText = pill,
                            badgeStyle = WidgetBadgeStyle.OK,
                            speedText = "↓0K/s ↑0K/s",
                            latencyText = last.latencyText.takeIf { it != "--" && it != "未放行" } ?: "在线"
                        )
                    }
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
                    if (!last.isConnected || (System.currentTimeMillis() - last.updatedAtMillis) > 5_000L) {
                        store.updateLastResult(
                            statusLabel = "未连Wi-Fi",
                            isConnected = false,
                            pillText = "去连接",
                            badgeStyle = WidgetBadgeStyle.NEUTRAL,
                            speedText = "点击打开Wi-Fi",
                            latencyText = "--"
                        )
                    }
                }
            }
        }

        fun refreshAllWidgets(context: Context) {
            val appContext = context.applicationContext
            val manager = AppWidgetManager.getInstance(appContext) ?: return
            val component = ComponentName(appContext, CampusWidgetProvider::class.java)
            val ids = manager.getAppWidgetIds(component)
            if (ids.isEmpty()) return
            for (id in ids) {
                updateWidget(appContext, manager, id)
            }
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

            val clickIntent = Intent(context, QuickLoginActivity::class.java).apply {
                action = QuickLoginActivity.ACTION_QUICK_LOGIN
                putExtra(QuickLoginActivity.EXTRA_SOURCE_TAG, "桌面小组件")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                appWidgetId,
                clickIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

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

            appWidgetManager.updateAppWidget(appWidgetId, views)
        }
    }
}
