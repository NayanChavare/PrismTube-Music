package com.music.bitchord.ui.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.ui.rememberIsForeground
import kotlinx.coroutines.delay

/**
 * Apple Music's scrubber: a hairline capsule with no thumb knob, which
 * thickens under your finger and settles back when you let go. Material's
 * Slider can't be shaped like this — it always draws a thumb and a tall
 * track — so this is drawn directly.
 */
@Composable
fun ThinSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    onValueChangeFinished: (() -> Unit)? = null,
    /**
     * Sends the same travelling sheen across the bar while a version swap is crossfading.
     * Kept separate from [loading]: a mix is playback feedback, not a wait state.
     */
    mixing: Boolean = false,
    /**
     * Sends a travelling sheen across the whole bar — played *and* unplayed,
     * the bar's full thickness — for as long as it is true.
     *
     * The wait a version switch spends fetching and measuring the other cut is
     * a wait with no measurable fraction to draw, and a stock indeterminate
     * line sat on the scrubber like a second, uglier bar beside the one the
     * listener is already watching. The sheen claims the bar itself instead:
     * no extra chrome, no slot of its own, nothing shifting under it on the
     * frame the eye lands — just motion along the bar, pointing the way the
     * music is going.
     */
    loading: Boolean = false,
    idleHeight: Dp = 7.dp,
    activeHeight: Dp = 12.dp,
    activeColor: Color = Color.White.copy(alpha = 0.92f),
    inactiveColor: Color = Color.White.copy(alpha = 0.26f),
    /**
     * Colour-dodges the bar into what is behind it, as the player's glyphs
     * are — see [vibrantChrome]. The colours are then the dodge's ink.
     */
    vibrant: Boolean = false,
) {
    var dragging by remember { mutableStateOf(false) }
    val height by animateDpAsState(
        targetValue = if (dragging) activeHeight else idleHeight,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow,
        ),
        label = "sliderHeight",
    )
    // The sheen gets a minimum beat even when the switch resolves instantly —
    // a cached offset can land in a few hundred milliseconds — so its entry,
    // its sweep and its hand-over to the progress bar always play out as one
    // continuous morph, whenever the wait happened to start and stop. A flip
    // back to loading during the hold cancels it and the sheen simply stays,
    // so rapid toggling never blinks the bar out mid-morph.
    var shownLoading by remember { mutableStateOf(loading) }
    var sheenStart by remember { mutableStateOf(System.nanoTime()) }
    LaunchedEffect(loading) {
        if (loading) {
            sheenStart = System.nanoTime()
            shownLoading = true
        } else {
            val remaining = LOADING_MIN_MS - (System.nanoTime() - sheenStart) / 1_000_000L
            if (remaining > 0) delay(remaining)
            shownLoading = false
        }
    }
    // Both operations let the sheen claim the bar. A version switch is latched for a minimum
    // beat; a version swap's crossfade follows the audio engine and fades when it finishes.
    val sheenVisible = shownLoading || mixing
    val fillFactor by animateFloatAsState(
        targetValue = if (sheenVisible) 0f else 1f,
        animationSpec = tween(durationMillis = MORPH_MS, easing = FastOutSlowInEasing),
        label = "fillFactor",
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            // Generous invisible touch target — the visible bar is only ~7dp.
            .height(activeHeight + 22.dp)
            // One gesture loop for both taps and drags. Two separate detectors
            // — a drag one plus a tap one — meant taps never landed: the drag
            // detector took the pointer and a tap has no drag to report.
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    dragging = true
                    onValueChange((down.position.x / size.width).coerceIn(0f, 1f))

                    while (true) {
                        val event = awaitPointerEvent()
                        val pointer = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!pointer.pressed) {
                            pointer.consume()
                            break
                        }
                        if (pointer.positionChanged()) {
                            onValueChange((pointer.position.x / size.width).coerceIn(0f, 1f))
                            pointer.consume()
                        }
                    }

                    dragging = false
                    onValueChangeFinished?.invoke()
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(height)
                .vibrantChrome(vibrant),
        ) {
            val radius = CornerRadius(size.height / 2f)
            drawRoundRect(color = inactiveColor, cornerRadius = radius)
            val fraction = value.coerceIn(0f, 1f)
            // Scaled by [fillFactor]: retracted to nothing while the sheen
            // runs (two white signals on one bar would read as progress
            // fighting the wait) and slid back in when the switch lands. The
            // capsule's minimum width rides the same factor, so the nub at
            // zero progress retires with the fill instead of sitting as a
            // dot under the sheen.
            val filled = size.width * fraction * fillFactor
            if (filled > 0f) {
                drawRoundRect(
                    color = activeColor,
                    size = Size(
                        filled.coerceAtLeast(size.height * fillFactor).coerceAtMost(size.width),
                        size.height,
                    ),
                    cornerRadius = radius,
                )
            }
        }
        // Composed only while switching or mixing. The infinite animation therefore costs no
        // frames during ordinary playback, and AnimatedVisibility lets it leave gracefully.
        AnimatedVisibility(
            visible = sheenVisible,
            // Grown out of the bar's own left end — where the progress fill
            // begins — instead of slid in from a third of its own width: the
            // capsule is full-bleed, so that slide started past the screen
            // edge and flew in from outside the display. Same duration and
            // curve as the fill's retraction, so the swap reads as one morph.
            enter = fadeIn(tween(durationMillis = MORPH_MS, easing = FastOutSlowInEasing)) +
                scaleIn(
                    animationSpec = tween(durationMillis = MORPH_MS, easing = FastOutSlowInEasing),
                    initialScale = 0f,
                    transformOrigin = TransformOrigin(0f, 0.5f),
                ),
            exit = fadeOut(tween(durationMillis = MORPH_MS, easing = FastOutSlowInEasing)),
        ) {
            // Outside the dodge, so in plain white rather than its grey ink.
            MixSheen(height = height, color = if (vibrant) Color.White.copy(alpha = 0.92f) else activeColor)
        }
    }
}

