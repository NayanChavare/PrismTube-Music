/*
 * The glass rendering itself is Kyant0/backdrop (Apache-2.0), vendored at
 * [com.music.bitchord.ui.components.backdrop] — see that package for the
 * upstream attribution. This file is the integration glue, adapted from
 * EchoMusicApp/Echo-Music's GlassEffectConfig/Modifier.liquidGlass
 * (GPL-3.0), cut down from Echo's full per-component/vibrancy-slider config
 * to the single on/off switch BitChord exposes in Settings. It is used by the
 * floating nav bar and, while enabled, the app-wide floating top controls.
 */
package com.music.bitchord.ui.components

import android.os.Build
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.ui.theme.ArtworkPalette
import com.music.bitchord.ui.theme.LocalMaterialExpressive
import com.music.bitchord.ui.components.backdrop.Backdrop
import com.music.bitchord.ui.components.backdrop.BackdropEffectScope
import com.music.bitchord.ui.components.backdrop.backdrops.LayerBackdrop
import com.music.bitchord.ui.components.backdrop.drawBackdrop
import com.music.bitchord.ui.components.backdrop.effects.blur
import com.music.bitchord.ui.components.backdrop.effects.colorControls
import com.music.bitchord.ui.components.backdrop.effects.lens
import com.music.bitchord.ui.components.backdrop.highlight.Highlight
import com.music.bitchord.ui.components.backdrop.highlight.HighlightElement
import com.music.bitchord.ui.components.backdrop.internal.ShapeProvider
import com.music.bitchord.ui.components.backdrop.shadow.Shadow
import androidx.compose.ui.unit.dp

/**
 * Optional artwork-matched glass tint palette provided while an album,
 * playlist, artist page, or the Now Playing player is visible. Null everywhere
 * else so Material You 3 Expressive uses the system wallpaper palette.
 */
@Immutable
data class GlassTintOverride(
    val tint: Color,
    val indicator: Color,
    val edge: Color,
    val menuFill: Color,
    val menuPressed: Color,
    val onTint: Color? = null,
)

val LocalGlassTintOverride = compositionLocalOf<GlassTintOverride?> { null }

/**
 * Produces a smoothly animated [GlassTintOverride] for artwork-coloured
 * surfaces (artist, album, playlist pages and the player submenu).
 *
 * When [palette] is null, seamlessly interpolates back to the active Material
 * You 3 Expressive wallpaper tint (or default dark/light glass) so leaving a
 * detail page never snaps colors.
 */
