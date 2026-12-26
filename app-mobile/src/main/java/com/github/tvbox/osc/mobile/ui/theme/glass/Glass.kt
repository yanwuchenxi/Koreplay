package com.github.tvbox.osc.mobile.ui.theme.glass

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.github.tvbox.osc.mobile.ui.theme.GlassBase
import com.github.tvbox.osc.mobile.ui.theme.isDark
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeSourceSelection
import dev.chrisbanes.haze.HazePerformanceMode
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.blur.HazeBlurStyle
import dev.chrisbanes.haze.blur.HazeColorEffect
import dev.chrisbanes.haze.blur.hazeBlur
import dev.chrisbanes.haze.glass.GlassStyle
import dev.chrisbanes.haze.glass.RefractionProfile
import dev.chrisbanes.haze.glass.hazeGlass

/**
 * 首页滚动列表的 Haze 源 key（zIndex=0）。顶栏/分类胶囊是 MobileRoot 内容层
 * （zIndex=1 源）的后代：Haze 默认 Behind 选择永不选同状态祖先源，只选更低 z 的源，
 * 所以胶囊必须靠这层列表源采样；底部导航在内容层之外，采样时排除它防与内容层重复叠画。
 */
const val HazeHomeListKey = "homeList"

/** 环境渐变源 key（zIndex=-1）：胶囊下方无海报时也有可折射的底 */
const val HazeAmbientKey = "ambient"

internal fun backdropInput(hazeState: HazeState, excludeHomeList: Boolean): HazeInput =
    if (!excludeHomeList) HazeInput.Backdrop(hazeState)
    else HazeInput.Backdrop(
        HazeInput.Sources(hazeState, selection = HazeSourceSelection.Behind.where { it.key != HazeHomeListKey }),
    )

/**
 * 与底部导航 NavGlassSurface 完全同参数的液态玻璃样式（单一事实源）：
 * frost 不设下限——用户 frost=0 时底栏 blur=0/depth=0 是清透镜，
 * 顶栏/分类胶囊此前 frost 下限 0.45/blur sigma18 把海报糊成白雾（Li 实测）。
 */
internal fun navGlassStyle(
    glass: com.github.tvbox.osc.mobile.ui.theme.NavGlass,
    shape: RoundedCornerShape,
    tint: Color,
    light: Boolean,
): dev.chrisbanes.haze.glass.GlassStyle {
    val radians = Math.toRadians(glass.lightAngle.toDouble())
    return GlassStyle.regular.then {
        shape(shape)
        optics(
            refractionStrength = glass.refraction,
            refractionHeightFraction = 0.05f + glass.thickness * 0.7f,
            refractionDisplacement = (glass.thickness * 40f).dp,
            refractionProfile = RefractionProfile.Edge((1f + glass.edgeWidth * 28f).dp),
            depth = if (glass.frost > 0f) 1f else 0f,
            blurRadius = (glass.frost * 36f).dp,
            refractionDetailIntensity = glass.refraction * glass.edgeLight,
        )
        tint(tint)
        specularIntensity(glass.highlight)
        specularExponent(8f + glass.thickness * 32f)
        lightPosition(BiasAlignment(kotlin.math.cos(radians).toFloat(), kotlin.math.sin(radians).toFloat()))
        ambientResponse(glass.edgeLight * 0.5f)
        edgeSoftness((0.1f + glass.edgeWidth * 2f).dp)
        edgeShadow(Color.Black.copy(alpha = glass.innerShadow * 0.55f))
        chromaticAberrationStrength(glass.dispersion)
        contrast(if (light) 0.04f else 0.08f)
        whitePoint(if (light) 0.04f else -0.08f)
    }
}

/** 底栏 tint 公式：transmission=1/tintStrength=0.2 → alpha 0.2 */
internal fun navTintAlpha(glass: com.github.tvbox.osc.mobile.ui.theme.NavGlass): Float =
    (1f - glass.transmission * (1f - glass.tintStrength)).coerceIn(0f, 1f)

/**
 * 毛玻璃容器：只做高斯模糊，成本低，适合大面积背景。
 */
@Composable
fun GlassSurface(
    hazeState: HazeState,
    modifier: Modifier = Modifier,
    shape: RoundedCornerShape = RoundedCornerShape(24.dp),
    radius: Dp = 24.dp,
    tint: Color = GlassBase.copy(alpha = 0.72f),
    content: @Composable BoxScope.() -> Unit,
) = GlassSurface(hazeState, modifier, shape, radius, tint, excludeHomeList = false, content = content)

