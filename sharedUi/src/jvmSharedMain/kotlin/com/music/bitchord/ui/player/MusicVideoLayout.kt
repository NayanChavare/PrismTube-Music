package com.music.bitchord.ui.player

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.material3.Icon
import com.music.bitchord.ui.components.ExpressiveLoadingIndicator
import com.music.bitchord.ui.components.ExpressiveMotion
import com.music.bitchord.ui.components.optimizedHazeEffect
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import com.music.bitchord.sharedui.resources.Res
import com.music.bitchord.sharedui.resources.video_quality
import com.music.bitchord.sharedui.resources.video_quality_auto
import com.music.bitchord.ui.haptics.Haptic
import com.music.bitchord.ui.haptics.rememberHaptics
import dev.chrisbanes.haze.ExperimentalHazeApi
import dev.chrisbanes.haze.HazeInputScale
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeSource
import org.jetbrains.compose.resources.stringResource
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.music.bitchord.data.model.Song
import com.music.bitchord.ui.theme.HideSystemBars
import kotlinx.coroutines.delay

/** How long the controls stay over a playing video untouched. */
private const val VIDEO_CONTROLS_IDLE_MS = 3_500L
private const val DOUBLE_TAP_SEEK_MS = 10_000L

/** Live video [HazeState] sampled by fullscreen/inline [VideoGlassPill] controls. */
internal val LocalVideoBackdropHaze = staticCompositionLocalOf<HazeState?> { null }

private data class VideoSeekFeedback(val id: Int, val forward: Boolean, val seconds: Int = 10)

/**
 * Fullscreen video player mirroring PrismTube's UI and gestures:
 * clean gradient scrims, display-cutout insets, double-tap left/right to seek
 * ±10s, vertical swipe down to exit, and auto-hiding controls.
 *
 * When [renderVideoSurface] is false, the caller keeps a single shared
 * [MusicVideoSurface] mounted underneath and morphs its bounds smoothly between
 * the inline 16:9 slot and fullscreen.
 */
