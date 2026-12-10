package com.campus.autologin.service

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import com.campus.autologin.core.CampusLoginEngine
import com.campus.autologin.core.WifiNetworkResolver
import com.campus.autologin.data.SecureCredentialStore
import com.campus.autologin.widget.CampusWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 系统级 JobScheduler Wi-Fi 唤醒兜底：
 * 即使后台服务曾被系统深度清理，只要连上不计费 Wi-Fi 即可由系统内核唤醒本任务，
 * 自动拉起守护、完成校园网无感认证并刷新桌面小组件。
 */
class WifiAutoJobService : JobService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onStartJob(params: JobParameters?): Boolean {
        scope.launch {
            try {
                val appCtx = applicationContext
                val store = SecureCredentialStore(appCtx)
                val cfg = store.loadConfig()

                CampusWidgetProvider.syncFromLocalSnapshot(appCtx)
                CampusWidgetProvider.refreshAllWidgets(appCtx)

                if (cfg.autoGuardEnabled) {
                    CampusGuardService.syncGuardState(appCtx)
                    val snap = WifiNetworkResolver(appCtx).inspectLocalWifiSnapshot()
                    if (snap.hasWifi && !snap.isValidated && cfg.hasCredentials) {
                        CampusLoginEngine(appCtx).login(
                            config = cfg,
                            sourceTag = "系统唤醒",
                            autoMode = true
                        )
                    }
                }
            } catch (_: Exception) {
            } finally {
                if (SecureCredentialStore(applicationContext).loadConfig().autoGuardEnabled) {
                    schedule(applicationContext)
                }
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        scope.cancel()
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val JOB_ID_WIFI_AUTO = 202601

        fun schedule(context: Context) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            val component = ComponentName(context, WifiAutoJobService::class.java)
            val jobInfo = JobInfo.Builder(JOB_ID_WIFI_AUTO, component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .setPersisted(false)
                .build()
            runCatching {
                scheduler.schedule(jobInfo)
            }
        }

        fun cancel(context: Context) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            runCatching {
                scheduler.cancel(JOB_ID_WIFI_AUTO)
            }
        }
    }
}
