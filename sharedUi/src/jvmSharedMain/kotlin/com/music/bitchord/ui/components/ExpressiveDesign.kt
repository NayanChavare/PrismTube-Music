package com.music.bitchord.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.ui.player.PlayerSettings
import com.music.bitchord.ui.rememberIsForeground
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Official Material 3 Expressive spring tokens from `m3.material.io`.
 *
 * - **Spatial** springs animate position, size, scale, and corner radius (may overshoot).
 * - **Effects** springs animate color, alpha, and elevation (critically damped, zero overshoot).
 */
object ExpressiveMotion {
    fun <T> fastSpatial(): SpringSpec<T> = spring(dampingRatio = 0.50f, stiffness = 700f)
    fun <T> defaultSpatial(): SpringSpec<T> = spring(dampingRatio = 0.65f, stiffness = 360f)
    fun <T> slowSpatial(): SpringSpec<T> = spring(dampingRatio = 0.70f, stiffness = 200f)

    fun <T> fastEffects(): SpringSpec<T> = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 3800f)
    fun <T> defaultEffects(): SpringSpec<T> = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 1600f)
    fun <T> slowEffects(): SpringSpec<T> = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 800f)
}

/**
 * Official Material 3 Expressive segmented list/menu corner shape:
 * outer edges rounded to [outerRadius], inner touching edges to [innerRadius].
 */
fun expressiveSegmentShape(
    index: Int,
    count: Int,
    selected: Boolean = false,
    outerRadius: Dp = 16.dp,
    innerRadius: Dp = 4.dp,
): RoundedCornerShape {
    if (selected || count <= 1) return RoundedCornerShape(outerRadius)
    val top = if (index == 0) outerRadius else innerRadius
    val bottom = if (index == count - 1) outerRadius else innerRadius
    return RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom)
}

/**
 * Consistent Material 3 Expressive pop-in entrance for dialogs and alerts
 * (`0.88f -> 1f` scale with `defaultSpatial()`, smooth fade with `fastEffects()`).
 * Skips animation when **Reduce animation** is enabled.
 */
fun Modifier.expressiveDialogPopIn(): Modifier = composed {
    val reduceAnimation by PlayerSettings.reduceAnimation.collectAsStateWithLifecycle()
    val scale = remember { Animatable(if (reduceAnimation) 1f else 0.88f) }
    val alpha = remember { Animatable(if (reduceAnimation) 1f else 0f) }
    LaunchedEffect(Unit) {
        if (!reduceAnimation) {
            launch { scale.animateTo(1f, ExpressiveMotion.defaultSpatial()) }
            launch { alpha.animateTo(1f, ExpressiveMotion.fastEffects()) }
        }
    }
    this.graphicsLayer {
        scaleX = scale.value
        scaleY = scale.value
        this.alpha = alpha.value.coerceIn(0f, 1f)
    }
}

/**
 * Zero-recomposition springy press scale driven by [ExpressiveMotion.fastSpatial].
 */
fun Modifier.expressivePressScale(
    interactionSource: MutableInteractionSource,
    enabled: Boolean = true,
    targetScale: Float = 0.94f,
): Modifier = composed {
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) targetScale else 1f,
        animationSpec = ExpressiveMotion.fastSpatial(),
        label = "m3ePressScale",
    )
    this.graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

/**
 * Material 3 Expressive wavy linear progress indicator (`40dp` wavelength,
 * `3dp` amplitude, `4dp` gap, `4dp` stop indicator dot by default).
 *
 * Pass [progress] for determinate progress (e.g. downloads/backups), or null
 * for an indeterminate travelling wave. Pauses cleanly when backgrounded or
 * when **Reduce animation** is enabled.
 */
