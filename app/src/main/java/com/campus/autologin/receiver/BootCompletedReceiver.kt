package com.campus.autologin.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.campus.autologin.data.SecureCredentialStore
import com.campus.autologin.service.CampusGuardService
import com.campus.autologin.service.WifiAutoJobService
import com.campus.autologin.widget.CampusWidgetProvider

/**
 * 开机与覆盖安装后自动恢复校园网无感守护及桌面小组件状态，无需用户手动点开 App。
 */
class BootCompletedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        val appCtx = context.applicationContext
        CampusWidgetProvider.syncFromLocalSnapshot(appCtx)
        CampusWidgetProvider.refreshAllWidgets(appCtx)

        val cfg = SecureCredentialStore(appCtx).loadConfig()
        if (cfg.autoGuardEnabled) {
            WifiAutoJobService.schedule(appCtx)
            CampusGuardService.syncGuardState(appCtx)
        }
    }
}