@Composable
internal fun FullscreenVideoPlayer(
    song: Song,
    isPlaying: Boolean,
    artRequest: ImageRequest,
    onRenderedChanged: (Boolean) -> Unit,
    rendered: Boolean,
    onExitFullscreen: () -> Unit,
    onOpenQuality: () -> Unit,
    scrubber: @Composable () -> Unit,
    transport: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    isLoading: Boolean = false,
    onSeekBy: (Long) -> Unit = {},
    renderVideoSurface: Boolean = true,
    active: Boolean = true,
    onControlsShownChanged: (Boolean) -> Unit = {},
) {
    HideSystemBars(active)
    var controlsShown by remember { mutableStateOf(true) }
    var touches by remember { mutableIntStateOf(0) }
    var seekFeedback by remember { mutableStateOf<VideoSeekFeedback?>(null) }
    val latestOnSeekBy by rememberUpdatedState(onSeekBy)
    val latestOnExitFullscreen by rememberUpdatedState(onExitFullscreen)
    val latestOnControlsShownChanged by rememberUpdatedState(onControlsShownChanged)
    val exitDownThresholdPx = with(LocalDensity.current) { 96.dp.toPx() }
    val reduceBlur by PlayerSettings.reduceDynamicBlur.collectAsStateWithLifecycle()
    val ownVideoHaze = if (renderVideoSurface && !reduceBlur) remember { HazeState() } else null
    val effectiveVideoHaze = LocalVideoBackdropHaze.current ?: ownVideoHaze

    LaunchedEffect(active) {
        if (active) controlsShown = true
    }
    LaunchedEffect(controlsShown, active) {
        latestOnControlsShownChanged(active && controlsShown)
    }
    LaunchedEffect(controlsShown, isPlaying, touches, active) {
        if (active && controlsShown && isPlaying) {
            delay(VIDEO_CONTROLS_IDLE_MS)
            controlsShown = false
        }
    }
    LaunchedEffect(seekFeedback?.id) {
        if (seekFeedback != null) {
            delay(750L)
            seekFeedback = null
        }
    }

    CompositionLocalProvider(LocalVideoBackdropHaze provides effectiveVideoHaze) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .then(if (renderVideoSurface) Modifier.background(Color.Black) else Modifier)
            .then(
                if (!active) {
                    Modifier
                } else {
                    Modifier
                        .pointerInput(Unit) {
                            var exitTotalDownY = 0f
                            var exitTriggered = false
                            detectVerticalDragGestures(
                                onDragStart = {
                                    exitTotalDownY = 0f
                                    exitTriggered = false
                                },
                                onDragEnd = {
                                    exitTotalDownY = 0f
                                    exitTriggered = false
                                },
                                onDragCancel = {
                                    exitTotalDownY = 0f
                                    exitTriggered = false
                                },
                                onVerticalDrag = { _, dragAmount ->
                                    if (!exitTriggered && dragAmount > 0f) {
                                        exitTotalDownY += dragAmount
                                        if (exitTotalDownY >= exitDownThresholdPx) {
                                            exitTriggered = true
                                            latestOnExitFullscreen()
                                        }
                                    }
                                },
                            )
                        }
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onTap = { controlsShown = !controlsShown },
                                onDoubleTap = { offset ->
                                    val forward = offset.x >= size.width / 2f
                                    latestOnSeekBy(if (forward) DOUBLE_TAP_SEEK_MS else -DOUBLE_TAP_SEEK_MS)
                                    val prev = seekFeedback
                                    seekFeedback = VideoSeekFeedback(
                                        id = (prev?.id ?: 0) + 1,
                                        forward = forward,
                                        seconds = if (prev != null && prev.forward == forward) prev.seconds + 10 else 10,
                                    )
                                },
                            )
                        }
                },
            ),
    ) {
        if (renderVideoSurface) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(
                        if (effectiveVideoHaze != null && controlsShown) {
                            Modifier.hazeSource(effectiveVideoHaze)
                        } else {
                            Modifier
                        },
                    ),
            ) {
                if (!rendered) {
                    AsyncImage(
                        model = artRequest,
                        contentDescription = song.title,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize().background(Color.Black),
                    )
                    if (isPlaying || isLoading) {
                        VideoLoadingBackdrop(Modifier.fillMaxSize())
                    }
                }
                MusicVideoSurface(
                    videoId = song.videoId,
                    fit = true,
                    onRenderedChanged = onRenderedChanged,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        if (rendered && isLoading && !controlsShown && active) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.55f)),
                contentAlignment = Alignment.Center,
            ) {
                ExpressiveLoadingIndicator(
                    size = 34.dp,
                    color = Color.White,
                )
            }
        }

        AnimatedVisibility(
            visible = seekFeedback != null,
            enter = fadeIn(ExpressiveMotion.fastEffects()),
            exit = fadeOut(ExpressiveMotion.fastEffects()),
            modifier = Modifier
                .align(if (seekFeedback?.forward == false) Alignment.CenterStart else Alignment.CenterEnd)
                .padding(horizontal = 48.dp),
        ) {
            seekFeedback?.let { fb ->
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(Color.Black.copy(alpha = 0.62f))
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                ) {
                    Text(
                        text = if (fb.forward) "+${fb.seconds}s" else "-${fb.seconds}s",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = controlsShown,
            enter = fadeIn(ExpressiveMotion.defaultEffects()),
            exit = fadeOut(ExpressiveMotion.defaultEffects()),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0f to Color.Black.copy(alpha = 0.26f),
                            0.45f to Color.Black.copy(alpha = 0.10f),
                            1f to Color.Black.copy(alpha = 0.50f),
                        ),
                    )
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                awaitPointerEvent(PointerEventPass.Initial)
                                touches++
                            }
                        }
                    },
            ) {
                Row(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.displayCutout)
                        .padding(horizontal = 24.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = song.title,
                            color = Color.White,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = song.artist,
                            color = Color.White.copy(alpha = 0.7f),
                            fontSize = 14.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    VideoCornerControls(
                        fullscreen = true,
                        onToggleFullscreen = onExitFullscreen,
                        onOpenQuality = onOpenQuality,
                    )
                }
                Box(
                    Modifier
                        .align(Alignment.Center)
                        .widthIn(max = 420.dp),
                ) {
                    transport()
                }
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.displayCutout)
                        .padding(horizontal = 24.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.Bottom,
                ) {
                    scrubber()
                }
            }
        }
    }
    }
}

