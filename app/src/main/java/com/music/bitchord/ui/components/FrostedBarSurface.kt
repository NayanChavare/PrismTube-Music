package com.music.bitchord.ui.components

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
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.ui.theme.ArtworkPalette
import com.music.bitchord.ui.theme.LocalMaterialExpressive
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.materials.ExperimentalHazeMaterialsApi
import dev.chrisbanes.haze.materials.HazeMaterials

/**
 * Optional artwork-matched surface tint palette provided while an album,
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
 * On artist pages ([isArtist] = true), anchors every bar colour directly to
 * [ArtworkPalette.wash] — the colour the hero dissolves into — so a stray
 * high-saturation swatch (e.g. blue lighting or denim on a warm brown photo)
 * cannot tint the top and bottom bars a contrasting colour.
 *
 * When [palette] is null, seamlessly interpolates back to the active Material
 * You 3 Expressive wallpaper tint (or default dark/light surface) so leaving a
 * detail page never snaps colours.
 */
@Composable
fun rememberSeamlessGlassTint(
    palette: ArtworkPalette?,
    reduceMotion: Boolean = false,
    isArtist: Boolean = false,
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
        expressive -> expressiveGlassTint()
        isLight -> Color(0xFFF6F6F7)
        else -> Color(0xFF1C1C1E)
    }
    val baseMenuPressed = when {
        expressive -> scheme.primary.copy(alpha = if (isLight) 0.14f else 0.18f)
        isLight -> Color.Black.copy(alpha = 0.07f)
        else -> Color.White.copy(alpha = 0.10f)
    }

    val targetTint = if (palette != null) {
        when {
            isArtist && isLight -> lerp(palette.wash, Color.White, 0.24f)
            isArtist -> lerp(palette.wash, Color.White, 0.08f)
            isLight -> lerp(palette.wash, Color.White, 0.30f)
            else -> lerp(palette.elevated, palette.accent, 0.12f)
        }
    } else {
        baseTint
    }
    val targetIndicator = if (palette != null) {
        when {
            isArtist && isLight -> lerp(palette.wash, Color.Black, 0.12f).copy(alpha = 0.24f)
            isArtist -> lerp(palette.wash, Color.White, 0.26f).copy(alpha = 0.48f)
            isLight -> lerp(palette.accent, Color.White, 0.55f).copy(alpha = 0.72f)
            else -> lerp(palette.elevated, palette.accent, 0.30f).copy(alpha = 0.62f)
        }
    } else {
        baseIndicator
    }
    val targetEdge = if (palette != null) {
        if (isArtist) {
            if (isLight) Color.Black.copy(alpha = 0.10f) else Color.White.copy(alpha = 0.16f)
        } else {
            lerp(
                if (isLight) Color.Black.copy(alpha = 0.10f) else Color.White.copy(alpha = 0.16f),
                palette.accent.copy(alpha = 0.34f),
                0.45f,
            )
        }
    } else {
        baseEdge
    }
    val targetMenuFill = if (palette != null) {
        when {
            isArtist && isLight -> lerp(palette.wash, Color.White, 0.24f)
            isArtist -> lerp(palette.wash, Color.White, 0.06f)
            isLight -> lerp(palette.wash, Color.White, 0.24f)
            else -> lerp(palette.background, palette.elevated, 0.62f)
        }
    } else {
        baseMenuFill
    }
    val targetMenuPressed = if (palette != null) {
        val pressColor = if (isArtist) palette.onBackground else palette.accent
        pressColor.copy(alpha = if (isLight) 0.12f else 0.18f)
    } else {
        baseMenuPressed
    }
    val targetOnTint = palette?.onBackground ?: if (isLight) Color(0xFF1A1A1A) else scheme.onSurface

    val spec = if (reduceMotion || palette != null) {
        snap<Color>()
    } else {
        tween<Color>(durationMillis = 260, easing = FastOutSlowInEasing)
    }
    val tint by animateColorAsState(targetTint, spec, label = "barTint")
    val indicator by animateColorAsState(targetIndicator, spec, label = "barIndicator")
    val edge by animateColorAsState(targetEdge, spec, label = "barEdge")
    val menuFill by animateColorAsState(targetMenuFill, spec, label = "barMenuFill")
    val menuPressed by animateColorAsState(targetMenuPressed, spec, label = "barMenuPressed")
    val onTint by animateColorAsState(targetOnTint, spec, label = "barOnTint")

    return GlassTintOverride(
        tint = tint,
        indicator = indicator,
        edge = edge,
        menuFill = menuFill,
        menuPressed = menuPressed,
        onTint = onTint,
    )
}

/**
 * Shared Android 17 QPR2 Haze blur surface for floating top and bottom bars,
 * replacing the removed liquid-glass backdrop/lens pipeline everywhere.
 */
@OptIn(ExperimentalHazeMaterialsApi::class)
@Composable
fun Modifier.frostedBarSurface(
    shape: CornerBasedShape,
    hazeState: HazeState?,
): Modifier {
    val override = LocalGlassTintOverride.current
    val tint = override?.tint ?: MaterialTheme.colorScheme.surface
    val edge = override?.edge ?: GLASS_EDGE_COLOR
    val reduceDynamicBlur by AppSettings.reduceDynamicBlur.collectAsStateWithLifecycle()

    return clip(shape)
        .then(
            if (reduceDynamicBlur || hazeState == null) {
                Modifier.background(tint, shape)
            } else {
                Modifier.optimizedHazeEffect(
                    state = hazeState,
                    style = menuFrost(tint),
                )
            },
        )
        .border(GLASS_EDGE_WIDTH, edge, shape)
}

/** The hairline along a bar's edge. */
internal val GLASS_EDGE_WIDTH = 0.5.dp
internal val GLASS_EDGE_COLOR = Color.White.copy(alpha = 0.10f)

/** Icon and label colour for content sitting on a frosted bar surface. */
@Composable
fun glassContentColor(): Color =
    LocalGlassTintOverride.current?.onTint
        ?: if (MaterialTheme.colorScheme.surface.luminance() > 0.5f) Color.Black else Color.White

@Composable
internal fun expressiveGlassTint(): Color {
    val scheme = MaterialTheme.colorScheme
    val isLight = scheme.surface.luminance() > 0.5f
    return if (isLight) {
        lerp(scheme.surfaceContainerLowest, scheme.primaryContainer, 0.42f)
    } else {
        // Matched to Android 17 QPR2 Notification shade glow (#361A24): deeper
        // base with stronger primaryContainer saturation instead of flat grey.
        lerp(scheme.surfaceContainerLow, scheme.primaryContainer, 0.52f)
    }
}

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