@Composable
internal fun GlassSurface(
    hazeState: HazeState,
    modifier: Modifier = Modifier,
    shape: RoundedCornerShape = RoundedCornerShape(24.dp),
    radius: Dp = 24.dp,
    tint: Color = GlassBase.copy(alpha = 0.72f),
    excludeHomeList: Boolean,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier = modifier
            .clip(shape)
            .hazeBlur(
                input = backdropInput(hazeState, excludeHomeList),
                style = HazeBlurStyle {
                    blurRadius(radius)
                    colorEffects(listOf(HazeColorEffect.tint(tint)))
                },
                performanceMode = HazePerformanceMode.Default,
            ),
        content = content,
    )
}

/**
 * 液态玻璃：折射驱动，边缘会弯折背景、带高光与色散。
 *
 * 深色底上的关键和浅色不同：玻璃要比背景**更暗**才有浮层感，
 * 所以 tint 用低透明度近黑，specular 和 ambientResponse 都要压住，否则整片发灰。
 *
 * Haze 2.0.1 的折射着色器只在 Android 13+（API 33）跑；更低版本它的兜底只画色调、高光和边，
 * **完全不模糊**，看上去就是一片透明。所以 13 以下这里改走 [hazeBlur] 真磨砂，
 * 再手绘玻璃的上缘高光、渐变描边和底部压暗，观感仍是一块有厚度的玻璃。
 * 成本明显高于 [GlassSurface]，同屏控制在 1-2 个。
 */
@Composable
fun LiquidGlass(
    hazeState: HazeState,
    modifier: Modifier = Modifier,
    shape: RoundedCornerShape = RoundedCornerShape(28.dp),
    tint: Color = GlassBase.copy(alpha = 0.32f),
    specularIntensity: Float = 0.18f,
    chromaticAberration: Float = 0.12f,
    ambientResponse: Float = 0.18f,
    interactionSource: InteractionSource? = null,
    /** 浅色玻璃（白玻璃深图标）还是深色玻璃，决定手绘高光的强弱 */
    light: Boolean = tint.luminance() > 0.5f,
    content: @Composable BoxScope.() -> Unit,
) = LiquidGlass(hazeState, modifier, shape, tint, specularIntensity, chromaticAberration,
    ambientResponse, interactionSource, light, excludeHomeList = false, content = content)

@Composable
internal fun LiquidGlass(
    hazeState: HazeState,
    modifier: Modifier = Modifier,
    shape: RoundedCornerShape = RoundedCornerShape(28.dp),
    tint: Color = GlassBase.copy(alpha = 0.32f),
    specularIntensity: Float = 0.18f,
    chromaticAberration: Float = 0.12f,
    ambientResponse: Float = 0.18f,
    interactionSource: InteractionSource? = null,
    light: Boolean = tint.luminance() > 0.5f,
    excludeHomeList: Boolean,
    content: @Composable BoxScope.() -> Unit,
) {
    val refraction = android.os.Build.VERSION.SDK_INT >= 33
    val navGlass = com.github.tvbox.osc.mobile.ui.theme.LocalThemeConfig.current.navigation.glass
    val material = if (refraction) {
        Modifier.hazeGlass(
            input = backdropInput(hazeState, excludeHomeList),
            style = navGlassStyle(navGlass, shape, tint, light),
            performanceMode = HazePerformanceMode.Default,
            interactionSource = interactionSource,
        )
    } else {
        Modifier.hazeBlur(
            input = backdropInput(hazeState, excludeHomeList),
            style = HazeBlurStyle {
                blurRadius((navGlass.frost * 36f).dp)
                colorEffects(listOf(HazeColorEffect.tint(tint)))
            },
            performanceMode = HazePerformanceMode.Default,
        )
    }
    Box(
        modifier = modifier
            .clip(shape)
            .then(material)
            .drawWithContent {
                drawContent()
                // 手绘玻璃感：上缘一道柔光、底部轻压暗、渐变描边（上亮下暗），两条路径都画，折射版上更立体
                val stroke = (0.4f + navGlass.edgeWidth * 2f).dp.toPx()
                val outline = shape.createOutline(size, layoutDirection, this)
                drawRect(
                    Brush.verticalGradient(
                        0f to Color.White.copy(alpha = navGlass.highlight * if (light) 0.22f else 0.12f),
                        0.42f to Color.Transparent,
                        1f to Color.Black.copy(alpha = navGlass.innerShadow * 0.22f),
                    ),
                )
                drawOutline(
                    outline,
                    Brush.verticalGradient(
                        listOf(
                            Color.White.copy(alpha = navGlass.edgeLight * if (light) 0.8f else 0.45f),
                            Color.Black.copy(alpha = navGlass.innerShadow * 0.4f),
                        ),
                    ),
                    style = Stroke(width = stroke),
                )
            },
        content = content,
    )
}

