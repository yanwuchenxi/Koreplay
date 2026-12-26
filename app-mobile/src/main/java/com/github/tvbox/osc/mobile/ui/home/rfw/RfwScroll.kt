package com.github.tvbox.osc.mobile.ui.home.rfw

import com.github.tvbox.osc.mobile.ui.home.refreshEntrance
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import kotlin.math.max
import kotlin.math.roundToInt
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import com.github.tvbox.osc.mobile.ui.home.centerLazyItem

/** 宿主给 PeekStickyGrid 的回调：滚到底部附近加载下一页、共享滚动状态 */
class RfwScrollHost(
    val onNearEnd: () -> Unit = {},
    val gridState: LazyListState? = null,
    /** 当前选中分类 id：主题横向分类行（子项带 selectType 事件）据此把选中胶囊滚到中央 */
    val selectedTypeId: String = "",
)

val LocalRfwScrollHost = compositionLocalOf { RfwScrollHost() }

/**
 * 刷新完成后的入场进度（0 → 1，到 1 就是静止）。宿主在每次刷新结束时从 0 播一遍，
 * PeekStickyGrid 的网格按行依次淡入上浮 —— 数据没变时用户也能看到「刷新过了」。
 */
val LocalRfwRefreshPulse = compositionLocalOf<androidx.compose.runtime.State<Float>?> { null }

/** 视口：Flutter 的 RenderViewport 总是占满父约束（biggest） */
private fun Modifier.viewportFill(): Modifier = layout { m, c ->
    val w = if (c.hasBoundedWidth) c.maxWidth else c.minWidth
    val h = if (c.hasBoundedHeight) c.maxHeight else c.minHeight
    val p = m.measure(Constraints.fixed(w, h))
    layout(w, h) { p.place(0, 0) }
}

/** 子树里 selectType 事件的 typeId（主题分类胶囊的标记）；没有返回 null */
private fun selectTypeIdOf(e: RfwElement, depth: Int = 0): String? {
    if (depth > 12) return null
    for (v in e.args.values) {
        when (v) {
            is RfwEvent -> if (v.name == "selectType") (v.arguments["typeId"] as? String)?.let { return it }
            is RfwElement -> selectTypeIdOf(v, depth + 1)?.let { return it }
            is List<*> -> for (item in v) if (item is RfwElement) selectTypeIdOf(item, depth + 1)?.let { return it }
            is Map<*, *> -> for (item in v.values) if (item is RfwElement) selectTypeIdOf(item, depth + 1)?.let { return it }
        }
    }
    return null
}

/**
 * ListView.builder：SliverList 给每个子节点的约束是“交叉轴紧、主轴无界”。
 * Compose 的 LazyRow 给的交叉轴是松的（0..max），横向分类栏里的胶囊会因此变矮、文字位置也跟着变，
 * 所以每一项都包一层强制交叉轴紧约束。
 */
