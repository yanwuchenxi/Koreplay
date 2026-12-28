@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.github.tvbox.osc.mobile.ui.modern

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsIgnoringVisibility
import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.Spacer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import com.github.tvbox.osc.mobile.data.HomeUiState
import com.github.tvbox.osc.mobile.ui.adaptive.tabContentPadding
import com.github.tvbox.osc.mobile.data.LoadPhase
import com.github.tvbox.osc.mobile.data.VodItem

/** 现代首页头部（不含状态栏）：单行 logo · 站源名 · 推送/搜索/历史/收藏 */
private val HeaderHeight = 52.dp

/**
 * 现代首页：单行头部 logo · 站源名 · 推送/搜索/历史/收藏（下滑收起、上滑展开），胶囊分类页签，
 * 骨架屏加载，弹窗全部换成底部面板。参数与经典首页一一对应，行为不变。
 */
@Composable
fun ModernHomeScreen(
    state: HomeUiState,
    onRetry: () -> Unit,
    onGoSettings: () -> Unit,
    onOpenApi: () -> Unit,
    onRefreshApi: () -> Unit,
    onFolderBack: () -> Unit,
    onOpenDetail: (VodItem) -> Unit,
    onItemLongPress: (VodItem) -> Unit,
    onSelectCategory: (String) -> Unit,
    onSelectFilter: (String, String) -> Unit,
    onToggleFilters: () -> Unit,
    onCycleStyle: () -> Unit,
    onLoadMore: () -> Unit,
    onRefresh: () -> Unit,
    onSwitchSite: (String) -> Unit,
    onReorderSites: (List<String>) -> Unit = {},
    onPinSite: (String) -> Unit = {},
    onDeleteSite: (String, () -> Unit) -> Unit = { _, _ -> },
    onSearch: () -> Unit,
    onPush: () -> Unit,
    onHistory: () -> Unit,
    onFavorite: () -> Unit,
) {
    val palette = modernPalette()
    val haptic = LocalHapticFeedback.current
    var showSites by remember { mutableStateOf(false) }
    var showCategories by remember { mutableStateOf(false) }
    var scrolled by remember { mutableStateOf(false) }
    val statusTop = WindowInsets.statusBarsIgnoringVisibility.asPaddingValues().calculateTopPadding()

    // 顶栏+分类行 sticky 悬浮固定：内容全屏滚动、从玻璃栏下透过，不再下滑收起
    Box(
        Modifier
            .fillMaxSize()
            .background(palette.canvas)
            .tabContentPadding(ignoreVisibility = true),
    ) {
        val body = Modifier.fillMaxSize()
        when (state.phase) {
            LoadPhase.Loading -> HomeSkeleton(body, withCategories = true)

            LoadPhase.NeedApi -> Box(body, contentAlignment = Alignment.Center) {
                ModernEmpty(
                    icon = ModernIcons.Tv,
                    title = "还没有配置接口",
                    message = "去设置里填入一个 TVBox 接口地址就能开始",
                    actions = { ModernButton("去设置", onClick = onGoSettings) },
                )
            }

            LoadPhase.Error -> Box(body, contentAlignment = Alignment.Center) {
                ModernEmpty(
                    icon = ModernIcons.Refresh,
                    title = "接口加载失败",
                    message = state.message.ifBlank { "请检查网络或接口地址" },
                    actions = {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            ModernButton("重试", onClick = onRetry)
                            Row(
                                Modifier.padding(top = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                ModernButton("切换站源", onClick = { showSites = true }, prominent = false, height = 38.dp)
                                ModernButton("切换接口", onClick = onOpenApi, prominent = false, height = 38.dp)
                            }
                        }
                    },
                )
            }

            LoadPhase.Empty, LoadPhase.Ready -> ModernHomeBody(
                state = state,
                modifier = body,
                scrolled = scrolled,
                onSelectCategory = onSelectCategory,
                onSelectFilter = onSelectFilter,
                onToggleFilters = onToggleFilters,
                onCycleStyle = onCycleStyle,
                onLoadMore = onLoadMore,
                onRefresh = onRefresh,
                onOpenCategories = { showCategories = true },
                onOpenSites = { showSites = true },
                onFolderBack = onFolderBack,
                onOpenDetail = onOpenDetail,
                onItemLongPress = { item ->
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onItemLongPress(item)
                },
                onScroll = { atTop, _ -> scrolled = !atTop },
            )
        }

        Column(Modifier.fillMaxWidth()) {
            Spacer(Modifier.fillMaxWidth().height(statusTop))
            ModernHomeHeader(
                sourceName = state.sourceName,
                logoUrl = state.apiLogo,
                onLogoClick = onOpenApi,
                onLogoLongClick = onRefreshApi,
                onTitleClick = { showSites = true },
                onSearch = onSearch,
                onPush = onPush,
                onHistory = onHistory,
                onFavorite = onFavorite,
                height = HeaderHeight,
            )
        }
    }

    // 站源/分类弹窗：此前 showSites/showCategories 只置位没渲染，点站名没反应，
    // 切到无分类的空站源（如电视直播）后切不回点播站源
    if (showSites) {
        ModernSiteSheet(
            sites = state.sites,
            activeKey = state.sourceKey,
            canManage = state.canManageSites,
            onPick = { key ->
                showSites = false
                onSwitchSite(key)
            },
            onReorder = onReorderSites,
            onPin = onPinSite,
            onDelete = { key -> onDeleteSite(key) { showSites = false } },
            onDismiss = { showSites = false },
        )
    }
    if (showCategories) {
        ModernCategorySheet(
            classes = state.classes,
            selectedTypeId = state.selectedTypeId,
            onPick = { typeId ->
                showCategories = false
                if (typeId != state.selectedTypeId) onSelectCategory(typeId)
            },
            onDismiss = { showCategories = false },
        )
    }
}
