package com.campus.autologin.ui

import android.content.Intent
import android.net.CaptivePortal
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.campus.autologin.core.CampusLoginEngine
import com.campus.autologin.core.LoginResult
import com.campus.autologin.data.SecureCredentialStore
import com.campus.autologin.databinding.ActivityQuickLoginBinding
import kotlinx.coroutines.launch

/**
 * 透明极速认证闪连页：由桌面小组件或长按图标快捷方式唤起，
 * 在前台完成并发认证并弹窗提示后自动关闭；若未连 Wi-Fi 或租约异常可直接拉起系统 Wi-Fi 面板。
 */
class QuickLoginActivity : AppCompatActivity() {

    private lateinit var binding: ActivityQuickLoginBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityQuickLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val isCaptiveSignIn = intent?.action == ConnectivityManager.ACTION_CAPTIVE_PORTAL_SIGN_IN
        @Suppress("DEPRECATION")
        val captivePortal: CaptivePortal? = if (isCaptiveSignIn) {
            runCatching {
                intent?.getParcelableExtra<CaptivePortal>(ConnectivityManager.EXTRA_CAPTIVE_PORTAL)
            }.getOrNull()
        } else {
            null
        }
        val sourceTag = if (isCaptiveSignIn) "系统门禁通知" else intent?.getStringExtra(EXTRA_SOURCE_TAG) ?: "快捷方式"
        val store = SecureCredentialStore(applicationContext)
        val config = store.loadConfig()

        if (!config.hasCredentials) {
            Toast.makeText(
                applicationContext,
                "请先填写并保存校园网账号密码",
                Toast.LENGTH_SHORT
            ).show()
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
            )
            finish()
            return
        }

        binding.tvQuickProgress.text = "正在极速认证校园网..."
        lifecycleScope.launch {
            try {
                val engine = CampusLoginEngine(applicationContext)
                val result = engine.login(config = config, sourceTag = sourceTag)
                val last = store.loadLastResult()
                val toastText = if (last.isConnected) {
                    val m = com.campus.autologin.data.AuthStrategyMode.fromId(last.lastSuccessMethodId)
                    "${last.statusLabel} · ${last.speedText} · ${last.latencyText}" +
                        if (result is LoginResult.Success) " · ${m.shortTitle}" else ""
                } else {
                    result.detailMessage
                }
                Toast.makeText(
                    applicationContext,
                    toastText,
                    Toast.LENGTH_SHORT
                ).show()

                if (result is LoginResult.Success || result is LoginResult.AlreadyOnline) {
                    // 告知系统门禁已通过：立即消除「无法访问互联网」，防止自动切到流量
                    runCatching { captivePortal?.reportCaptivePortalDismissed() }
                } else if (isCaptiveSignIn && result !is LoginResult.NoWifi) {
                    startActivity(
                        Intent(this@QuickLoginActivity, MainActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        }
                    )
                }

                if (result is LoginResult.NoWifi || result is LoginResult.PortalNotReadyBadDhcp) {
                    openWifiPanel()
                }
            } finally {
                finish()
                @Suppress("DEPRECATION")
                overridePendingTransition(0, 0)
            }
        }
    }

    private fun openWifiPanel() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_WIFI)
        } else {
            Intent(Settings.ACTION_WIFI_SETTINGS)
        }
        try {
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        const val ACTION_QUICK_LOGIN = "com.campus.autologin.ACTION_QUICK_LOGIN"
        const val EXTRA_SOURCE_TAG = "extra_source_tag"
    }
}