@Composable
internal fun RfwListView(e: RfwElement, modifier: Modifier) {
    val horizontal = e.string("scrollDirection") == "horizontal"
    val reverse = e.bool("reverse") == true
    val shrinkWrap = e.bool("shrinkWrap") == true
    val explicit = RfwArgs.edgeInsets(e.args["padding"])
    val media = LocalRfwMediaPadding.current
    val padding = explicit ?: if (horizontal) REdges(media.left, 0f, media.right, 0f) else REdges(0f, media.top, 0f, media.bottom)
    val innerMedia = if (explicit != null) media
    else if (horizontal) media.copy(left = 0f, right = 0f) else media.copy(top = 0f, bottom = 0f)
    val itemExtent = e.double("itemExtent")?.toFloat()
    val children = e.children()
    val density = LocalDensity.current
    // 横向分类行同步滚动：子项带 selectType 事件即分类胶囊行，选中变化（点选/左右滑切分类）
    // 时把选中胶囊滚到行中央，与经典/现代 CategoryBar 同口径。此前 DIY 行无滚动状态、从不跟随。
    val hostSelectedTypeId = LocalRfwScrollHost.current.selectedTypeId
    val categoryTypeIds = if (horizontal) children.map { selectTypeIdOf(it) } else emptyList()
    val isCategoryRow = categoryTypeIds.any { it != null }
    val selectedIndex = if (isCategoryRow) categoryTypeIds.indexOf(hostSelectedTypeId) else -1

    CompositionLocalProvider(LocalRfwMediaPadding provides innerMedia) {
        BoxWithConstraints(modifier, propagateMinConstraints = true) {
            val mainBounded = if (horizontal) constraints.hasBoundedWidth else constraints.hasBoundedHeight
            val crossBounded = if (horizontal) constraints.hasBoundedHeight else constraints.hasBoundedWidth
            val contentPadding = PaddingValues(padding.left.dp, padding.top.dp, padding.right.dp, padding.bottom.dp)
            val itemTransform: androidx.compose.ui.unit.Density.(Constraints) -> Constraints = { c ->
                val ext = itemExtent?.let { px(it) }
                if (horizontal) fc(ext ?: 0, ext ?: INF, c.maxHeight.takeIf { it != INF } ?: 0, c.maxHeight)
                else fc(c.maxWidth.takeIf { it != INF } ?: 0, c.maxWidth, ext ?: 0, ext ?: INF)
            }
            if (mainBounded && crossBounded && !shrinkWrap) {
                if (horizontal) {
                    val rowState = rememberLazyListState()
                    var firstLayout by remember { mutableStateOf(true) }
                    LaunchedEffect(selectedIndex, children.size) {
                        if (selectedIndex < 0) return@LaunchedEffect
                        snapshotFlow { rowState.layoutInfo.totalItemsCount }.first { it > 0 }
                        if (firstLayout) {
                            firstLayout = false
                            rowState.scrollToItem(selectedIndex)
                        } else {
                            centerLazyItem(rowState, selectedIndex, animate = true)
                        }
                    }
                    LazyRow(Modifier.viewportFill(), state = rowState, contentPadding = contentPadding, reverseLayout = reverse, userScrollEnabled = !LocalRfwStatic.current) {
                        items(children.size) { i -> FForce(transform = itemTransform) { RfwNode(children[i]) } }
                    }
                } else {
                    LazyColumn(Modifier.viewportFill(), contentPadding = contentPadding, reverseLayout = reverse, userScrollEnabled = !LocalRfwStatic.current) {
                        items(children.size) { i -> FForce(transform = itemTransform) { RfwNode(children[i]) } }
                    }
                }
            } else {
                // shrinkWrap 或者放在无界方向里：Flutter 会报错，这里退化成按内容排开
                val scroll = rememberScrollState()
                val scrollMod = when {
                    !mainBounded -> Modifier
                    horizontal -> Modifier.horizontalScroll(scroll, reverseScrolling = reverse)
                    else -> Modifier.verticalScroll(scroll, reverseScrolling = reverse)
                }
                // shrinkWrap 分类行同样同步：记录各胶囊在内容中的位置，选中变化时滚到中央
                val itemPos = remember { mutableStateMapOf<Int, Pair<Int, Int>>() }
                var firstLayout by remember { mutableStateOf(true) }
                val viewportW = constraints.maxWidth
                LaunchedEffect(selectedIndex, children.size) {
                    if (selectedIndex < 0 || !mainBounded || viewportW == INF) return@LaunchedEffect
                    val (x, w) = snapshotFlow { itemPos[selectedIndex] }.first { it != null }!!
                    val target = (x + w / 2 - viewportW / 2).coerceIn(0, scroll.maxValue.coerceAtLeast(0))
                    if (firstLayout) {
                        firstLayout = false
                        scroll.scrollTo(target)
                    } else {
                        scroll.animateScrollTo(target)
                    }
                }
                Layout(
                    contents = children.mapIndexed { i, c ->
                        @Composable {
                            if (isCategoryRow) {
                                Box(Modifier.onGloballyPositioned { itemPos[i] = it.positionInParent().x.toInt() to it.size.width }) {
                                    RfwNode(c)
                                }
                            } else {
                                RfwNode(c)
                            }
                        }
                    },
                    modifier = Modifier.clipToBounds().then(scrollMod),
                ) { groups, c ->
                    val pl = with(density) { px(padding.left) }
                    val pt = with(density) { px(padding.top) }
                    val pr = with(density) { px(padding.right) }
                    val pb = with(density) { px(padding.bottom) }
                    val crossMax = if (horizontal) c.maxHeight else c.maxWidth
                    val crossInner = if (crossMax == INF) INF else max(0, crossMax - if (horizontal) pt + pb else pl + pr)
                    val ps = groups.mapNotNull { g ->
                        g.firstOrNull()?.measure(
                            if (horizontal) fc(0, INF, crossInner.takeIf { it != INF } ?: 0, crossInner)
                            else fc(crossInner.takeIf { it != INF } ?: 0, crossInner, 0, INF),
                        )
                    }
                    val main = ps.sumOf { if (horizontal) it.width else it.height } + if (horizontal) pl + pr else pt + pb
                    val cross = (ps.maxOfOrNull { if (horizontal) it.height else it.width } ?: 0) + if (horizontal) pt + pb else pl + pr
                    val w = if (horizontal) c.constrainW(main) else c.constrainW(if (crossMax == INF) cross else INF)
                    val h = if (horizontal) c.constrainH(if (crossMax == INF) cross else INF) else c.constrainH(main)
                    layout(w, h) {
                        var pos = if (horizontal) pl else pt
                        ps.forEach { p ->
                            if (horizontal) p.place(pos, pt) else p.place(pl, pos)
                            pos += if (horizontal) p.width else p.height
                        }
                    }
                }
            }
        }
    }
}

