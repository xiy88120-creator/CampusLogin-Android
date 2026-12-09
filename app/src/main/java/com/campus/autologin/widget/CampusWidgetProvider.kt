package com.campus.autologin.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.campus.autologin.R
import com.campus.autologin.data.SecureCredentialStore
import com.campus.autologin.ui.QuickLoginActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 2x1 桌面快捷微件：零后台耗电，点击即刻触发一次直连认证。
 */
class CampusWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (appWidgetId in appWidgetIds) {
            updateWidget(context, appWidgetManager, appWidgetId)
        }
    }

    companion object {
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
            val config = store.loadConfig()
            val last = store.loadLastResult()

            val title = if (config.username.isNotBlank()) {
                "校园网 · ${config.username}"
            } else {
                context.getString(R.string.app_name)
            }

            val timePart = if (last.updatedAtMillis > 0L) {
                " · " + SimpleDateFormat("HH:mm", Locale.getDefault())
                    .format(Date(last.updatedAtMillis))
            } else {
                ""
            }
            val statusText = "${last.shortStatus}$timePart"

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
                setTextViewText(R.id.tvWidgetTitle, title)
                setTextViewText(R.id.tvWidgetStatus, statusText)
                setOnClickPendingIntent(R.id.widgetRoot, pendingIntent)
            }

            appWidgetManager.updateAppWidget(appWidgetId, views)
        }
    }
}
