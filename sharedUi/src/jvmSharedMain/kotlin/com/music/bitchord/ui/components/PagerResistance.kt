package com.music.bitchord.ui.components

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.TargetedFlingBehavior
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.PagerSnapDistance
import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlin.math.abs

/**
 * Emphasized decelerate curve with an immediate launch and soft landing for
 * fluid tab switches and page transitions at 60–120 Hz.
 */
val SmoothFluidEasing = CubicBezierEasing(0.22f, 1.0f, 0.36f, 1.0f)

/**
 * Snappy, zero-bounce pager fling that only advances one page per swipe and
 * asks for a slightly more deliberate drag past halfway before flipping.
 */
@Composable
fun rememberResistantPagerFlingBehavior(
    state: PagerState,
    snapPositionalThreshold: Float = 0.52f,
): TargetedFlingBehavior = PagerDefaults.flingBehavior(
    state = state,
    pagerSnapDistance = PagerSnapDistance.atMost(1),
    snapPositionalThreshold = snapPositionalThreshold,
    snapAnimationSpec = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = 440f,
    ),
)

/**
 * Prevents a horizontal carousel's edge overscroll from leaking up into an
 * enclosing HorizontalPager and accidentally switching tabs.
 */
fun Modifier.consumeHorizontalOverscroll(): Modifier = this.nestedScroll(HorizontalOverscrollBlocker)

private val HorizontalOverscrollBlocker = object : NestedScrollConnection {
    override fun onPostScroll(
        consumed: Offset,
        available: Offset,
        source: NestedScrollSource,
    ): Offset = if (source == NestedScrollSource.UserInput) Offset(available.x, 0f) else Offset.Zero

    override suspend fun onPostFling(
        consumed: Velocity,
        available: Velocity,
    ): Velocity = Velocity(available.x, 0f)
}

private class PagerResistanceState(
    private val thresholdPx: Float,
    private val verticalLockPx: Float,
    private val directionalBias: Float,
) : NestedScrollConnection {
    private var pendingDx = 0f
    private var pendingDy = 0f
    private var childHorizConsumed = false
    private var verticalLocked = false
    private var horizontalUnlocked = false

    fun reset() {
        pendingDx = 0f
        pendingDy = 0f
        childHorizConsumed = false
        verticalLocked = false
        horizontalUnlocked = false
    }

    override fun onPostScroll(
        consumed: Offset,
        available: Offset,
        source: NestedScrollSource,
    ): Offset {
        if (source != NestedScrollSource.UserInput) return Offset.Zero
        if (abs(consumed.x) > 0.5f) {
            childHorizConsumed = true
        }
        if (childHorizConsumed || verticalLocked) {
            return Offset(available.x, 0f)
        }
        if (horizontalUnlocked) {
            return Offset.Zero
        }
        pendingDx += available.x
        pendingDy += abs(consumed.y) + abs(available.y)
        if (pendingDy >= verticalLockPx && abs(pendingDx) < thresholdPx) {
            verticalLocked = true
            return Offset(available.x, 0f)
        }
        if (abs(pendingDx) >= thresholdPx && abs(pendingDx) > pendingDy * directionalBias) {
            horizontalUnlocked = true
            return Offset.Zero
        }
        return Offset(available.x, 0f)
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        val swallowX = !horizontalUnlocked || childHorizConsumed || verticalLocked
        reset()
        return if (swallowX) Velocity(available.x, 0f) else Velocity.Zero
    }

    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
        reset()
        return Velocity.Zero
    }
}

/**
 * Adds deliberate horizontal drag resistance between scrollable page content
 * and its enclosing HorizontalPager so vertical scrolls, diagonal wobbles, and
 * horizontal carousels do not accidentally flip tabs.
 *
 * Resets on every raw pointer-down (never consuming events) so a canceled or
 * zero-velocity gesture can never leave the next swipe locked.
 */
@Composable
fun Modifier.pagerHorizontalResistance(
    threshold: Dp = 40.dp,
    verticalLockThreshold: Dp = 14.dp,
    directionalBias: Float = 1.55f,
): Modifier {
    val density = LocalDensity.current
    val thresholdPx = with(density) { threshold.toPx() }
    val verticalLockPx = with(density) { verticalLockThreshold.toPx() }
    val state = remember(thresholdPx, verticalLockPx, directionalBias) {
        PagerResistanceState(thresholdPx, verticalLockPx, directionalBias)
    }
    return this
        .pointerInput(state) {
            awaitPointerEventScope {
                while (true) {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    state.reset()
                }
            }
        }
        .nestedScroll(state)
}
