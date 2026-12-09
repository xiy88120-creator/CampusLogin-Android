package com.campus.autologin

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.campus.autologin.widget.CampusWidgetProvider

/**
 * 在进程存活期间被动监听物理 Wi-Fi 状态变化，零常驻服务、零通知、零唤醒耗电，
 * 用于在断网/连网时自动同步桌面 1x2 小组件的 Wi-Fi 亮暗图标与网速显示。
 */
class CampusApp : Application() {

    override fun onCreate() {
        super.onCreate()
        registerPassiveWifiWidgetSync()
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
}