private const val SHEEN_BAND_FRACTION = 0.34f

/** Length of one morph step — entry, fill retraction, fill return, exit — all on the same curve. */
private const val MORPH_MS = 450

/** Shortest time the sheen stays up, so even an instant switch still plays its morph. */
private const val LOADING_MIN_MS = 600L

/** Standard Material 3 Expressive (Android 17) media progress bar dimensions. */
private val M3E_TRACK_HEIGHT = 16.dp
private val M3E_INNER_CORNER = 2.dp
private val M3E_HANDLE_WIDTH_IDLE = 4.dp
private val M3E_HANDLE_WIDTH_DRAG = 2.dp
private val M3E_HANDLE_HEIGHT_IDLE = 28.dp
private val M3E_HANDLE_HEIGHT_DRAG = 32.dp
private val M3E_HANDLE_GAP = 6.dp
private val M3E_STOP_DOT_SIZE = 4.dp
private val M3E_TOUCH_HEIGHT = 40.dp

/**
 * Standard Android 17 Material 3 Expressive progress bar for the music player:
 * a 16dp rounded track split around a vertical pill handle with inner 2dp
 * corners, 6dp gaps, and a 4dp end stop indicator dot.
 */
@Composable
fun ExpressivePlayerSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    onValueChangeFinished: (() -> Unit)? = null,
    mixing: Boolean = false,
    loading: Boolean = false,
    activeColor: Color = Color.White.copy(alpha = 0.92f),
    inactiveColor: Color = Color.White.copy(alpha = 0.26f),
    vibrant: Boolean = false,
    trackHeight: Dp = M3E_TRACK_HEIGHT,
    handleHeightIdle: Dp = M3E_HANDLE_HEIGHT_IDLE,
    handleHeightDrag: Dp = M3E_HANDLE_HEIGHT_DRAG,
    touchHeight: Dp = M3E_TOUCH_HEIGHT,
    showStopIndicator: Boolean = true,
) {
    var dragging by remember { mutableStateOf(false) }
    val handleWidth by animateDpAsState(
        targetValue = if (dragging) M3E_HANDLE_WIDTH_DRAG else M3E_HANDLE_WIDTH_IDLE,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium,
        ),
        label = "m3eHandleWidth",
    )
    val handleHeight by animateDpAsState(
        targetValue = if (dragging) handleHeightDrag else handleHeightIdle,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow,
        ),
        label = "m3eHandleHeight",
    )
    var shownLoading by remember { mutableStateOf(loading) }
    var sheenStart by remember { mutableStateOf(System.nanoTime()) }
    LaunchedEffect(loading) {
        if (loading) {
            sheenStart = System.nanoTime()
            shownLoading = true
        } else {
            val remaining = LOADING_MIN_MS - (System.nanoTime() - sheenStart) / 1_000_000L
            if (remaining > 0) delay(remaining)
            shownLoading = false
        }
    }
    val sheenVisible = shownLoading || mixing
    val fillFactor by animateFloatAsState(
        targetValue = if (sheenVisible) 0f else 1f,
        animationSpec = tween(durationMillis = MORPH_MS, easing = FastOutSlowInEasing),
        label = "m3eFillFactor",
    )
    val trackPath = remember { Path() }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(touchHeight)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    dragging = true
                    onValueChange((down.position.x / size.width).coerceIn(0f, 1f))

                    while (true) {
                        val event = awaitPointerEvent()
                        val pointer = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!pointer.pressed) {
                            pointer.consume()
                            break
                        }
                        if (pointer.positionChanged()) {
                            onValueChange((pointer.position.x / size.width).coerceIn(0f, 1f))
                            pointer.consume()
                        }
                    }

                    dragging = false
                    onValueChangeFinished?.invoke()
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(touchHeight)
                .vibrantChrome(vibrant),
        ) {
            val trackH = trackHeight.toPx()
            val trackTop = (size.height - trackH) / 2f
            val trackBottom = trackTop + trackH
            val outerR = CornerRadius(trackH / 2f)
            val innerR = CornerRadius(M3E_INNER_CORNER.toPx())
            val hW = handleWidth.toPx()
            val hH = handleHeight.toPx()
            val gap = M3E_HANDLE_GAP.toPx()
            val dotR = M3E_STOP_DOT_SIZE.toPx() / 2f
            val dotCenterX = size.width - trackH / 2f
            val centerY = size.height / 2f

            val fraction = value.coerceIn(0f, 1f)
            if (fillFactor < 0.01f) {
                // Full capsule backdrop while the loading/mixing sheen sweeps.
                drawRoundRect(
                    color = inactiveColor,
                    topLeft = Offset(0f, trackTop),
                    size = Size(size.width, trackH),
                    cornerRadius = outerR,
                )
                return@Canvas
            }

            // Handle center stays inset by half its width so it never clips outside the bar.
            val handleCenterX = (hW / 2f + fraction * (size.width - hW)).coerceIn(hW / 2f, size.width - hW / 2f)
            val handleLeft = handleCenterX - hW / 2f
            val handleRight = handleCenterX + hW / 2f
            val effGap = gap * fillFactor

            // Active track segment (left of handle): full pill outer end, 2dp inner corners.
            val activeRight = (handleLeft - effGap).coerceAtLeast(0f) * fillFactor
            if (activeRight > 1f) {
                val leftR = CornerRadius(minOf(outerR.x, activeRight / 2f))
                val rightR = CornerRadius(minOf(innerR.x, activeRight / 2f))
                trackPath.reset()
                trackPath.addRoundRect(
                    RoundRect(
                        rect = Rect(0f, trackTop, activeRight, trackBottom),
                        topLeft = leftR,
                        bottomLeft = leftR,
                        topRight = rightR,
                        bottomRight = rightR,
                    ),
                )
                drawPath(trackPath, color = activeColor)
            }

            // Inactive track segment (right of handle): 2dp inner corners, full pill outer end.
            val inactiveLeft = (handleRight + effGap).coerceAtMost(size.width)
            val inactiveWidth = size.width - inactiveLeft
            if (inactiveWidth > 1f) {
                val leftR = CornerRadius(minOf(innerR.x, inactiveWidth / 2f))
                val rightR = CornerRadius(minOf(outerR.x, inactiveWidth / 2f))
                trackPath.reset()
                trackPath.addRoundRect(
                    RoundRect(
                        rect = Rect(inactiveLeft, trackTop, size.width, trackBottom),
                        topLeft = leftR,
                        bottomLeft = leftR,
                        topRight = rightR,
                        bottomRight = rightR,
                    ),
                )
                drawPath(trackPath, color = inactiveColor)
            }

            // Stop indicator dot inside the far-right rounded cap when uncovered.
            if (showStopIndicator) {
                val dotVisibility = ((dotCenterX - dotR - inactiveLeft) / (trackH * 0.5f)).coerceIn(0f, 1f) * fillFactor
                if (dotVisibility > 0.01f) {
                    drawCircle(
                        color = activeColor.copy(alpha = activeColor.alpha * dotVisibility),
                        radius = dotR,
                        center = Offset(dotCenterX, centerY),
                    )
                }
            }

            // Vertical pill handle (thumb).
            val drawnHandleH = hH * fillFactor
            if (drawnHandleH > 0f) {
                drawRoundRect(
                    color = activeColor,
                    topLeft = Offset(handleLeft, centerY - drawnHandleH / 2f),
                    size = Size(hW, drawnHandleH),
                    cornerRadius = CornerRadius(hW / 2f),
                )
            }
        }
        AnimatedVisibility(
            visible = sheenVisible,
            enter = fadeIn(tween(durationMillis = MORPH_MS, easing = FastOutSlowInEasing)) +
                scaleIn(
                    animationSpec = tween(durationMillis = MORPH_MS, easing = FastOutSlowInEasing),
                    initialScale = 0f,
                    transformOrigin = TransformOrigin(0f, 0.5f),
                ),
            exit = fadeOut(tween(durationMillis = MORPH_MS, easing = FastOutSlowInEasing)),
        ) {
            MixSheen(height = trackHeight, color = if (vibrant) Color.White.copy(alpha = 0.92f) else activeColor)
        }
    }
}