/**
 * What stands in for a music video until its first frame lands: black, with a
 * spinner, rather than the still artwork. Shared by the portrait card and the
 * fullscreen landscape player.
 */
@Composable
internal fun VideoLoadingBackdrop(modifier: Modifier = Modifier) {
    Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        ExpressiveLoadingIndicator(
            color = Color.White,
            size = 44.dp,
            contained = true,
            containerColor = Color.White.copy(alpha = 0.14f),
        )
    }
}

/**
 * Translucent pill/circle surface matching PrismTube's exact `videoControlFrost`
 * blur values (`34.dp` radius, `0.125f` input scale, `0.38f` dark / `0.55f`
 * light glass alpha, `0.5.dp` hairline rim) tinted with the player's 3-dots
 * overlay menu palette.
 */
@OptIn(ExperimentalHazeApi::class)
@Composable
internal fun VideoGlassPill(
    shape: Shape = RoundedCornerShape(50),
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    contentAlignment: Alignment = Alignment.Center,
    content: @Composable BoxScope.() -> Unit,
) {
    val reduceDynamicBlur by PlayerSettings.reduceDynamicBlur.collectAsStateWithLifecycle()
    val videoHaze = LocalVideoBackdropHaze.current
    val overlayPalette = LocalPlayerOverlayPalette.current
    val scheme = MaterialTheme.colorScheme
    val baseTint = overlayPalette?.let {
        lerp(it.background, it.elevated, 0.62f)
    } ?: expressivePlayerFrostFill(scheme)
    val baseIsLight = baseTint.luminance() >= 0.5f
    val glassTint = baseTint.copy(alpha = if (baseIsLight) 0.40f else 0.28f)
    val fallbackTint = baseTint.copy(alpha = if (baseIsLight) 0.55f else 0.42f)
    val rimColor = Color.White.copy(alpha = 0.12f)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (onClick != null && pressed) 0.84f else 1f,
        animationSpec = ExpressiveMotion.fastSpatial(),
        label = "videoGlassPillPress",
    )
    val useBlur = !reduceDynamicBlur && videoHaze != null
    Box(
        modifier = modifier
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .clip(shape)
            .then(
                if (useBlur) {
                    Modifier.optimizedHazeEffect(
                        state = videoHaze,
                        style = HazeStyle(
                            backgroundColor = Color.Transparent,
                            tints = listOf(HazeTint(glassTint)),
                            blurRadius = VIDEO_CONTROL_BLUR,
                            noiseFactor = 0f,
                            fallbackTint = HazeTint(fallbackTint),
                        ),
                    ) {
                        inputScale = HazeInputScale.Fixed(VIDEO_CONTROL_BACKDROP_SCALE)
                        canDrawArea = { true }
                    }
                } else {
                    Modifier.background(fallbackTint, shape)
                },
            )
            .border(0.5.dp, rimColor, shape)
            .then(
                if (onClick != null) {
                    Modifier.clickable(
                        interactionSource = interaction,
                        indication = null,
                        onClick = onClick,
                    )
                } else {
                    Modifier
                },
            ),
        contentAlignment = contentAlignment,
        content = content,
    )
}

/** Exact blur radius and input scale from PrismTube's `AndroidPlayerHost.videoControlFrost`. */
private val VIDEO_CONTROL_BLUR = 34.dp
private const val VIDEO_CONTROL_BACKDROP_SCALE = 0.125f