/** SingleChildScrollView：交叉轴沿用父约束，主轴无界 */
@Composable
internal fun RfwSingleChildScrollView(e: RfwElement, modifier: Modifier) {
    val horizontal = e.string("scrollDirection") == "horizontal"
    val reverse = e.bool("reverse") == true
    val padding = RfwArgs.edgeInsets(e.args["padding"]) ?: REdges.Zero
    val scroll = rememberScrollState()
    val m = modifier.clipToBounds().then(
        if (horizontal) Modifier.horizontalScroll(scroll, reverseScrolling = reverse)
        else Modifier.verticalScroll(scroll, reverseScrolling = reverse),
    )
    FProxy(m) { FPadding(padding, content = slot(e.child())) }
}

/** GridView.builder + SliverGridDelegateWithFixedCrossAxisCount / MaxCrossAxisExtent */
@Composable
internal fun RfwGridView(e: RfwElement, modifier: Modifier) {
    val delegate = e.map("gridDelegate")
    val type = delegate?.get("type") as? String
    val padding = RfwArgs.edgeInsets(e.args["padding"]) ?: REdges.Zero
    val mainSpacing = (RfwValues.strictDouble(delegate?.get("mainAxisSpacing")) ?: 0.0).toFloat()
    val crossSpacing = (RfwValues.strictDouble(delegate?.get("crossAxisSpacing")) ?: 0.0).toFloat()
    val ratio = (RfwValues.strictDouble(delegate?.get("childAspectRatio")) ?: 1.0).toFloat()
    val mainExtent = RfwValues.strictDouble(delegate?.get("mainAxisExtent"))?.toFloat()
    val children = e.children()
    BoxWithConstraints(modifier.viewportFill(), propagateMinConstraints = true) {
        val crossTotal = constraints.maxWidth / LocalDensity.current.density - padding.horizontal
        val count = if (type == "maxCrossAxisExtent") {
            val maxExtent = (RfwValues.strictDouble(delegate?.get("maxCrossAxisExtent")) ?: 200.0).toFloat()
            kotlin.math.ceil(crossTotal / (maxExtent + crossSpacing)).toInt().coerceAtLeast(1)
        } else {
            (RfwValues.strictLong(delegate?.get("crossAxisCount")) ?: 2L).toInt().coerceAtLeast(1)
        }
        val geometry = GridGeometry(count, ratio, mainSpacing, crossSpacing, padding.left, padding.right, mainExtent)
        LazyColumn(Modifier.fillViewport(), userScrollEnabled = !LocalRfwStatic.current) {
            item { FForce(transform = { c -> Constraints.fixed(c.maxWidth, px(padding.top)) }) {} }
            gridRows(children, geometry)
            item { FForce(transform = { c -> Constraints.fixed(c.maxWidth, px(padding.bottom)) }) {} }
        }
    }
}

