package com.music.bitchord.ui.components

import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.ExperimentalHazeApi
import dev.chrisbanes.haze.HazeEffectScope
import dev.chrisbanes.haze.HazeInputScale
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect

/**
 * Keeps Haze's visual style while allowing it to reduce its sampling resolution.
 * Haze 1.x otherwise processes every effect at full resolution, even when a
 * large blur makes those extra source pixels invisible.
 *
 * A quarter rather than [HazeInputScale.Auto]: matches AOSP / PixelOS
 * `seventeen-qpr2` RenderEngine (`BlurFilter.h` `kInputScale = 0.25f`, 4x
 * downscale). The blur hides the upscale, so the extra source pixels would not
 * be visible either way. [block] can still override it per call site.
 */
@OptIn(ExperimentalHazeApi::class)
fun Modifier.optimizedHazeEffect(
    state: HazeState,
    style: HazeStyle = HazeStyle.Unspecified,
    block: (HazeEffectScope.() -> Unit)? = null,
): Modifier = hazeEffect(state, style) {
    inputScale = HazeInputScale.Fixed(0.25f)
    block?.invoke(this)
}

/**
 * The frost of the iOS menu panel: what is behind blurred well past legibility,
 * under [fill] at the alpha the panel's slab takes — so a page or the player
 * shows through as colour, not as a page seen through tinted glass. One style
 * for the menu and the player's drawers and popups alike, so they read as
 * the same material.
 *
 * [fill] alone stands in where the blur can't be drawn.
 */
fun menuFrost(fill: Color, alpha: Float = MENU_FROST_ALPHA): HazeStyle = HazeStyle(
    backgroundColor = fill,
    tints = listOf(HazeTint(fill.copy(alpha = alpha))),
    blurRadius = MENU_FROST_BLUR_RADIUS,
    noiseFactor = 0f,
    fallbackTint = HazeTint(fill),
)

/**
 * [menuFrost] blurred live off [state] rather than off a still — for a panel
 * over something that keeps moving under it, the player's full-screen Spotify
 * Canvas. Sampled at a tenth: it is re-blurred on every frame of the video, and
 * under a blur this wide and a slab this opaque, more pixels than that are not
 * there to be seen.
 *
 * Blurs every one of [state]'s sources, whatever their z-index. Haze otherwise
 * keeps an effect nested in any source to the areas below that source's
 * z-index, and z-indexes compound down the tree — so the whole player sitting
 * in the app's own source (the held-song menu's) put each of the player's
 * sources level with every panel over it, and kept all of them out. A panel
 * left with no area draws nothing at all, not even its slab: the drawers over
 * a Canvas went see-through. No z-index on the outer source can fix it, since
 * the player's sources inherit whatever it is.
 *
 * Safe only because no caller sits inside one of [state]'s own sources, which
 * Haze refuses to draw: every caller is a drawer or popup laid beside the
 * player rather than in it, or a bar over the player's lists on a state whose
 * sources are the backdrops beside those lists.
 */
@OptIn(ExperimentalHazeApi::class)
fun Modifier.liveMenuFrost(
    state: HazeState,
    fill: Color,
    alpha: Float = MENU_FROST_ALPHA,
): Modifier =
    optimizedHazeEffect(state = state, style = menuFrost(fill, alpha)) {
        inputScale = HazeInputScale.Fixed(LIVE_FROST_INPUT_SCALE)
        canDrawArea = { true }
    }

private const val LIVE_FROST_INPUT_SCALE = 0.10f

/**
 * How much of the tinted slab covers the frost on drawers, popups, and bars.
 * Balanced midpoint (`15%` pass-through bleed) between the softer volume-panel
 * look (`0.80f`) and the heavier Notification shade backdrop (`0.90f`), paired
 * with the `primaryContainer` tint in `expressiveGlassTint()`.
 */
const val MENU_FROST_ALPHA = 0.85f

/**
 * Blur radius matched to Android 17 QPR2 SystemUI's exact cap
 * (`maxBlurRadius: 89.0 px` at `420 dpi` = `33.9.dp`).
 */
val MENU_FROST_BLUR_RADIUS = 34.dp

/** The menu panel's charcoal, and the player's — which is dark whatever the theme. */
val MenuFrostDark = Color(0xFF1C1C1E)
