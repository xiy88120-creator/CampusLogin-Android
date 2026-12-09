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
import com.campus.autologin.ui.QuickLoginActivity

/**
 * 横向 1x2 桌面快捷微件：
 * - 左侧 Wi-Fi 图标亮/暗直观表示已连接 / 未连接
 * - 右侧仅展示连接状态与网速（如「已连接」「866 Mbps」或「2.4 MB/s」）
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
                    val keepRecentSpeed = last.isConnected &&
                        last.speedLabel != "--" &&
                        (System.currentTimeMillis() - last.updatedAtMillis) < 10_000L
                    val speed = if (keepRecentSpeed) {
                        last.speedLabel
                    } else {
                        resolver.formatFallbackSpeedLabel(snapshot.linkSpeedMbps)
                    }
                    store.updateLastResult("已连接", true, speed)
                }

                snapshot.hasWifi -> {
                    store.updateLastResult("未连接", false, "--")
                }

                else -> {
                    if (!last.isConnected || (System.currentTimeMillis() - last.updatedAtMillis) > 5_000L) {
                        store.updateLastResult("未连Wi-Fi", false, "--")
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
                setTextViewText(R.id.tvWidgetSpeed, last.speedLabel)
                setOnClickPendingIntent(R.id.widgetRoot, pendingIntent)
            }

            appWidgetManager.updateAppWidget(appWidgetId, views)
        }
    }
}