/** 根部提供的 Haze 源（MobileRoot 内容层）；悬浮玻璃层据此采样背景，无源时降级轻量玻璃 */
val LocalHazeState = androidx.compose.runtime.compositionLocalOf<HazeState?> { null }

/**
 * 轻量玻璃（列表卡片/分组/搜索框用）：半透明渐变填充 + 上缘高光 + 渐变描边 + 底部压暗，
 * 不做实时模糊/折射，同屏几十个也不掉帧。参数跟随主题导航 glass 配置（tint/highlight/edgeLight）。
 * 非玻璃模式（经典风格/开关关）时只画 [fallback] 实色，行为与原来一致。
 */
@Composable
fun Modifier.lightGlass(
    shape: RoundedCornerShape = RoundedCornerShape(16.dp),
    fallback: Color,
    tintAlpha: Float = 0.52f,
): Modifier {
    val config = com.github.tvbox.osc.mobile.ui.theme.LocalThemeConfig.current
    val scheme = androidx.compose.material3.MaterialTheme.colorScheme
    if (config.uiStyle != com.github.tvbox.osc.mobile.ui.theme.UiStyle.MODERN || !config.glassUi) {
        return this.clip(shape).background(fallback, shape)
    }
    val glass = config.navigation.glass
    val dark = scheme.onSurface.luminance() > 0.5f
    val base = if (dark) Color(0xFF1C1C22) else Color.White
    val alpha = (tintAlpha * (0.95f + glass.tintStrength)).coerceIn(0.58f, 0.92f)
    val highlight = glass.highlight.coerceIn(0f, 1f)
    val edge = glass.edgeLight.coerceIn(0f, 1f)
    return this
        .clip(shape)
        .drawWithContent {
            drawRect(
                Brush.verticalGradient(
                    0f to base.copy(alpha = alpha),
                    0.55f to base.copy(alpha = alpha * 0.82f),
                    1f to base.copy(alpha = alpha * 0.68f),
                ),
            )
            drawContent()
            drawRect(
                Brush.verticalGradient(
                    0f to Color.White.copy(alpha = (if (dark) 0.10f else 0.38f) * (0.4f + highlight)),
                    0.38f to Color.Transparent,
                    1f to Color.Black.copy(alpha = if (dark) 0.16f else 0.045f),
                ),
            )
            val outline = shape.createOutline(size, layoutDirection, this)
            drawOutline(
                outline,
                Brush.verticalGradient(
                    listOf(
                        Color.White.copy(alpha = (if (dark) 0.30f else 0.75f) * (0.35f + edge)),
                        Color.White.copy(alpha = if (dark) 0.07f else 0.22f),
                        Color.Black.copy(alpha = if (dark) 0.28f else 0.07f),
                    ),
                ),
                style = Stroke(width = 1.dp.toPx()),
            )
        }
}

/**
 * 悬浮层玻璃（顶栏/弹窗/底部面板）：有 Haze 源时走真液态玻璃折射（API33+）或磨砂，
 * 无源/非玻璃模式降级 [lightGlass]。同屏悬浮层数量有限，成本可控。
 */
