package com.campus.autologin

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.SystemClock
import com.campus.autologin.data.LogStore
import com.campus.autologin.service.CampusGuardService
import com.campus.autologin.widget.CampusWidgetProvider
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 全局应用入口：
 * - 初始化进程级协程作用域供小组件原地直连复用
 * - 按用户开关自动拉起无感校园网联网守护服务与桌面小组件实时刷新
 */
class CampusApp : Application() {

    override fun onCreate() {
        super.onCreate()
        appContextRef = this
        registerPassiveWifiWidgetSync()
        CampusGuardService.syncGuardState(this)
    }

    private fun registerPassiveWifiWidgetSync() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        // ConnectivityManager 的回调跑在主线程，且 onCapabilitiesChanged 在信号/带宽变化时
        // 一秒能来好几次；这里做 1.2 秒节流 + 挪到后台线程，避免桌面跟着抖。
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                syncWidgets()
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities
            ) {
                syncWidgets()
            }

            override fun onLost(network: Network) {
                syncWidgets()
            }
        }

        try {
            cm.registerNetworkCallback(request, callback)
        } catch (_: Exception) {
        }
    }

    private var lastWidgetSyncElapsed = 0L

    private var pendingWidgetSyncJob: Job? = null

    private fun syncWidgets() {
        val now = SystemClock.elapsedRealtime()
        val waitMs = lastWidgetSyncElapsed + WIDGET_SYNC_THROTTLE_MS - now
        if (waitMs > 0) {
            // 只丢不补会把“最后一跳”吃掉：比如关掉 Wi-Fi 的那次回调正好落在节流窗口里，
            // 之后再也没有事件，桌面就一直停在“已连接”。这里在窗口末尾补跑一次。
            if (pendingWidgetSyncJob?.isActive != true) {
                pendingWidgetSyncJob = applicationScope.launch {
                    delay(waitMs)
                    runCatching {
                        CampusWidgetProvider.syncFromLocalSnapshot(this@CampusApp)
                        CampusWidgetProvider.refreshAllWidgets(this@CampusApp)
                    }
                }
            }
            return
        }
        lastWidgetSyncElapsed = now
        applicationScope.launch {
            runCatching {
                CampusWidgetProvider.syncFromLocalSnapshot(this@CampusApp)
                CampusWidgetProvider.refreshAllWidgets(this@CampusApp)
            }
        }
    }

    companion object {
        private const val WIDGET_SYNC_THROTTLE_MS = 1_200L

        private var appContextRef: Context? = null

        val applicationScope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, error ->
                runCatching {
                    appContextRef?.let { ctx ->
                        LogStore(ctx).append(
                            "[应用] 异常已拦截：${error.javaClass.simpleName}: ${error.message}"
                        )
                    }
                }
            }
        )
    }
}