private fun Modifier.fillViewport(): Modifier = viewportFill()

/** SliverGridDelegateWithFixedCrossAxisCount 的几何 */
internal data class GridGeometry(
    val columns: Int,
    val aspectRatio: Float,
    val mainSpacing: Float,
    val crossSpacing: Float,
    val paddingLeft: Float,
    val paddingRight: Float,
    val mainExtent: Float? = null,
)

/** 一行网格：每格紧约束 (childCrossExtent, childMainExtent)，行间距记在除最后一行外的行底 */
private fun androidx.compose.foundation.lazy.LazyListScope.gridRows(
    children: List<RfwElement>,
    g: GridGeometry,
    rowModifier: (Int) -> Modifier = { Modifier },
) {
    if (children.isEmpty()) return
    val rows = (children.size + g.columns - 1) / g.columns
    items(rows) { row ->
        val from = row * g.columns
        val to = minOf(children.size, from + g.columns)
        val cells = children.subList(from, to)
        GridRow(cells, g, isLast = row == rows - 1, rowModifier(row))
    }
}

@Composable
private fun GridRow(cells: List<RfwElement>, g: GridGeometry, isLast: Boolean, modifier: Modifier = Modifier) {
    Layout(contents = cells.map { c -> @Composable { RfwNode(c) } }, modifier = modifier) { groups, c ->
        val d = density
        val width = c.maxWidth
        val crossExtent = width / d - g.paddingLeft - g.paddingRight
        val childCross = ((crossExtent - g.crossSpacing * (g.columns - 1)) / g.columns).coerceAtLeast(0f)
        val childMain = g.mainExtent ?: (childCross / g.aspectRatio)
        val cw = (childCross * d).roundToInt()
        val ch = (childMain * d).roundToInt()
        val rowHeight = if (isLast) ch else (childMain * d + g.mainSpacing * d).roundToInt()
        val ps = groups.map { it.firstOrNull()?.measure(Constraints.fixed(cw, ch)) }
        layout(width, rowHeight) {
            ps.forEachIndexed { i, p ->
                val x = ((g.paddingLeft + i * (childCross + g.crossSpacing)) * d).roundToInt()
                p?.place(x, 0)
            }
        }
    }
}