@Composable
fun rememberSeamlessGlassTint(
    palette: ArtworkPalette?,
    reduceMotion: Boolean = false,
): GlassTintOverride {
    val scheme = MaterialTheme.colorScheme
    val expressive = LocalMaterialExpressive.current
    val isLight = scheme.surface.luminance() > 0.5f

    val baseTint = when {
        expressive -> expressiveGlassTint()
        isLight -> Color(0xFFFAFAFA)
        else -> Color(0xFF121212)
    }
    val baseIndicator = when {
        expressive && isLight -> scheme.primaryContainer.copy(alpha = 0.88f)
        expressive -> lerp(scheme.primaryContainer, scheme.primary, 0.28f).copy(alpha = 0.58f)
        isLight -> Color.White.copy(alpha = 0.50f)
        else -> Color.White.copy(alpha = DARK_INDICATOR_OPACITY)
    }
    val baseEdge = when {
        expressive -> lerp(
            scheme.onPrimaryContainer.copy(alpha = 0.10f),
            scheme.primary.copy(alpha = 0.20f),
            0.45f,
        )
        else -> GLASS_EDGE_COLOR
    }
    val baseMenuFill = when {
        expressive && isLight -> lerp(scheme.surfaceContainerLowest, scheme.primaryContainer, 0.42f)
        expressive -> lerp(scheme.surfaceContainer, scheme.primaryContainer, 0.28f)
        isLight -> Color(0xFFF6F6F7)
        else -> Color(0xFF1C1C1E)
    }
    val baseMenuPressed = when {
        expressive -> scheme.primary.copy(alpha = if (isLight) 0.14f else 0.18f)
        isLight -> Color.Black.copy(alpha = 0.07f)
        else -> Color.White.copy(alpha = 0.10f)
    }

    val targetTint = if (palette != null) {
        if (isLight) {
            lerp(palette.wash, Color.White, 0.30f)
        } else {
            lerp(palette.elevated, palette.accent, 0.12f)
        }
    } else {
        baseTint
    }
    val targetIndicator = if (palette != null) {
        if (isLight) {
            lerp(palette.accent, Color.White, 0.55f).copy(alpha = 0.72f)
        } else {
            lerp(palette.elevated, palette.accent, 0.30f).copy(alpha = 0.62f)
        }
    } else {
        baseIndicator
    }
    val targetEdge = if (palette != null) {
        lerp(
            if (isLight) Color.Black.copy(alpha = 0.10f) else Color.White.copy(alpha = 0.16f),
            palette.accent.copy(alpha = 0.34f),
            0.45f,
        )
    } else {
        baseEdge
    }
    val targetMenuFill = if (palette != null) {
        if (isLight) {
            lerp(palette.wash, Color.White, 0.24f)
        } else {
            lerp(palette.background, palette.elevated, 0.62f)
        }
    } else {
        baseMenuFill
    }
    val targetMenuPressed = if (palette != null) {
        palette.accent.copy(alpha = if (isLight) 0.14f else 0.20f)
    } else {
        baseMenuPressed
    }
    val targetOnTint = palette?.onBackground ?: if (isLight) Color(0xFF1A1A1A) else scheme.onSurface

    // Entering a detail/player page: `palette` is already smoothly animated
    // (or snapped when cached) inside `rememberArtworkPalette`, so follow it
    // immediately to avoid double-lagging behind the page background.
    // Leaving back to `palette == null`: animate smoothly back to the base
    // theme glass tint.
    val spec = if (reduceMotion || palette != null) {
        snap<Color>()
    } else {
        tween<Color>(durationMillis = 260, easing = FastOutSlowInEasing)
    }
    val tint by animateColorAsState(targetTint, spec, label = "glassTint")
    val indicator by animateColorAsState(targetIndicator, spec, label = "glassIndicator")
    val edge by animateColorAsState(targetEdge, spec, label = "glassEdge")
    val menuFill by animateColorAsState(targetMenuFill, spec, label = "glassMenuFill")
    val menuPressed by animateColorAsState(targetMenuPressed, spec, label = "glassMenuPressed")
    val onTint by animateColorAsState(targetOnTint, spec, label = "glassOnTint")

    return GlassTintOverride(
        tint = tint,
        indicator = indicator,
        edge = edge,
        menuFill = menuFill,
        menuPressed = menuPressed,
        onTint = onTint,
    )
}

/** Whether the liquid glass nav bar is turned on — see [AppSettings.liquidGlass]. */
val LocalLiquidGlassEnabled = staticCompositionLocalOf { false }

/** The backdrop content (app UI) that a liquid glass surface samples from. */
val LocalAppBackdrop = staticCompositionLocalOf<Backdrop> { error("No AppBackdrop provided") }

/**
 * Where a [liquidGlass] surface composed under it also records the glass it
 * draws — the sampled, blurred and tinted backdrop, without its rim or shadow —
 * so a lens above it can refract that surface rather than the page behind it.
 * The tab bar's travelling selection pill is the one reader; see
 * [com.music.bitchord.ui.components.floatingtabbar.GlassSelectionPill].
 */
internal val LocalGlassExport = compositionLocalOf<LayerBackdrop?> { null }

/**
 * The backdrop blur pipeline requires [android.graphics.RenderEffect] on a
 * [android.graphics.RenderNode], available from Android 12 (API 31).
 */
fun isGlassSupported(sdkInt: Int = Build.VERSION.SDK_INT): Boolean = sdkInt >= Build.VERSION_CODES.S

