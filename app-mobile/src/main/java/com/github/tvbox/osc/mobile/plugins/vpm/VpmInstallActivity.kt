package com.github.tvbox.osc.mobile.plugins.vpm

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme

/**
 * .vpm 文件打开/分享入口：文件管理器点开或其它应用分享 .vpm 时，
 * 直接进入模块管理页的验签与信任确认流程，不静默安装。
 */
class VpmInstallActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = extractUri(intent)
        setContent {
            MaterialTheme {
                VpmManagerScreen(onBack = { finish() }, initialUri = uri)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val uri = extractUri(intent)
        setContent {
            MaterialTheme {
                VpmManagerScreen(onBack = { finish() }, initialUri = uri)
            }
        }
    }

    private fun extractUri(intent: Intent?): Uri? {
        if (intent == null) return null
        intent.data?.let { return it }
        return if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        }
    }
}