@Composable
fun ExpressiveWavyLinearProgress(
    progress: (() -> Float)?,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    trackColor: Color = color.copy(alpha = 0.22f),
    strokeWidth: Dp = 4.dp,
    amplitude: Dp = 3.dp,
    wavelength: Dp = 40.dp,
    gap: Dp = 4.dp,
    drawStopIndicator: Boolean = true,
) {
    val foreground = rememberIsForeground()
    val reduceAnimation by PlayerSettings.reduceAnimation.collectAsStateWithLifecycle()
    val animate = foreground && !reduceAnimation
    val phase = if (animate) {
        val transition = rememberInfiniteTransition(label = "m3eWave")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = if (progress != null) 1400 else 1600, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "m3eWavePhase",
        ).value
    } else {
        0f
    }
    val wavePath = remember { Path() }
    val totalHeight = strokeWidth + amplitude * 2

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(totalHeight),
    ) {
        val strokePx = strokeWidth.toPx()
        val halfStroke = strokePx / 2f
        val midY = size.height / 2f
        val maxAmpPx = amplitude.toPx()
        val wlPx = wavelength.toPx().coerceAtLeast(1f)
        val gapPx = gap.toPx()
        val minX = halfStroke
        val maxX = (size.width - halfStroke).coerceAtLeast(minX)
        val usableW = (maxX - minX).coerceAtLeast(0f)
        if (usableW <= 0f) return@Canvas

        val activeStroke = Stroke(width = strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val rawFraction = progress?.invoke()?.coerceIn(0f, 1f)

        if (rawFraction != null) {
            val activeEnd = minX + usableW * rawFraction
            // Smoothly flatten amplitude right at 0% / 100% or under Reduce animation.
            val ampFactor = if (reduceAnimation) 0f else {
                (rawFraction / 0.08f).coerceIn(0f, 1f) * ((1f - rawFraction) / 0.08f).coerceIn(0f, 1f)
            }
            val amp = maxAmpPx * ampFactor

            // Inactive track on the right with a clean M3E gap.
            val trackStart = (activeEnd + gapPx + strokePx * 0.5f).coerceAtMost(maxX)
            if (maxX - trackStart > halfStroke) {
                drawLine(
                    color = trackColor,
                    start = Offset(trackStart, midY),
                    end = Offset(maxX, midY),
                    strokeWidth = strokePx,
                    cap = StrokeCap.Round,
                )
            }

            // Stop indicator dot at the far right edge.
            if (drawStopIndicator && rawFraction < 0.96f) {
                drawCircle(
                    color = color,
                    radius = (strokePx / 2f).coerceAtLeast(2.dp.toPx()),
                    center = Offset(maxX, midY),
                )
            }

            // Wavy active segment.
            if (rawFraction > 0.002f) {
                val segLen = (activeEnd - minX).coerceAtLeast(0f)
                if (amp < 0.25f || segLen < 2f) {
                    drawLine(
                        color = color,
                        start = Offset(minX, midY),
                        end = Offset(activeEnd, midY),
                        strokeWidth = strokePx,
                        cap = StrokeCap.Round,
                    )
                } else {
                    wavePath.reset()
                    val step = 4f
                    val phaseShift = phase * 2f * PI.toFloat()
                    var x = 0f
                    while (x <= segLen) {
                        val drawX = minX + x
                        val y = midY + sin((x / wlPx) * 2f * PI.toFloat() - phaseShift) * amp
                        if (x == 0f) wavePath.moveTo(drawX, y) else wavePath.lineTo(drawX, y)
                        if (x == segLen) break
                        x = (x + step).coerceAtMost(segLen)
                    }
                    drawPath(wavePath, color = color, style = activeStroke)
                }
            }
        } else {
            // Indeterminate wavy bar: flat background track + sliding wavy highlight.
            drawLine(
                color = trackColor,
                start = Offset(minX, midY),
                end = Offset(maxX, midY),
                strokeWidth = strokePx,
                cap = StrokeCap.Round,
            )
            val segWidth = usableW * 0.42f
            val travel = usableW + segWidth
            val segStart = (minX - segWidth + phase * travel).coerceIn(minX, maxX)
            val segEnd = (minX + phase * travel).coerceIn(minX, maxX)
            val segLen = segEnd - segStart
            if (segLen > 1f) {
                val amp = if (reduceAnimation) 0f else maxAmpPx
                wavePath.reset()
                val step = 4f
                val phaseShift = phase * 4f * PI.toFloat()
                var x = segStart
                while (x <= segEnd) {
                    val y = midY + sin(((x - minX) / wlPx) * 2f * PI.toFloat() - phaseShift) * amp
                    if (x == segStart) wavePath.moveTo(x, y) else wavePath.lineTo(x, y)
                    if (x == segEnd) break
                    x = (x + step).coerceAtMost(segEnd)
                }
                drawPath(wavePath, color = color, style = activeStroke)
            }
        }
    }
}