/**
 * A highlight sweeping the bar's full thickness — played *and* unplayed
 * alike — about once a second, at the progress fill's own brightness.
 *
 * Loading has no measurable fraction to draw, so an indeterminate indicator
 * has to draw *something*: the usual choice is a thin line claiming a
 * sliver of the scrubber's height, which reads as a second, lesser bar
 * growing out of the first. This band instead takes the whole thickness the
 * scrubber already occupies and moves along it, so the wait looks like the
 * bar itself moving rather than an alien element parked on top — no gap, no
 * slot, no shifting of the controls below it.
 *
 * One pass a second rather than the old two: any faster and the band is a
 * strobe the eye tracks instead of a wait it can ignore. The pass reverses
 * at each edge rather than restarting from the far one.
 */
@Composable
private fun MixSheen(height: Dp, color: Color) {
    val foreground = rememberIsForeground()
    val reduceAnimation by PlayerSettings.reduceAnimation.collectAsStateWithLifecycle()
    val phase = if (foreground && !reduceAnimation) {
        val transition = rememberInfiniteTransition(label = "mixSheen")
        transition.animateFloat(
            initialValue = -SHEEN_BAND_FRACTION,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1000, easing = LinearEasing),
                // Reverses rather than restarting: a restart teleports the band
                // back to the far edge every second, which is a hitch the eye
                // catches each time. Ping-pong has no edge to fall off.
                repeatMode = RepeatMode.Reverse,
            ),
            label = "mixSheenPhase",
        ).value
    } else {
        (1f - SHEEN_BAND_FRACTION) / 2f
    }
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(height),
    ) {
        val band = size.width * SHEEN_BAND_FRACTION
        val x = phase * size.width
        drawRoundRect(
            brush = Brush.horizontalGradient(
                colorStops = arrayOf(
                    0f to Color.Transparent,
                    0.5f to color,
                    1f to Color.Transparent,
                ),
                startX = x,
                endX = x + band,
            ),
            size = Size(size.width, size.height),
            // The band is clipped to the same capsule the track is drawn
            // with: a plain rect bared square corners wherever the sweep
            // crossed the rounded ends.
            cornerRadius = CornerRadius(size.height / 2f),
        )
    }
}
