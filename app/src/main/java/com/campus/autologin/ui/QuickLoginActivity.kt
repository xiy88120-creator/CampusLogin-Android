package com.campus.autologin.ui

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.campus.autologin.core.CampusLoginEngine
import com.campus.autologin.data.SecureCredentialStore
import com.campus.autologin.databinding.ActivityQuickLoginBinding
import kotlinx.coroutines.launch

/**
 * 透明极速认证闪连页：由桌面小组件或长按图标快捷方式唤起，
 * 在前台完成认证并弹窗提示后自动关闭，避免 Android 14+ 后台网络限制同时做到零常驻。
 */
class QuickLoginActivity : AppCompatActivity() {

    private lateinit var binding: ActivityQuickLoginBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityQuickLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val sourceTag = intent?.getStringExtra(EXTRA_SOURCE_TAG) ?: "快捷方式"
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
                val toastText = if (last.isConnected && last.speedLabel != "--") {
                    "${last.statusLabel} · ${last.speedLabel}"
                } else {
                    result.detailMessage
                }
                Toast.makeText(
                    applicationContext,
                    toastText,
                    Toast.LENGTH_SHORT
                ).show()
            } finally {
                finish()
                @Suppress("DEPRECATION")
                overridePendingTransition(0, 0)
            }
        }
    }

    companion object {
        const val ACTION_QUICK_LOGIN = "com.campus.autologin.ACTION_QUICK_LOGIN"
        const val EXTRA_SOURCE_TAG = "extra_source_tag"
    }
}