/** Apple-matched defaults (Echo's GlassEffectConfig()), fixed rather than user sliders. */
private const val VIBRANCY = 1f
private const val EXPRESSIVE_VIBRANCY = 1.25f
private const val BLUR_RADIUS_DP = 34f
private const val LENS_HEIGHT = 0.5f
private const val LENS_AMOUNT = 0.5f
private const val EXPRESSIVE_LENS_HEIGHT = 0.22f
private const val EXPRESSIVE_LENS_AMOUNT = 0.22f
private const val LENS_MAX_DP = 48f
private const val SURFACE_OPACITY = 0.42f
private const val EXPRESSIVE_SURFACE_OPACITY_DARK = 0.56f
private const val EXPRESSIVE_SURFACE_OPACITY_LIGHT = 0.72f

/**
 * Resolution fraction the glass surface records and processes its backdrop at.
 *
 * A third, which is what Echo's `glassResolutionScale` comes to at this blur
 * radius. It was briefly raised to a half while the sharp-text bug was being
 * chased — wrongly, as it turned out: the cause was a transparent backdrop, not
 * the resample (see MainActivity's `paintBackdrop`). A third is nine times fewer
 * pixels than full resolution through the colour matrix, the blur and the lens
 * shader, on as many as six surfaces at once in the middle of a fold, and the
 * blur is what hides the upscale.
 */
private const val GLASS_RESOLUTION_SCALE = 0.33f

/**
 * The blur and resolution under [AppSettings.glassPerformance]. With no lens to
 * bend what is behind it, the frost alone has to break up a page's text, so it
 * is twice the radius — and that wider blur hides a smaller recording, which
 * takes the surface from about 11% of its pixels to about 6%.
 */
private const val FROST_BLUR_RADIUS_DP = 34f
private const val FROST_RESOLUTION_SCALE = 0.25f

/**
 * The hairline along a bar's edge, and what stands in for the glass rim
 * wherever the glass itself is not drawn.
 *
 * A surface filled with the theme's own `surface` colour has no edge of its own
 * against a dark page — it is the same near-black the page is. The glass gets
 * its edge from [Highlight], and this is that edge for everything that does not.
 */
internal val GLASS_EDGE_WIDTH = 0.5.dp
internal val GLASS_EDGE_COLOR = Color.White.copy(alpha = 0.10f)

/**
 * Icon and label colour for content sitting on a glass surface.
 *
 * Glass shows whatever is behind it rather than the theme's surface colour, so
 * the usual onSurface greys have nothing dependable to sit against. Pure black
 * or white off the theme's luminance is the only tint that holds against
 * arbitrary artwork, and it is what Echo's own glass nav bar uses.
 */
@Composable
fun glassContentColor(): Color =
    if (MaterialTheme.colorScheme.surface.luminance() > 0.5f) Color.Black else Color.White

/**
 * Selected-tab indicator colour for a glass surface: white in both themes.
 *
 * In light theme that is the inverse of [glassContentColor], a bright lift
 * behind a dark glyph. In dark theme it is a faint white lift over the bar's
 * dark glass rather than a black scrim pressed into it — the selected tab is
 * raised out of the bar, as on iOS, not sunk.
 */
@Composable
internal fun expressiveGlassTint(): Color {
    val scheme = MaterialTheme.colorScheme
    val isLight = scheme.surface.luminance() > 0.5f
    return if (isLight) {
        lerp(scheme.surfaceContainerLowest, scheme.primaryContainer, 0.42f)
    } else {
        lerp(scheme.surfaceContainer, scheme.primaryContainer, 0.28f)
    }
}

internal fun expressiveGlassOpacity(isLight: Boolean): Float =
    if (isLight) EXPRESSIVE_SURFACE_OPACITY_LIGHT else EXPRESSIVE_SURFACE_OPACITY_DARK

@Composable
fun glassIndicatorColor(): Color {
    val override = LocalGlassTintOverride.current
    if (override != null) return override.indicator
    val expressive = LocalMaterialExpressive.current
    val scheme = MaterialTheme.colorScheme
    val isLight = scheme.surface.luminance() > 0.5f
    return if (expressive) {
        if (isLight) {
            scheme.primaryContainer.copy(alpha = 0.88f)
        } else {
            lerp(scheme.primaryContainer, scheme.primary, 0.28f).copy(alpha = 0.58f)
        }
    } else if (isLight) {
        Color.White.copy(alpha = 0.5f)
    } else {
        Color.White.copy(alpha = DARK_INDICATOR_OPACITY)
    }
}

