package com.campus.autologin.service

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import com.campus.autologin.core.CampusLoginEngine
import com.campus.autologin.core.WifiNetworkResolver
import com.campus.autologin.core.isEffectivelyOnline
import com.campus.autologin.data.SecureCredentialStore
import com.campus.autologin.widget.CampusWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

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
                    // 优先拉起守护服务统一检查并认证；若 Android 12+ 后台限制拒绝拉起前台服务，
                    // 则在 JobService 自身窗口内轻量补跑一次自动认证作为兜底。
                    val started = CampusGuardService.syncGuardState(appCtx)
                    if (!started && cfg.hasCredentials && !cfg.isQuietHoursNow()) {
                        val snap = WifiNetworkResolver(appCtx).inspectLocalWifiSnapshot()
                        if (snap.hasWifi && !snap.isEffectivelyOnline(store.loadLastResult())) {
                            withTimeoutOrNull(10_000L) {
                                CampusLoginEngine(appCtx).login(
                                    config = cfg,
                                    sourceTag = "系统兜底",
                                    maxAttempts = 1,
                                    autoMode = true
                                )
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                // 这两个调用一旦抛出来就是 JobService 崩溃，兜住比崩掉强。
                runCatching {
                    if (SecureCredentialStore(applicationContext).loadConfig().autoGuardEnabled) {
                        schedule(applicationContext)
                    }
                }
                runCatching { jobFinished(params, false) }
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
        private const val JOB_ID_WIFI_HEARTBEAT = 202602
        private const val HEARTBEAT_INTERVAL_MS = 15 * 60 * 1000L

        fun schedule(context: Context) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            val component = ComponentName(context, WifiAutoJobService::class.java)
            val onWifi = JobInfo.Builder(JOB_ID_WIFI_AUTO, component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .setPersisted(true)
                .build()
            // 校园网被系统判成“计费网络”，或者 JobScheduler 在网络切换时把任务丢掉时，
            // 只靠 NETWORK_TYPE_UNMETERED 就再也唤不醒，补一个 15 分钟周期心跳兜底。
            val heartbeat = JobInfo.Builder(JOB_ID_WIFI_HEARTBEAT, component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(HEARTBEAT_INTERVAL_MS)
                .setPersisted(true)
                .build()
            runCatching {
                scheduler.schedule(onWifi)
                scheduler.schedule(heartbeat)
            }
        }

        fun cancel(context: Context) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            runCatching {
                scheduler.cancel(JOB_ID_WIFI_AUTO)
                scheduler.cancel(JOB_ID_WIFI_HEARTBEAT)
            }
        }
    }
}
