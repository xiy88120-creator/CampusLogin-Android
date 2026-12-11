package com.campus.autologin

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.campus.autologin.data.LogStore
import com.campus.autologin.service.CampusGuardService
import com.campus.autologin.widget.CampusWidgetProvider
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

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

    private fun syncWidgets() {
        try {
            CampusWidgetProvider.syncFromLocalSnapshot(this)
            CampusWidgetProvider.refreshAllWidgets(this)
        } catch (_: Exception) {
        }
    }

    companion object {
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