/**
 * PeekStickyGrid：CustomScrollView[hero, 吸顶 header, section header, SliverGrid / SliverFillRemaining]。
 * 外层 Padding(viewPadding.top / bottom)：只缩进滚动前景，背景仍铺满系统栏下方。
 * 吸顶用 LazyColumn 的 stickyHeader，与 SliverPersistentHeader(pinned, min = max) 行为一致。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PeekStickyGrid(e: RfwElement, modifier: Modifier) {
    val heroHeight = (e.double("heroHeight") ?: 0.0).toFloat()
    val pinnedHeight = (e.double("pinnedHeight") ?: 54.0).toFloat()
    val sectionHeight = (e.double("sectionHeight") ?: 42.0).toFloat()
    val columns = (e.int("crossAxisCount") ?: 3).coerceAtLeast(1)
    // 竖版海报网格（ratio<1）：cell 里海报是 Expanded，标题改 3 行后旧主题 ratio 0.61 会把海报挤成横图；
    // 宿主钳到 ≤0.50 保海报接近 2:3。banner/list 的 ratio≥1 不受影响。
    val aspectRaw = (e.double("childAspectRatio") ?: 0.50).toFloat().takeIf { it > 0f } ?: 0.50f
    val aspect = if (aspectRaw < 1f) aspectRaw.coerceAtMost(0.50f) else aspectRaw
    val mainSpacing = (e.double("mainAxisSpacing") ?: 8.0).toFloat()
    val crossSpacing = (e.double("crossAxisSpacing") ?: 12.0).toFloat()
    val hPad = (e.double("horizontalPadding") ?: 16.0).toFloat()
    val bottomPad = (e.double("bottomPadding") ?: 90.0).toFloat()
    // 壳子扩展：
    //   heroHeight 小于 0 → 按内容自适应高度（筛选面板这种行数不固定的头部）
    //   topPadding      → 在系统栏之外再让出一段（主题自己画的悬浮顶栏）
    //   collapsedHeader / collapsedHeight → hero 滚出屏幕后，在顶部浮出的精简条（例如「电视剧 · 最热 ▾」）
    val topExtra = (e.double("topPadding") ?: 0.0).toFloat().coerceAtLeast(0f)
    val collapsed = e.child("collapsedHeader")
    val collapsedHeight = (e.double("collapsedHeight") ?: 44.0).toFloat()
    // 换筛选时列表先清空再重拉：空态撑满整屏，已经滚过头部的位置不会被弹回顶部
    val keepScroll = e.bool("keepScrollWhenEmpty") == true
    // 顶部下拉刷新：写了 onRefresh 才有；refreshing 一般绑 data.home.refreshing
    val refreshEvent = e.event("onRefresh")
    val refreshing = e.bool("refreshing") == true
    val refreshColor = RfwArgs.color(e.args["refreshColor"])
    val refreshBackground = RfwArgs.color(e.args["refreshBackground"])
    val dispatchEvent = rememberUpdatedState(LocalRfwEvents.current)
    val refreshEnabled = refreshEvent != null && !LocalRfwStatic.current && LocalRfwInspector.current == null
    val refreshPulse = LocalRfwRefreshPulse.current
    val hero = e.child("hero")
    val pinned = e.child("pinnedHeader")
    val section = e.child("sectionHeader")
    val empty = e.child("empty")
    val children = e.children()
    val view = LocalRfwViewPadding.current
    val host = LocalRfwScrollHost.current
    val state = host.gridState ?: rememberLazyListState()
    val geometry = GridGeometry(columns, aspect, mainSpacing, crossSpacing, hPad, hPad)
    val nearEnd = rememberUpdatedState(host.onNearEnd)
    val density = LocalDensity.current

    // 对齐宿主的 ScrollNotification：extentAfter < 360 时请求下一页
    LaunchedEffect(state, children.size) {
        snapshotFlow {
            val info = state.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull() ?: return@snapshotFlow Float.MAX_VALUE
            val avg = info.visibleItemsInfo.map { it.size }.average().toFloat().coerceAtLeast(1f)
            val remainingItems = (info.totalItemsCount - 1 - last.index).coerceAtLeast(0)
            val tail = (last.offset + last.size - info.viewportEndOffset).coerceAtLeast(0)
            (remainingItems * avg + tail) / density.density
        }.collect { after -> if (after < 360f) nearEnd.value() }
    }

    // 真沉浸：状态栏 inset 不再垫在滚动视口外（那样内容永远滚不到状态栏下、顶部割裂成一条），
    // 改作 LazyColumn 的 contentPadding——视口铺满全屏，内容滚动时从状态栏下透过，
    // sticky 吸顶栏仍停在 contentPadding 顶边（状态栏下方）。底部 inset 同理进 contentPadding。
    FPadding(REdges(0f, 0f, 0f, 0f), modifier) {
        BoxWithConstraints(propagateMinConstraints = true) {
            val viewportH = constraints.maxHeight
            RefreshWrap(refreshEnabled, refreshing, refreshColor, refreshBackground, { refreshEvent?.let(dispatchEvent.value) }) {
            val peekHaze = LocalRfwPeekHost.current.hazeState
            LazyColumn(
                Modifier.viewportFill()
                    // 网格层 z=0 源：吸顶胶囊抽到列表外 overlay 后是整页 z=1 源的后代，
                    // Behind 选这层（海报从胶囊下滚过时被折射/磨砂）
                    .then(if (peekHaze != null) Modifier.hazeSource(peekHaze, zIndex = 0f, key = "rfwGrid") else Modifier),
                state = state, userScrollEnabled = !LocalRfwStatic.current,
                contentPadding = PaddingValues(top = (view.top + topExtra).dp, bottom = view.bottom.dp),
            ) {
                if (heroHeight != 0f) {
                    item(key = "hero", contentType = "hero") {
                        if (heroHeight < 0f) {
                            FForce(transform = { c -> Constraints(c.maxWidth, c.maxWidth, 0, Constraints.Infinity) }) { RfwNode(hero) }
                        } else {
                            FForce(transform = { c -> Constraints.fixed(c.maxWidth, px(heroHeight)) }) { RfwNode(hero) }
                        }
                    }
                }
                // 吸顶栏本体抽到列表外 overlay（见下方）：留在 stickyHeader 里它是网格源的后代，
                // Haze Behind 永不选祖先源，PeekGlass 胶囊采不到海报。列表里只留等高占位保几何。
                item(key = "pinnedSpacer", contentType = "pinnedSpacer") {
                    // 无 hero 时顶栏完全固定在视口顶（overlay y=0），占位只需 pinnedHeight：
                    // contentPadding 已让出状态栏，内容正好接在固定栏下方，滚动零位移。
                    val spacerH = if (heroHeight == 0f) pinnedHeight else pinnedHeight + view.top
                    FForce(transform = { c -> Constraints.fixed(c.maxWidth, px(spacerH)) }) {}
                }
                if (sectionHeight > 0f) {
                    item(key = "section", contentType = "section") {
                        FForce(transform = { c -> Constraints.fixed(c.maxWidth, px(sectionHeight)) }) { RfwNode(section) }
                    }
                }
                if (children.isEmpty()) {
                    item(key = "empty", contentType = "empty") {
                        FForce(transform = { c ->
                            val used = px(heroHeight.coerceAtLeast(0f)) + px(pinnedHeight) + px(sectionHeight.coerceAtLeast(0f))
                            val fill = if (keepScroll) px(pinnedHeight) + px(sectionHeight.coerceAtLeast(0f)) else used
                            val remaining = if (viewportH == INF) 0 else max(0, viewportH - fill)
                            Constraints.fixed(c.maxWidth, remaining)
                        }) { RfwNode(empty) }
                    }
                } else {
                    item(key = "gridTop", contentType = "gap") {
                        FForce(transform = { c -> Constraints.fixed(c.maxWidth, px(9f)) }) {}
                    }
                    // 网格第一行在 LazyColumn 里的下标：hero、吸顶栏、分节栏、顶部间隙排在前面
                    val gridOffset = (if (heroHeight != 0f) 1 else 0) + 1 + (if (sectionHeight > 0f) 1 else 0) + 1
                    gridRows(children, geometry) { row ->
                        if (refreshPulse == null) Modifier
                        else Modifier.refreshEntrance(refreshPulse, gridOffset + row, state)
                    }
                    item(key = "gridBottom", contentType = "gap") {
                        FForce(transform = { c -> Constraints.fixed(c.maxWidth, px(bottomPad)) }) {}
                    }
                }
            }
            }
            // 吸顶栏 overlay：Y 跟随占位 item，滚到视口顶（0）后钉住，与原 stickyHeader 几何一致；
            // 内层 padding(top=view.top) 同原实现，顶栏不滑进状态栏。
            if (pinned != null) {
                val dragScope = rememberCoroutineScope()
                val pinnedY by remember(state, heroHeight, view.top, topExtra) {
                    derivedStateOf {
                        val info = state.layoutInfo
                        val spacer = info.visibleItemsInfo.firstOrNull { it.key == "pinnedSpacer" }
                        when {
                            // 无 hero：顶栏+分类行完全固定悬浮，不随滚动位移（旧实现会先上滑一个状态栏高度）
                            heroHeight == 0f -> 0
                            spacer != null -> max(0, spacer.offset)
                            // 占位已滚出（firstVisible 在其后）→ 钉在顶
                            state.firstVisibleItemIndex > if (heroHeight != 0f) 1 else 0 -> 0
                            // hero 还没滚完、占位在折叠线下：按 hero 剩余高度推算
                            heroHeight > 0f -> with(density) {
                                ((view.top + topExtra + heroHeight).dp.roundToPx() - state.firstVisibleItemScrollOffset)
                                    .coerceAtLeast(0)
                            }
                            else -> 0
                        }
                    }
                }
                // 外层 fillMaxSize 只为隔离 BoxWithConstraints 传下的整屏最小约束，
                // 本身无指针修饰、不挡下层触摸；真正占位/拦截的只有内层吸顶栏高度
                Box(Modifier.fillMaxSize()) {
                Box(
                    Modifier
                        .offset { IntOffset(0, pinnedY) }
                        .fillMaxWidth()
                        .height((pinnedHeight + view.top).dp)
                        // overlay 不在 LazyColumn 里：竖拖转发给列表滚动（原 stickyHeader 可拖滚），
                        // 横向分类行手势不受影响（只认竖向拖动），点按照常
                        .pointerInput(state) {
                            detectVerticalDragGestures { change, dragAmount ->
                                change.consume()
                                dragScope.launch { state.scrollBy(-dragAmount) }
                            }
                        },
                    propagateMinConstraints = true,
                ) {
                    CompositionLocalProvider(LocalRfwMediaPadding provides REdges.Zero) {
                        FForce(transform = { c -> Constraints.fixed(c.maxWidth, px(pinnedHeight + view.top)) }) {
                            Box(
                                Modifier.fillMaxSize().padding(top = view.top.dp),
                                propagateMinConstraints = true,
                            ) { RfwNode(pinned) }
                        }
                    }
                }
                }
            }
            if (collapsed != null && heroHeight != 0f) {
                val show by remember(state) { derivedStateOf { state.firstVisibleItemIndex > 0 } }
                // 外层 BoxWithConstraints 会把最小高度传给子节点，直接放会被撑满整屏再居中（之前就是浮在屏幕中间）
                androidx.compose.foundation.layout.Box(Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.TopCenter) {
                androidx.compose.animation.AnimatedVisibility(
                    visible = show,
                    enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(180)) +
                        androidx.compose.animation.slideInVertically(androidx.compose.animation.core.tween(220)) { -it / 2 },
                    exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(160)),
                ) {
                    CompositionLocalProvider(LocalRfwMediaPadding provides REdges.Zero) {
                        FForce(transform = { c -> Constraints.fixed(c.maxWidth, px(collapsedHeight)) }) { RfwNode(collapsed) }
                    }
                }
                }
            }
        }
    }
}


/** 下拉刷新外壳：不开就原样放内容 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun RefreshWrap(
    enabled: Boolean,
    refreshing: Boolean,
    color: androidx.compose.ui.graphics.Color?,
    background: androidx.compose.ui.graphics.Color?,
    onRefresh: () -> Unit,
    content: @Composable () -> Unit,
) {
    if (!enabled) {
        content()
        return
    }
    val ptr = androidx.compose.material3.pulltorefresh.rememberPullToRefreshState()
    androidx.compose.material3.pulltorefresh.PullToRefreshBox(
        isRefreshing = refreshing,
        onRefresh = onRefresh,
        state = ptr,
        modifier = Modifier.fillMaxSize(),
        indicator = {
            androidx.compose.material3.pulltorefresh.PullToRefreshDefaults.Indicator(
                state = ptr,
                isRefreshing = refreshing,
                modifier = Modifier.align(androidx.compose.ui.Alignment.TopCenter),
                containerColor = background ?: androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerHigh,
                color = color ?: androidx.compose.material3.MaterialTheme.colorScheme.primary,
            )
        },
    ) { content() }
}
