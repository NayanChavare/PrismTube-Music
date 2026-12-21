package com.music.bitchord.ui.components

import android.os.Build
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.music.bitchord.ui.haptics.Haptic
import com.music.bitchord.ui.haptics.rememberHaptics
import com.music.bitchord.ui.theme.LocalMaterialExpressive

internal enum class AndroidSwitchStyle {
    LEGACY,
    ANDROID_12,
    EXPRESSIVE,
}

internal fun androidSwitchStyle(sdkInt: Int = Build.VERSION.SDK_INT): AndroidSwitchStyle = when {
    sdkInt >= Build.VERSION_CODES.BAKLAVA -> AndroidSwitchStyle.EXPRESSIVE
    sdkInt >= Build.VERSION_CODES.S -> AndroidSwitchStyle.ANDROID_12
    else -> AndroidSwitchStyle.LEGACY
}

/**
 * App switch control matching the host Android version:
 * - Android 16+ (API 36+): Material 3 Expressive pill switch with outlined
 *   unchecked track, spring-sized thumb, and checkmark icon when on.
 * - Android 12–15 (API 31–35): Material You pill switch with solid circular thumb.
 * - Android 8–11 (API ≤ 30): Classic Material 2 thin-track switch.
 *
 * When AMOLED (monochrome) mode is active (`!LocalMaterialExpressive.current`),
 * switches use Android's neutral monochrome tonal palette instead of dynamic color.
 */
@Composable
fun IosSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    @Suppress("UNUSED_PARAMETER") thumbContent: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
    @Suppress("UNUSED_PARAMETER") colors: SwitchColors? = null,
) {
    when (androidSwitchStyle()) {
        AndroidSwitchStyle.EXPRESSIVE -> ExpressiveSwitch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = modifier,
            enabled = enabled,
        )
        AndroidSwitchStyle.ANDROID_12 -> Android12Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = modifier,
            enabled = enabled,
        )
        AndroidSwitchStyle.LEGACY -> Material2Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = modifier,
            enabled = enabled,
        )
    }
}

@Composable
private fun SwitchHaptics(checked: Boolean) {
    val haptics = rememberHaptics()
    // Skips the first run, so a switch scrolling into view stays quiet.
    var settled by remember { mutableStateOf(false) }
    LaunchedEffect(checked) {
        if (settled) haptics.play(if (checked) Haptic.ToggleOn else Haptic.ToggleOff)
        settled = true
    }
}

private fun Modifier.switchToggleable(
    checked: Boolean,
    enabled: Boolean,
    interaction: MutableInteractionSource,
    onCheckedChange: ((Boolean) -> Unit)?,
): Modifier = if (onCheckedChange != null) {
    this
        .minimumInteractiveComponentSize()
        .toggleable(
            value = checked,
            enabled = enabled,
            interactionSource = interaction,
            indication = null,
            role = Role.Switch,
            onValueChange = onCheckedChange,
        )
} else {
    this
}

/**
 * Android 16/17 Material 3 Expressive switch: 52×32dp pill track, 2dp outline
 * when unchecked, spring-sized thumb (16dp off / 24dp on / 28dp pressed), and
 * checkmark glyph when checked.
 */