@Composable
fun FloatingGlass(
    modifier: Modifier = Modifier,
    shape: RoundedCornerShape = RoundedCornerShape(24.dp),
    fallback: Color,
    content: @Composable BoxScope.() -> Unit,
) {
    val config = com.github.tvbox.osc.mobile.ui.theme.LocalThemeConfig.current
    val hazeState = LocalHazeState.current
    val glassOn = config.uiStyle == com.github.tvbox.osc.mobile.ui.theme.UiStyle.MODERN && config.glassUi
    if (glassOn && hazeState != null) {
        val dark = androidx.compose.material3.MaterialTheme.colorScheme.onSurface.luminance() > 0.5f
        LiquidGlass(
            hazeState = hazeState,
            modifier = modifier,
            shape = shape,
            // tint 与底部导航同公式（transmission=1/tintStrength=0.2 → alpha 0.2）；
            // 之前 0.68 白色把折射/磨砂全盖住，看着就是白实色胶囊（Li 实测）
            tint = (if (dark) Color(0xFF141419) else Color.White)
                .copy(alpha = navTintAlpha(config.navigation.glass)),
            specularIntensity = config.navigation.glass.highlight,
            chromaticAberration = config.navigation.glass.dispersion,
            ambientResponse = config.navigation.glass.edgeLight * 0.5f,
            light = !dark,
            content = content,
        )
    } else {
        Box(modifier = modifier.lightGlass(shape, fallback), content = content)
    }
}

/**
 * 玻璃模式的环境背景：强调色光晕渐变铺满全屏（含状态栏/导航栏下），
 * 玻璃表面透出这层才有折射/通透感；非玻璃模式画主题实色背景。
 * 放在应用根部、所有页面之下。
 */
@Composable
fun AmbientGlassBackground(modifier: Modifier = Modifier) {
    val config = com.github.tvbox.osc.mobile.ui.theme.LocalThemeConfig.current
    val scheme = androidx.compose.material3.MaterialTheme.colorScheme
    val tones = com.github.tvbox.osc.mobile.ui.theme.LocalAccentTones.current
    val dark = config.isDark()
    val glassOn = config.uiStyle == com.github.tvbox.osc.mobile.ui.theme.UiStyle.MODERN && config.glassUi
    Box(
        modifier = modifier.drawWithContent {
            if (!glassOn) {
                drawRect(if (dark) Color(0xFF101014) else Color(0xFFF5F5F7))
                return@drawWithContent
            }
            val canvas = if (dark) Color(0xFF0D0D12) else Color(0xFFF2F3F8)
            val accent = if (dark) tones.dark else tones.light
            drawRect(canvas)
            // 左上强调色光晕 + 右下次级光晕 + 顶部微光，状态栏下也能看到渐变（沉浸感来源）
            drawRect(
                Brush.radialGradient(
                    colors = listOf(accent.copy(alpha = if (dark) 0.34f else 0.20f), Color.Transparent),
                    center = androidx.compose.ui.geometry.Offset(size.width * 0.12f, -size.height * 0.06f),
                    radius = size.width * 1.05f,
                ),
            )
            drawRect(
                Brush.radialGradient(
                    colors = listOf(accent.copy(alpha = if (dark) 0.20f else 0.12f), Color.Transparent),
                    center = androidx.compose.ui.geometry.Offset(size.width * 1.02f, size.height * 0.92f),
                    radius = size.width * 1.15f,
                ),
            )
            drawRect(
                Brush.verticalGradient(
                    // 顶部微光要摊长摊淡：太浓太短会在状态栏下形成与页面割裂的浅色条
                    0f to Color.White.copy(alpha = if (dark) 0.03f else 0.07f),
                    0.38f to Color.Transparent,
                    1f to Color.Black.copy(alpha = if (dark) 0.18f else 0.03f),
                ),
            )
        },
    )
}

/**
 * 页面级不透明画布色：玻璃模式 scheme.background 是透明的（露出环境渐变），
 * 但整页/覆盖层根部必须自己铺不透明底，否则转场与 overlay 会透出底层页面文字。
 * 颜色与 AmbientGlassBackground 的 canvas 一致，视觉上仍是同一片环境底。
 */
@Composable
fun pageCanvasColor(): Color {
    val config = com.github.tvbox.osc.mobile.ui.theme.LocalThemeConfig.current
    val scheme = androidx.compose.material3.MaterialTheme.colorScheme
    if (scheme.background.alpha >= 0.99f) return scheme.background
    return if (config.isDark()) Color(0xFF0D0D12) else Color(0xFFF2F3F8)
}

/** 兼容桩：旧 UI 1.1.1 仍引用，遮罩已按 Li 要求移除，此处 no-op 保二进制兼容。 */
@Composable
fun StatusBarScrim(modifier: Modifier = Modifier) {
}