private fun formatVideoTime(ms: Long): String {
    val totalSec = (ms / 1_000L).coerceAtLeast(0L)
    val hours = totalSec / 3_600L
    val minutes = (totalSec % 3_600L) / 60L
    val seconds = totalSec % 60L
    return if (hours > 0L) {
        "$hours:${minutes.toString().padStart(2, '0')}:${seconds.toString().padStart(2, '0')}"
    } else {
        "$minutes:${seconds.toString().padStart(2, '0')}"
    }
}

/**
 * Fullscreen video capsule scrubber matching PrismTube: floating elapsed and
 * total/remaining time pills above a rounded capsule bar with a thick vertical
 * pill thumb and rounded track.
 */
@Composable
internal fun VideoCapsuleProgressBar(
    shown: () -> Float,
    durationMs: Long,
    onScrub: (Float) -> Unit,
    onScrubFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val defaultShowTotal by PlayerSettings.showTotalDuration.collectAsStateWithLifecycle()
    var showTotalDuration by remember(defaultShowTotal) { mutableStateOf(defaultShowTotal) }
    val progress = shown().coerceIn(0f, 1f)
    val elapsedMs = if (durationMs > 0L) (progress * durationMs).toLong() else 0L
    val elapsedLabel = formatVideoTime(elapsedMs)
    val totalLabel = if (durationMs > 0L) {
        if (showTotalDuration) {
            formatVideoTime(durationMs)
        } else {
            "-${formatVideoTime((durationMs - elapsedMs).coerceAtLeast(0L))}"
        }
    } else {
        null
    }
    val overlayPalette = LocalPlayerOverlayPalette.current
    val scheme = MaterialTheme.colorScheme
    val accentColor = overlayPalette?.accent ?: lerp(scheme.primary, Color.White, 0.25f)
    val inactiveTrackColor = overlayPalette?.accent?.copy(alpha = 0.24f)
        ?: scheme.onPrimaryContainer.copy(alpha = 0.24f)
    val contentTint = Color.White.copy(alpha = 0.94f)
    val timeTextStyle = MaterialTheme.typography.labelMedium.copy(
        fontFeatureSettings = "tnum",
        fontWeight = FontWeight.SemiBold,
    )
    val latestOnScrub by rememberUpdatedState(onScrub)
    val latestOnScrubFinished by rememberUpdatedState(onScrubFinished)

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            VideoGlassPill(
                shape = RoundedCornerShape(50),
                modifier = Modifier.height(30.dp),
            ) {
                Text(
                    text = elapsedLabel,
                    color = contentTint,
                    style = timeTextStyle,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
            }
            if (totalLabel != null) {
                VideoGlassPill(
                    shape = RoundedCornerShape(50),
                    onClick = { showTotalDuration = !showTotalDuration },
                    modifier = Modifier.height(30.dp),
                ) {
                    Text(
                        text = totalLabel,
                        color = contentTint,
                        style = timeTextStyle,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 12.dp),
                    )
                }
            }
        }

        VideoGlassPill(
            shape = RoundedCornerShape(50),
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight()
                    .padding(horizontal = 16.dp)
                    .pointerInput(Unit) {
                        detectTapGestures { offset ->
                            val f = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                            latestOnScrub(f)
                            latestOnScrubFinished()
                        }
                    }
                    .pointerInput(Unit) {
                        detectHorizontalDragGestures(
                            onDragEnd = { latestOnScrubFinished() },
                            onDragCancel = { latestOnScrubFinished() },
                            onHorizontalDrag = { change, _ ->
                                change.consume()
                                val f = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                                latestOnScrub(f)
                            },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                Canvas(modifier = Modifier.fillMaxWidth().height(24.dp)) {
                    val trackHeight = 14.dp.toPx()
                    val trackTop = (size.height - trackHeight) / 2f
                    val trackCorner = CornerRadius(4.dp.toPx(), 4.dp.toPx())
                    val thumbWidth = 4.dp.toPx()
                    val thumbHeight = 22.dp.toPx()
                    val thumbGap = 4.dp.toPx()
                    val usableWidth = (size.width - thumbWidth).coerceAtLeast(1f)
                    val thumbX = (usableWidth * progress).coerceIn(0f, usableWidth)

                    val activeWidth = (thumbX - thumbGap).coerceAtLeast(0f)
                    if (activeWidth > 1f) {
                        drawRoundRect(
                            color = accentColor,
                            topLeft = Offset(0f, trackTop),
                            size = Size(activeWidth, trackHeight),
                            cornerRadius = trackCorner,
                        )
                    }

                    val inactiveStart = thumbX + thumbWidth + thumbGap
                    val inactiveWidth = (size.width - inactiveStart).coerceAtLeast(0f)
                    if (inactiveWidth > 1f) {
                        drawRoundRect(
                            color = inactiveTrackColor,
                            topLeft = Offset(inactiveStart, trackTop),
                            size = Size(inactiveWidth, trackHeight),
                            cornerRadius = trackCorner,
                        )
                        val dotRadius = 2.dp.toPx()
                        drawCircle(
                            color = accentColor.copy(alpha = 0.85f),
                            radius = dotRadius,
                            center = Offset(size.width - dotRadius * 2.5f, size.height / 2f),
                        )
                    }

                    drawRoundRect(
                        color = accentColor,
                        topLeft = Offset(thumbX, (size.height - thumbHeight) / 2f),
                        size = Size(thumbWidth, thumbHeight),
                        cornerRadius = CornerRadius(thumbWidth / 2f, thumbWidth / 2f),
                    )
                }
            }
        }
    }
}