@Composable
private fun ExpressiveSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val scheme = MaterialTheme.colorScheme
    val expressive = LocalMaterialExpressive.current
    val dark = scheme.background.luminance() < 0.5f

    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val position by animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 650f),
        label = "m3eSwitchPos",
    )
    val thumbSize by animateDpAsState(
        targetValue = when {
            pressed -> M3eThumbPressedSize
            checked -> M3eThumbCheckedSize
            else -> M3eThumbUncheckedSize
        },
        animationSpec = spring(dampingRatio = 0.68f, stiffness = 750f),
        label = "m3eSwitchThumbSize",
    )
    val checkAlpha by animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.75f, stiffness = 700f),
        label = "m3eSwitchCheckAlpha",
    )
    val trackOnColor = when {
        expressive -> scheme.primary
        dark -> MonoDarkOnTrack
        else -> MonoLightOnTrack
    }
    val trackOffColor = when {
        expressive -> scheme.surfaceContainerHighest
        dark -> MonoDarkOffTrack
        else -> MonoLightOffTrack
    }
    val outlineOffColor = when {
        expressive -> scheme.outline
        dark -> MonoDarkOutline
        else -> MonoLightOutline
    }
    val thumbOnColor = when {
        expressive -> scheme.onPrimary
        dark -> MonoDarkOnThumb
        else -> MonoLightOnThumb
    }
    val checkTint = trackOnColor

    val trackColor by animateColorAsState(
        targetValue = if (checked) trackOnColor else trackOffColor,
        label = "m3eSwitchTrack",
    )
    val borderColor by animateColorAsState(
        targetValue = if (checked) Color.Transparent else outlineOffColor,
        label = "m3eSwitchBorder",
    )
    val thumbColor by animateColorAsState(
        targetValue = if (checked) thumbOnColor else outlineOffColor,
        label = "m3eSwitchThumbColor",
    )
    val ltr = LocalLayoutDirection.current == LayoutDirection.Ltr
    SwitchHaptics(checked)

    Box(
        modifier = modifier
            .graphicsLayer { alpha = if (enabled) 1f else 0.38f }
            .switchToggleable(checked, enabled, interaction, onCheckedChange)
            .size(M3eTrackWidth, M3eTrackHeight)
            .clip(CircleShape)
            .background(trackColor)
            .border(M3eBorderWidth, borderColor, CircleShape),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            modifier = Modifier
                .graphicsLayer {
                    val slotWidth = M3eTrackHeight.toPx()
                    val startCenter = slotWidth / 2f
                    val endCenter = M3eTrackWidth.toPx() - slotWidth / 2f
                    val centerX = startCenter + (endCenter - startCenter) * position
                    val x = centerX - thumbSize.toPx() / 2f
                    translationX = if (ltr) x else -x
                }
                .size(thumbSize)
                .background(thumbColor, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (checkAlpha > 0.01f) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    tint = checkTint,
                    modifier = Modifier
                        .size(M3eIconSize)
                        .graphicsLayer {
                            alpha = checkAlpha
                            val s = 0.6f + 0.4f * checkAlpha
                            scaleX = s
                            scaleY = s
                        },
                )
            }
        }
    }
}

/**
 * Android 12–15 Material You switch: 52×28dp borderless pill track with a
 * solid 20dp circular thumb and no checkmark icon.
 */
@Composable
private fun Android12Switch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val scheme = MaterialTheme.colorScheme
    val expressive = LocalMaterialExpressive.current
    val dark = scheme.background.luminance() < 0.5f

    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val position by animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.78f, stiffness = 700f),
        label = "a12SwitchPos",
    )
    val thumbScale by animateFloatAsState(
        targetValue = if (pressed) 1.08f else 1f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 800f),
        label = "a12SwitchScale",
    )
    // Real Android 12 SettingsLib uses a darker accent track with a bright
    // accent thumb when ON, and a distinct mid-tone track (not surfaceVariant,
    // which matches the settings card background) with a softer thumb when OFF.
    val trackColor by animateColorAsState(
        targetValue = when {
            checked && expressive && dark -> lerp(scheme.primaryContainer, scheme.primary, 0.18f)
            checked && expressive -> scheme.primary
            checked && dark -> Mono12DarkOnTrack
            checked -> Mono12LightOnTrack
            expressive && dark -> lerp(scheme.surfaceVariant, scheme.onSurface, 0.24f)
            expressive -> lerp(scheme.onSurfaceVariant, scheme.surfaceVariant, 0.22f)
            dark -> Mono12DarkOffTrack
            else -> Mono12LightOffTrack
        },
        label = "a12SwitchTrack",
    )
    val thumbColor by animateColorAsState(
        targetValue = when {
            checked && expressive && dark -> scheme.primary
            checked && expressive -> lerp(scheme.primaryContainer, scheme.inversePrimary, 0.65f)
            checked && dark -> Mono12DarkOnThumb
            checked -> Mono12LightOnThumb
            expressive && dark -> lerp(scheme.onSurfaceVariant, scheme.onSurface, 0.35f)
            expressive -> lerp(scheme.surface, scheme.onSurfaceVariant, 0.22f)
            dark -> Mono12DarkOffThumb
            else -> Mono12LightOffThumb
        },
        label = "a12SwitchThumb",
    )
    val ltr = LocalLayoutDirection.current == LayoutDirection.Ltr
    SwitchHaptics(checked)

    Box(
        modifier = modifier
            .graphicsLayer { alpha = if (enabled) 1f else 0.38f }
            .switchToggleable(checked, enabled, interaction, onCheckedChange)
            .size(A12TrackWidth, A12TrackHeight)
            .clip(CircleShape)
            .background(trackColor),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            modifier = Modifier
                .graphicsLayer {
                    val travel = (A12TrackWidth - A12ThumbSize - A12ThumbPadding * 2).toPx()
                    val x = A12ThumbPadding.toPx() + travel * position
                    translationX = if (ltr) x else -x
                    scaleX = thumbScale
                    scaleY = thumbScale
                }
                .size(A12ThumbSize)
                .background(thumbColor, CircleShape),
        )
    }
}

