package com.github.tvbox.osc.mobile.ext.zhuiju.settings

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.EventAvailable
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.github.tvbox.osc.mobile.ext.zhuiju.data.ZhuijuFollowStore
import com.github.tvbox.osc.mobile.ext.zhuiju.data.ZhuijuMeta
import com.github.tvbox.osc.mobile.ui.settings.SettingsGroup
import com.github.tvbox.osc.mobile.ui.settings.SettingsPage
import com.github.tvbox.osc.mobile.ui.settings.SettingsRow
import com.github.tvbox.osc.mobile.ui.settings.SettingsTint

/**
 * 设置 → 追更与剧评：追更与观看进度只保存在本机，资料与排期来自 TMDB。
 */
@Composable
fun ZhuijuSettingsScreen(onBack: () -> Unit) {
    val follows by ZhuijuFollowStore.follows.collectAsStateWithLifecycle()
    val refreshing by ZhuijuMeta.refreshing.collectAsStateWithLifecycle()

    SettingsPage(title = "追更与剧评", onBack = onBack) {
        SettingsGroup(
            "本机追更",
            footer = "追更和看到哪一集只保存在这台设备上；备份恢复会带上本机追更记录。",
        ) {
            SettingsRow(
                title = "正在追更",
                icon = Icons.Rounded.EventAvailable,
                iconColor = SettingsTint.Red,
                value = "${follows.size} 部",
            )
            SettingsRow(
                title = "刷新资料与排期",
                icon = Icons.Rounded.Refresh,
                iconColor = SettingsTint.Green,
                subtitle = "从 TMDB 重新拉取剧名、海报与播出日期",
                value = if (refreshing) "刷新中" else "",
                enabled = !refreshing,
                divider = false,
                onClick = { ZhuijuMeta.requestRefresh(force = true) },
            )
        }
    }
}
