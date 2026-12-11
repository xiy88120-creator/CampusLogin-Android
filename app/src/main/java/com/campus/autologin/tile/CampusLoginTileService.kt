package com.campus.autologin.tile

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import com.campus.autologin.R
import com.campus.autologin.core.CampusLoginEngine
import com.campus.autologin.core.LoginResult
import com.campus.autologin.data.LogStore
import com.campus.autologin.data.SecureCredentialStore
import com.campus.autologin.ui.MainActivity
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 下拉控制中心快捷磁贴：零后台常驻，展开即刷新状态，点击即刻直连 Wi-Fi 完成校园网认证。
 */
class CampusLoginTileService : TileService() {

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, error ->
            runCatching { isRunning = false }
            runCatching {
                LogStore(applicationContext).append(
                    "[磁贴] 异常已拦截：${error.javaClass.simpleName}: ${error.message}"
                )
            }
        }
    )
    private var inspectJob: Job? = null

    @Volatile
    private var isRunning = false

    override fun onStartListening() {
        super.onStartListening()
        if (isRunning) return

        inspectJob?.cancel()
        inspectJob = scope.launch {
            val engine = CampusLoginEngine(applicationContext)
            val status = engine.inspectNetwork()
            if (isRunning) return@launch
            when {
                !status.hasWifi -> updateTile(
                    state = Tile.STATE_INACTIVE,
                    subtitle = "未连 Wi-Fi"
                )

                status.isOnline -> updateTile(
                    state = Tile.STATE_ACTIVE,
                    subtitle = "已在线 · ${status.latencyText}"
                )

                else -> updateTile(
                    state = Tile.STATE_INACTIVE,
                    subtitle = getString(R.string.tile_subtitle_idle)
                )
            }
        }
    }

    override fun onStopListening() {
        inspectJob?.cancel()
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        if (isRunning) {
            // 一轮认证最长 60 秒，期间连点磁贴以前完全没反应，看起来像坏了。
            Toast.makeText(
                applicationContext,
                "正在认证中，请稍候…",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        inspectJob?.cancel()

        val store = SecureCredentialStore(applicationContext)
        val config = store.loadConfig()
        if (!config.hasCredentials) {
            Toast.makeText(
                applicationContext,
                "请先在 App 中填写并保存校园网账号密码",
                Toast.LENGTH_SHORT
            ).show()
            openMainActivity()
            return
        }

        isRunning = true
        updateTile(
            state = Tile.STATE_ACTIVE,
            subtitle = getString(R.string.tile_subtitle_working)
        )

        scope.launch {
            try {
                val engine = CampusLoginEngine(applicationContext)
                val result = engine.login(config = config, sourceTag = "磁贴")
                val success = result is LoginResult.Success || result is LoginResult.AlreadyOnline
                updateTile(
                    state = if (success) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE,
                    subtitle = result.shortStatus
                )
                Toast.makeText(
                    applicationContext,
                    result.detailMessage,
                    Toast.LENGTH_SHORT
                ).show()
            } finally {
                isRunning = false
            }
        }
    }

    private fun openMainActivity() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun updateTile(state: Int, subtitle: String) {
        val tile = qsTile ?: return
        tile.label = getString(R.string.tile_label)
        tile.state = state
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = subtitle
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            tile.stateDescription = subtitle
        }
        tile.updateTile()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