/**
 * The two circular glass buttons in a music video's top-right corner:
 * settings (video quality) and the full-screen toggle beside it, matching
 * PrismTube's player chrome.
 */
@Composable
internal fun VideoCornerControls(
    fullscreen: Boolean,
    onToggleFullscreen: () -> Unit,
    onOpenQuality: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val buttonSize = if (fullscreen) 36.dp else 32.dp
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        VideoGlassPill(
            shape = CircleShape,
            onClick = onOpenQuality,
            modifier = Modifier.size(buttonSize),
        ) {
            Icon(
                imageVector = Icons.Rounded.Settings,
                contentDescription = stringResource(Res.string.video_quality),
                tint = Color.White,
                modifier = Modifier.size(18.dp),
            )
        }
        VideoGlassPill(
            shape = CircleShape,
            onClick = onToggleFullscreen,
            modifier = Modifier.size(buttonSize),
        ) {
            Icon(
                imageVector = if (fullscreen) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

/** What the quality sheet says is playing: the held height, else the one on screen. */
private fun MusicVideoQualityUi.selected(): Int? =
    if (held == null || held !in heights) activeHeight else held

/**
 * The quality list styled with PrismTube's M3E segmented cards: Auto, then every
 * height this video offers, the active one highlighted. Picking one holds it from
 * now on — for the next music video / live performance too, where available.
 */
@Composable
internal fun VideoQualitySheet(hazeState: HazeState, onDismiss: () -> Unit) {
    val quality by PlayerPlatform.host.musicVideoQuality.collectAsStateWithLifecycle()
    val selected = quality.selected()
    PlayerDrawer(
        hazeState = hazeState,
        title = stringResource(Res.string.video_quality),
        onDismiss = onDismiss,
    ) {
        val entries = buildList<Triple<String, String?, Pair<Boolean, () -> Unit>>> {
            add(
                Triple(
                    stringResource(Res.string.video_quality_auto),
                    if (quality.held == null) selected?.let(::videoQualityLabel) else null,
                    (quality.held == null) to {
                        PlayerPlatform.host.setMusicVideoQuality(null)
                        onDismiss()
                    },
                ),
            )
            quality.heights.forEach { height ->
                add(
                    Triple(
                        videoQualityLabel(height),
                        "${height}p",
                        (quality.held != null && selected == height) to {
                            PlayerPlatform.host.setMusicVideoQuality(height)
                            onDismiss()
                        },
                    ),
                )
            }
        }
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(2.5.dp),
        ) {
            entries.forEachIndexed { index, (name, detail, meta) ->
                val (active, onSelect) = meta
                val top = if (index == 0) 20.dp else 4.dp
                val bottom = if (index == entries.lastIndex) 20.dp else 4.dp
                val shape = if (entries.size <= 1) {
                    RoundedCornerShape(20.dp)
                } else {
                    RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom)
                }
                QualityRow(
                    name = name,
                    detail = detail,
                    active = active,
                    shape = shape,
                    onSelect = onSelect,
                )
            }
        }
    }
}

/** One row of [VideoQualitySheet], styled with PrismTube's M3E segmented cards. */
@Composable
private fun QualityRow(
    name: String,
    detail: String?,
    active: Boolean,
    shape: RoundedCornerShape = ROW_SHAPE,
    onSelect: () -> Unit,
) {
    val haptics = rememberHaptics()
    val scheme = MaterialTheme.colorScheme
    val overlayPalette = LocalPlayerOverlayPalette.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val rowScale by animateFloatAsState(
        targetValue = if (pressed) 0.96f else 1f,
        animationSpec = ExpressiveMotion.fastSpatial(),
        label = "qualityRowScale",
    )
    val rowShape = if (active) RoundedCornerShape(16.dp) else shape
    val rowBg by animateColorAsState(
        targetValue = if (overlayPalette != null) {
            if (active) {
                lerp(overlayPalette.background, overlayPalette.accent, 0.28f).copy(alpha = 0.92f)
            } else {
                overlayPalette.elevated.copy(alpha = 0.55f)
            }
        } else {
            if (active) {
                lerp(scheme.primaryContainer, scheme.primary, 0.20f).copy(alpha = 0.88f)
            } else {
                scheme.surfaceContainerHighest.copy(alpha = 0.42f)
            }
        },
        animationSpec = ExpressiveMotion.fastEffects(),
        label = "qualityRowBg",
    )
    val rowBorder by animateColorAsState(
        targetValue = if (overlayPalette != null) {
            if (active) {
                overlayPalette.accent.copy(alpha = 0.50f)
            } else {
                Color.White.copy(alpha = 0.08f)
            }
        } else {
            if (active) {
                scheme.primary.copy(alpha = 0.36f)
            } else {
                scheme.outlineVariant.copy(alpha = 0.16f)
            }
        },
        animationSpec = ExpressiveMotion.fastEffects(),
        label = "qualityRowBorder",
    )
    val labelColor = overlayPalette?.onBackground ?: if (active) scheme.onPrimaryContainer else scheme.onSurface
    val detailColor = if (overlayPalette != null) {
        if (active) overlayPalette.accent else overlayPalette.onBackgroundVariant
    } else {
        if (active) scheme.onPrimaryContainer.copy(alpha = 0.80f) else scheme.onSurfaceVariant
    }
    val checkTint = overlayPalette?.accent ?: scheme.onPrimaryContainer
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer {
                scaleX = rowScale
                scaleY = rowScale
            }
            .clip(rowShape)
            .background(rowBg)
            .border(if (active) 1.dp else 0.5.dp, rowBorder, rowShape)
            .clickable(
                interactionSource = interaction,
                indication = null,
            ) {
                haptics.play(Haptic.Select)
                onSelect()
            }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = name,
            style = MaterialTheme.typography.bodyLarge.copy(
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            ),
            color = labelColor,
            maxLines = 1,
            modifier = Modifier.weight(1f),
        )
        if (detail != null) {
            Text(
                text = detail,
                style = MaterialTheme.typography.labelMedium,
                color = detailColor,
                modifier = Modifier.padding(horizontal = 10.dp),
            )
        }
        Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
            if (active) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    tint = checkTint,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}