/**
 * Material 3 Expressive morphing polygon loading indicator (`48dp` outer /
 * `38dp` inner shape by default, contained or uncontained).
 *
 * Uses lightweight polar-harmonic interpolation across rounded polygon shapes
 * (circle, 4-lobe clover, squircle, 6-lobe cookie, 8-lobe flower) with zero
 * extra dependencies. Pauses cleanly when backgrounded or under **Reduce animation**.
 */
@Composable
fun ExpressiveLoadingIndicator(
    modifier: Modifier = Modifier,
    size: Dp = 48.dp,
    color: Color = MaterialTheme.colorScheme.primary,
    contained: Boolean = false,
    containerColor: Color = MaterialTheme.colorScheme.primaryContainer,
    /** Optional determinate drag/pull progress (0f..1f+); null spins continuously. */
    progress: (() -> Float)? = null,
) {
    val foreground = rememberIsForeground()
    val reduceAnimation by PlayerSettings.reduceAnimation.collectAsStateWithLifecycle()
    val spinT = if (progress == null && foreground && !reduceAnimation) {
        val transition = rememberInfiniteTransition(label = "m3eLoading")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 2800, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "m3eLoadingPhase",
        ).value
    } else {
        0.18f
    }
    val shapePath = remember { Path() }
    val innerFraction = if (contained) 38f / 48f else 0.90f

    Box(
        modifier = modifier
            .size(size)
            .then(
                if (contained) {
                    Modifier.clip(CircleShape).background(containerColor)
                } else {
                    Modifier
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(size * innerFraction)) {
            val dragFrac = progress?.invoke()?.coerceAtLeast(0f)
            val t = if (dragFrac != null) {
                (dragFrac * 0.65f) % 1f
            } else {
                spinT
            }
            val scale = if (dragFrac != null) {
                0.55f + 0.45f * dragFrac.coerceIn(0f, 1f)
            } else {
                1f
            }
            val cx = this.size.width / 2f
            val cy = this.size.height / 2f
            val baseR = minOf(cx, cy) * 0.86f * scale
            val rot = t * 2f * PI.toFloat()

            // Smoothly morph lobe count and amplitude across the cycle:
            // soft 4-lobe clover -> rounded 5-lobe -> 6-lobe cookie -> 8-lobe burst.
            val stage = t * 4f
            val idx = stage.toInt().coerceIn(0, 3)
            val frac = stage - idx
            // Smoothstep for soft morph stops.
            val blend = frac * frac * (3f - 2f * frac)
            val lobes = intArrayOf(4, 5, 6, 8)
            val amps = floatArrayOf(0.18f, 0.14f, 0.16f, 0.12f)
            val nA = lobes[idx]
            val nB = lobes[(idx + 1) % 4]
            val aA = amps[idx]
            val aB = amps[(idx + 1) % 4]

            val samples = 64
            shapePath.reset()
            for (i in 0 until samples) {
                val theta = (i.toFloat() / samples) * 2f * PI.toFloat()
                val rA = 1f + aA * cos(nA * theta)
                val rB = 1f + aB * cos(nB * theta)
                val r = baseR * (rA + (rB - rA) * blend)
                val x = cx + r * cos(theta + rot)
                val y = cy + r * sin(theta + rot)
                if (i == 0) shapePath.moveTo(x, y) else shapePath.lineTo(x, y)
            }
            shapePath.close()
            drawPath(shapePath, color = color)
        }
    }
}
