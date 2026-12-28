package com.github.tvbox.osc.mobile.ui.home

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import com.github.tvbox.osc.mobile.data.HomeUiState
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * 首页列表滚动位置的会话级保存：按「站源 + 根分类 + 文件夹栈」记。
 * 文件夹下钻时列表会进加载态被卸载、返回时整层还原条目，
 * 没有这份记录滚动位置就丢了、总是回到顶部。经典/现代/DIY 三首页共用。
 */
internal object HomeScrollStore {
    private const val MAX_ENTRIES = 200
    private val positions = LinkedHashMap<String, Pair<Int, Int>>()

    fun get(key: String): Pair<Int, Int> = positions[key] ?: (0 to 0)

    fun put(key: String, index: Int, offset: Int) {
        positions.remove(key)
        positions[key] = index to offset
        while (positions.size > MAX_ENTRIES) {
            positions.remove(positions.keys.first())
        }
    }

    /** 当前列表上下文的 key：站源 + 根分类 + 文件夹栈 + 筛选 */
    fun keyOf(state: HomeUiState): String {
        val path = state.folderPath.ifEmpty { listOf(state.selectedTypeId) }
        val filters = state.selectedFilters.entries
            .sortedBy { it.key }
            .joinToString(",") { "${it.key}=${it.value}" }
        return state.sourceKey + "|" + path.joinToString("/") + "|" + filters
    }
}

/** 按 key 恢复初始位置、滚动时持续保存的网格状态（经典/现代首页、文件夹浏览页） */
@Composable
internal fun rememberHomeGridState(key: String, itemCount: Int): LazyGridState {
    val state = remember(key) {
        val (index, offset) = HomeScrollStore.get(key)
        LazyGridState(
            firstVisibleItemIndex = index.coerceIn(0, (itemCount - 1).coerceAtLeast(0)),
            firstVisibleItemScrollOffset = offset.coerceAtLeast(0),
        )
    }
    LaunchedEffect(state, key) {
        snapshotFlow { state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset }
            .distinctUntilChanged()
            .collect { (index, offset) -> HomeScrollStore.put(key, index, offset) }
    }
    return state
}

/** 按 key 恢复初始位置、滚动时持续保存的列表状态（DIY 主题网格） */
@Composable
internal fun rememberHomeListState(key: String): LazyListState {
    val state = remember(key) {
        val (index, offset) = HomeScrollStore.get(key)
        LazyListState(
            firstVisibleItemIndex = index.coerceAtLeast(0),
            firstVisibleItemScrollOffset = offset.coerceAtLeast(0),
        )
    }
    LaunchedEffect(state, key) {
        snapshotFlow { state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset }
            .distinctUntilChanged()
            .collect { (index, offset) -> HomeScrollStore.put(key, index, offset) }
    }
    return state
}