/** The selected tab's pill in dark theme, a step whiter than the bar. */
private const val DARK_INDICATOR_OPACITY = 0.14f

/**
 * A lightweight visual match for liquid glass over a stable background.
 *
 * This keeps the same translucent tint, directional highlight and hairline as
 * [liquidGlass], but intentionally performs no backdrop capture, blur, lens
 * refraction or shadow rendering. When Liquid Glass is disabled or unsupported,
 * [fallbackColor] preserves the control's existing filled appearance.
 */
@Composable
fun Modifier.lightweightLiquidGlass(
    shape: CornerBasedShape,
    fallbackColor: Color,
): Modifier {
    val useGlass = LocalLiquidGlassEnabled.current && isGlassSupported()
    val expressive = LocalMaterialExpressive.current
    val override = LocalGlassTintOverride.current
    val isLight = MaterialTheme.colorScheme.surface.luminance() > 0.5f
    val glassTint = when {
        override != null -> override.tint
        expressive -> expressiveGlassTint()
        isLight -> Color(0xFFFAFAFA)
        else -> Color(0xFF121212)
    }
    val edgeColor = when {
        override != null -> override.edge
        expressive -> lerp(
            MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.10f),
            MaterialTheme.colorScheme.primary.copy(alpha = 0.20f),
            0.45f,
        )
        else -> GLASS_EDGE_COLOR
    }
    val opacity = if (expressive || override != null) expressiveGlassOpacity(isLight) else SURFACE_OPACITY
    val shapeProvider = ShapeProvider { shape }

    return clip(shape)
        .background(
            color = if (useGlass) glassTint.copy(alpha = opacity) else fallbackColor,
            shape = shape,
        )
        .then(
            if (useGlass && !expressive) {
                HighlightElement(
                    shapeProvider = shapeProvider,
                    highlight = { Highlight.Default },
                )
            } else {
                Modifier
            },
        )
        .border(GLASS_EDGE_WIDTH, edgeColor, shape)
}

/**
 * Just the rim of liquid glass — the directional [Highlight] that catches the
 * light along a glass edge — for a control that keeps its own fill.
 *
 * Over a flat, stable page the blur and lens of [liquidGlass] would sample a
 * single colour and change nothing a reader could see; the rim is the part
 * that reads as glass. No backdrop capture, so it costs a stroke. Nothing at
 * all while Liquid Glass is off or unsupported.
 */
@Composable
fun Modifier.liquidGlassRim(shape: CornerBasedShape): Modifier {
    if (!LocalLiquidGlassEnabled.current || !isGlassSupported()) return this
    val shapeProvider = remember(shape) { ShapeProvider { shape } }
    return then(
        HighlightElement(
            shapeProvider = shapeProvider,
            highlight = { Highlight.Default },
        ),
    )
}

/**
 * Renders this composable as a liquid glass surface sampling [LocalAppBackdrop]:
 * vibrancy, blur and lens refraction, then a theme-adaptive surface tint (light
 * glass on light theme, dark on dark). Returns the receiver unchanged on devices
 * without RenderEffect support — callers should still gate on [isGlassSupported]
 * to fall back to the regular Haze treatment there.
 *
 * Under "reduce dynamic blur" the surface is filled solid instead, which is what
 * that setting promises everywhere else in the app. It is checked here rather
 * than at each call site so there is one answer to it: [MainActivity] also stops
 * recording the backdrop layer when it is on, and a surface that still tried to
 * sample would be sampling a layer nothing is drawing into.
 *
 * Under [AppSettings.glassPerformance] the lens goes and the blur frosts instead,
 * for phones that can't spare the refraction shader. The vibrancy, tint, rim and
 * shadow are the same either way.
 *
 * [shape] is restricted to [CornerBasedShape] because the backdrop's lens effect
 * throws for any other shape type.
 */
