package com.campus.autologin.ui

import android.content.Intent
import android.net.CaptivePortal
import android.net.ConnectivityManager
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.campus.autologin.CampusApp
import com.campus.autologin.core.CampusLoginEngine
import com.campus.autologin.core.LoginResult
import com.campus.autologin.data.AuthStrategyMode
import com.campus.autologin.data.SecureCredentialStore
import com.campus.autologin.service.CampusGuardService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 零界面隐形门禁接管器：
 * 当系统弹出「登录到 WLAN 网络」通知或长按桌面图标点击「极速联网」时，
 * 不加载任何布局、不产生灰底蒙层动画，0ms 瞬时转交后台认证并立即 finish 关闭窗口。
 */
class QuickLoginActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val appCtx = applicationContext
        val isCaptiveSignIn = intent?.action == ConnectivityManager.ACTION_CAPTIVE_PORTAL_SIGN_IN
        @Suppress("DEPRECATION")
        val captivePortal: CaptivePortal? = if (isCaptiveSignIn) {
            runCatching {
                intent?.getParcelableExtra<CaptivePortal>(ConnectivityManager.EXTRA_CAPTIVE_PORTAL)
            }.getOrNull()
        } else {
            null
        }

        val sourceTag = if (isCaptiveSignIn) {
            "系统门禁直连"
        } else {
            intent?.getStringExtra(EXTRA_SOURCE_TAG) ?: "快捷方式"
        }

        val store = SecureCredentialStore(appCtx)
        val config = store.loadConfig()

        if (!config.hasCredentials) {
            Toast.makeText(
                appCtx,
                "请先填写并保存校园网账号密码",
                Toast.LENGTH_SHORT
            ).show()
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
            )
            finishSilently()
            return
        }

        val started = CampusGuardService.triggerDirectLogin(
            context = appCtx,
            sourceTag = sourceTag,
            showToast = true,
            captivePortal = captivePortal
        )
        if (!started) {
            CampusApp.applicationScope.launch {
                val result = CampusLoginEngine(appCtx).login(
                    config = config,
                    sourceTag = sourceTag
                )
                val isOk = result is LoginResult.Success || result is LoginResult.AlreadyOnline
                if (isOk) {
                    runCatching { captivePortal?.reportCaptivePortalDismissed() }
                }
                val last = store.loadLastResult()
                val msg = if (last.isConnected) {
                    val m = AuthStrategyMode.fromId(last.lastSuccessMethodId)
                    val suffix = if (result is LoginResult.Success) " · ${m.shortTitle}" else ""
                    "${last.statusLabel} · ${last.pillText} · ${last.latencyText}$suffix"
                } else {
                    result.detailMessage
                }
                withContext(Dispatchers.Main) {
                    Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }

        finishSilently()
    }

    private fun finishSilently() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    companion object {
        const val ACTION_QUICK_LOGIN = "com.campus.autologin.ACTION_QUICK_LOGIN"
        const val EXTRA_SOURCE_TAG = "extra_source_tag"
    }
}