/**
 * Android 8–11 classic Material 2 switch: thin 36×14dp pill track with a
 * raised 20dp circular thumb.
 */
@Composable
private fun Material2Switch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val scheme = MaterialTheme.colorScheme
    val dark = scheme.background.luminance() < 0.5f

    val interaction = remember { MutableInteractionSource() }
    val position by animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.8f, stiffness = 720f),
        label = "m2SwitchPos",
    )
    val trackColor by animateColorAsState(
        targetValue = when {
            checked && dark -> Mono12DarkOnTrack.copy(alpha = 0.50f)
            checked -> MonoLightOnTrack.copy(alpha = 0.45f)
            dark -> Color.White.copy(alpha = 0.30f)
            else -> Color.Black.copy(alpha = 0.26f)
        },
        label = "m2SwitchTrack",
    )
    val thumbColor by animateColorAsState(
        targetValue = when {
            checked && dark -> Color.White
            checked -> MonoLightOnTrack
            dark -> Color(0xFFBDBDBD)
            else -> Color(0xFFFAFAFA)
        },
        label = "m2SwitchThumb",
    )
    val ltr = LocalLayoutDirection.current == LayoutDirection.Ltr
    SwitchHaptics(checked)

    Box(
        modifier = modifier
            .graphicsLayer { alpha = if (enabled) 1f else 0.38f }
            .switchToggleable(checked, enabled, interaction, onCheckedChange)
            .size(M2ContainerWidth, M2ThumbSize),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            modifier = Modifier
                .size(M2TrackWidth, M2TrackHeight)
                .clip(CircleShape)
                .background(trackColor),
        )
        Box(
            modifier = Modifier
                .graphicsLayer {
                    val travel = (M2ContainerWidth - M2ThumbSize).toPx()
                    val x = travel * position
                    translationX = if (ltr) x else -x
                }
                .size(M2ThumbSize)
                .shadow(2.dp, CircleShape)
                .background(thumbColor, CircleShape),
        )
    }
}

// Android Monochrome tonal switch colors for AMOLED mode.
private val MonoDarkOnTrack = Color(0xFFFFFFFF)
private val MonoDarkOnThumb = Color(0xFF000000)
private val MonoDarkOffTrack = Color(0xFF1F1F1F)
private val MonoDarkOutline = Color(0xFF919191)

private val MonoLightOnTrack = Color(0xFF1B1B1B)
private val MonoLightOnThumb = Color(0xFFFFFFFF)
private val MonoLightOffTrack = Color(0xFFE6E6E6)
private val MonoLightOutline = Color(0xFF747474)

private val Mono12DarkOnTrack = Color(0xFF4F4F4F)
private val Mono12DarkOnThumb = Color(0xFFFFFFFF)
private val Mono12DarkOffTrack = Color(0xFF3E3E3E)
private val Mono12DarkOffThumb = Color(0xFFA8A8A8)
private val Mono12LightOnTrack = Color(0xFF303030)
private val Mono12LightOnThumb = Color(0xFFECECEC)
private val Mono12LightOffTrack = Color(0xFF6E6E6E)
private val Mono12LightOffThumb = Color(0xFFDADADA)

private val M3eTrackWidth = 52.dp
private val M3eTrackHeight = 32.dp
private val M3eThumbUncheckedSize = 16.dp
private val M3eThumbCheckedSize = 24.dp
private val M3eThumbPressedSize = 28.dp
private val M3eIconSize = 16.dp
private val M3eBorderWidth = 2.dp

private val A12TrackWidth = 52.dp
private val A12TrackHeight = 28.dp
private val A12ThumbSize = 20.dp
private val A12ThumbPadding = 4.dp

private val M2ContainerWidth = 36.dp
private val M2TrackWidth = 36.dp
private val M2TrackHeight = 14.dp
private val M2ThumbSize = 20.dp
