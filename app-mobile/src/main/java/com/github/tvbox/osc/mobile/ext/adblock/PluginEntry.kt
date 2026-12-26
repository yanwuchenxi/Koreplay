package com.github.tvbox.osc.mobile.ext.adblock

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Block
import androidx.compose.ui.graphics.Color
import com.github.tvbox.osc.mobile.extension.ExtensionPage
import com.github.tvbox.osc.mobile.extension.ExtensionRegistry
import com.github.tvbox.osc.mobile.extension.MobileExtension
import com.github.tvbox.osc.mobile.extension.PlayUrlInterceptor
import com.github.tvbox.osc.mobile.extension.SettingsEntry

/** 视频去广告扩展：登记播放地址拦截器（m3u8 清洗）+ 设置页入口。 */
class PluginEntry : MobileExtension {
    override fun register(registry: ExtensionRegistry) {
        registry.onAppStart { context ->
            M3u8Cleaner.appContext = context.applicationContext
        }
        registry.playUrlInterceptor(PlayUrlInterceptor { url, headers ->
            M3u8Cleaner.clean(url, headers)
        })
        registry.page(ExtensionPage(id = "adblock.settings") { onBack ->
            AdblockScreen(onBack)
        })
        registry.settingsEntry(
            SettingsEntry(
                id = "adblock.settings",
                group = "播放",
                title = "视频去广告",
                icon = Icons.Outlined.Block,
                iconColor = Color(0xFFE53935),
                order = 90,
                value = {
                    if (AdblockStore.enabled) "已启用 · 清洗 ${AdblockStore.hits} 次" else "已关闭"
                },
                onClick = { navigator -> navigator.openPage("adblock.settings") },
            ),
        )
    }
}