@Composable
fun Modifier.liquidGlass(
    shape: CornerBasedShape,
    /** Drawn over the glass in place of the theme's default tint, when set. */
    surfaceTint: Color? = null,
): Modifier {
    if (!isGlassSupported()) return this
    val reduceDynamicBlur by AppSettings.reduceDynamicBlur.collectAsStateWithLifecycle()
    if (reduceDynamicBlur) {
        val edge = if (LocalMaterialExpressive.current) {
            MaterialTheme.colorScheme.outline.copy(alpha = 0.28f)
        } else {
            GLASS_EDGE_COLOR
        }
        return background(MaterialTheme.colorScheme.surface, shape)
            .border(GLASS_EDGE_WIDTH, edge, shape)
    }
    val glassPerformance by AppSettings.glassPerformance.collectAsStateWithLifecycle()
    val expressive = LocalMaterialExpressive.current
    val override = LocalGlassTintOverride.current
    val isLight = MaterialTheme.colorScheme.surface.luminance() > 0.5f
    val backdrop = LocalAppBackdrop.current
    val exportedBackdrop = LocalGlassExport.current
    val density = LocalDensity.current
    val resolutionScale = if (glassPerformance) FROST_RESOLUTION_SCALE else GLASS_RESOLUTION_SCALE
    val blurRadiusDp = if (glassPerformance) FROST_BLUR_RADIUS_DP else BLUR_RADIUS_DP
    val blurPx = with(density) { blurRadiusDp.dp.toPx() } * resolutionScale
    val lensHeightFraction = if (expressive) EXPRESSIVE_LENS_HEIGHT else LENS_HEIGHT
    val lensAmountFraction = if (expressive) EXPRESSIVE_LENS_AMOUNT else LENS_AMOUNT
    val lensHeightPx = with(density) { (lensHeightFraction * LENS_MAX_DP).dp.toPx() } * resolutionScale
    val lensAmountPx = with(density) { (lensAmountFraction * LENS_MAX_DP).dp.toPx() } * resolutionScale
    val vibrancy = if (expressive) EXPRESSIVE_VIBRANCY else VIBRANCY
    val themeTint = when {
        override != null -> override.tint
        expressive -> expressiveGlassTint()
        isLight -> Color(0xFFFAFAFA)
        else -> Color(0xFF121212)
    }
    val surfaceTintColor = surfaceTint ?: themeTint.copy(
        alpha = if (expressive || override != null) expressiveGlassOpacity(isLight) else SURFACE_OPACITY,
    )
    val expressiveEdge = if (override != null) {
        override.edge
    } else {
        lerp(
            MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.10f),
            MaterialTheme.colorScheme.primary.copy(alpha = 0.20f),
            0.45f,
        )
    }
    val shapeProvider: () -> Shape = remember(shape) { { shape } }
    val effectsBlock: BackdropEffectScope.() -> Unit = remember(blurPx, lensHeightPx, lensAmountPx, glassPerformance, vibrancy, expressive) {
        {
            colorControls(saturation = 1f + 0.5f * vibrancy)
            blur(blurPx)
            if (!glassPerformance && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                lens(
                    refractionHeight = lensHeightPx,
                    refractionAmount = lensAmountPx,
                    depthEffect = !expressive,
                    chromaticAberration = !expressive,
                )
            }
        }
    }
    val drawSurfaceBlock: DrawScope.() -> Unit = remember(surfaceTintColor) {
        {
            drawRect(color = surfaceTintColor, size = size)
        }
    }

    return drawBackdrop(
        backdrop = backdrop,
        shape = shapeProvider,
        effects = effectsBlock,
        highlight = if (expressive) NoGlassHighlight else DefaultGlassHighlight,
        shadow = DefaultGlassShadow,
        onDrawSurface = drawSurfaceBlock,
        exportedBackdrop = exportedBackdrop,
        backdropScale = resolutionScale,
    ).then(
        if (expressive) Modifier.border(GLASS_EDGE_WIDTH, expressiveEdge, shape) else Modifier,
    )
}

private val DefaultGlassHighlight: () -> Highlight? = { Highlight.Default }
private val NoGlassHighlight: () -> Highlight? = { null }
private val DefaultGlassShadow: () -> Shadow? = { Shadow.Default }
