package com.music.bitchord.ui.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.net.Uri
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.SingletonImageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.toBitmap
import com.music.bitchord.R
import com.music.bitchord.data.LocalPlaylistArtworkStore
import com.music.bitchord.ui.icons.SfIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

data class CustomizeArtworkTarget(
    val browseId: String,
    val title: String,
    val fallbackThumbnailUrl: String?,
)

enum class ArtworkPatternStyle(@param:StringRes val labelRes: Int) {
    AURORA(R.string.artwork_style_aurora),
    RIBBON(R.string.artwork_style_ribbon),
    BAUHAUS(R.string.artwork_style_geometry),
    SOLAR_RINGS(R.string.artwork_style_rings),
    MESH(R.string.artwork_style_mesh),
    SPECTRUM(R.string.artwork_style_spectrum),
    STUDIO_SPLIT(R.string.artwork_style_studio),
    CRYSTAL(R.string.artwork_style_crystal),
}

data class ArtworkColorTheme(
    val id: String,
    @param:StringRes val labelRes: Int,
    val bgStart: Int,
    val bgEnd: Int,
    val accent1: Int,
    val accent2: Int,
    val accent3: Int,
)

private val CURATED_THEMES = listOf(
    ArtworkColorTheme(
        id = "sunset",
        labelRes = R.string.artwork_theme_sunset,
        bgStart = 0xFFFF3B30.toInt(),
        bgEnd = 0xFF7A1FA2.toInt(),
        accent1 = 0xFFFF9500.toInt(),
        accent2 = 0xFFFF2D55.toInt(),
        accent3 = 0xFFFFCC00.toInt(),
    ),
    ArtworkColorTheme(
        id = "berry",
        labelRes = R.string.artwork_theme_berry,
        bgStart = 0xFFD91E75.toInt(),
        bgEnd = 0xFF3E187A.toInt(),
        accent1 = 0xFFFF4F9A.toInt(),
        accent2 = 0xFF7F53AC.toInt(),
        accent3 = 0xFFFFB5D8.toInt(),
    ),
    ArtworkColorTheme(
        id = "mint",
        labelRes = R.string.artwork_theme_mint,
        bgStart = 0xFF00B4D8.toInt(),
        bgEnd = 0xFF0B4F6C.toInt(),
        accent1 = 0xFF34E89E.toInt(),
        accent2 = 0xFF00F5D4.toInt(),
        accent3 = 0xFFB8F2E6.toInt(),
    ),
    ArtworkColorTheme(
        id = "sapphire",
        labelRes = R.string.artwork_theme_sapphire,
        bgStart = 0xFF1A4CFF.toInt(),
        bgEnd = 0xFF0A1138.toInt(),
        accent1 = 0xFF54A0FF.toInt(),
        accent2 = 0xFF5F27CD.toInt(),
        accent3 = 0xFF82CCDD.toInt(),
    ),
    ArtworkColorTheme(
        id = "solar",
        labelRes = R.string.artwork_theme_solar,
        bgStart = 0xFFFF7A00.toInt(),
        bgEnd = 0xFF8C1C13.toInt(),
        accent1 = 0xFFFFD60A.toInt(),
        accent2 = 0xFFFF4D00.toInt(),
        accent3 = 0xFFFFF3B0.toInt(),
    ),
    ArtworkColorTheme(
        id = "ultraviolet",
        labelRes = R.string.artwork_theme_ultraviolet,
        bgStart = 0xFF6D28D9.toInt(),
        bgEnd = 0xFF140F2D.toInt(),
        accent1 = 0xFFC084FC.toInt(),
        accent2 = 0xFFEC4899.toInt(),
        accent3 = 0xFF38BDF8.toInt(),
    ),
    ArtworkColorTheme(
        id = "crimson",
        labelRes = R.string.artwork_theme_crimson,
        bgStart = 0xFFEA1D2C.toInt(),
        bgEnd = 0xFF28060A.toInt(),
        accent1 = 0xFFFF5E5B.toInt(),
        accent2 = 0xFFFFD166.toInt(),
        accent3 = 0xFFFFB4A2.toInt(),
    ),
    ArtworkColorTheme(
        id = "neon",
        labelRes = R.string.artwork_theme_neon,
        bgStart = 0xFF111827.toInt(),
        bgEnd = 0xFF050814.toInt(),
        accent1 = 0xFF00F5A0.toInt(),
        accent2 = 0xFF00D9F5.toInt(),
        accent3 = 0xFFFF3CAC.toInt(),
    ),
)

/**
 * Apple Music iOS 17.1+ inspired colorful local-only artwork studio for device
 * and imported local playlists.
 */
@Composable
fun LocalPlaylistArtworkSheet(
    target: CustomizeArtworkTarget,
    hasCustomCover: Boolean,
    onSaved: (String) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var matchedTheme by remember(target.browseId, target.fallbackThumbnailUrl) {
        mutableStateOf<ArtworkColorTheme?>(null)
    }
    LaunchedEffect(target.browseId, target.fallbackThumbnailUrl) {
        val url = target.fallbackThumbnailUrl ?: return@LaunchedEffect
        matchedTheme = extractThemeFromImageUrl(context, url)
    }

    val themes = remember(matchedTheme) {
        listOfNotNull(matchedTheme) + CURATED_THEMES
    }

    var selectedStyle by remember(target.browseId) { mutableStateOf(ArtworkPatternStyle.AURORA) }
    var selectedThemeId by remember(target.browseId, matchedTheme) {
        mutableStateOf(matchedTheme?.id ?: CURATED_THEMES.first().id)
    }
    var showTitle by remember(target.browseId) { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }

    val selectedTheme = themes.firstOrNull { it.id == selectedThemeId } ?: themes.first()

    val previewBitmap = remember(selectedStyle, selectedTheme, showTitle, target.title) {
        renderLocalPlaylistArtworkBitmap(
            sizePx = 512,
            title = target.title,
            style = selectedStyle,
            theme = selectedTheme,
            showTitle = showTitle,
        )
    }

    val photoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri: Uri? ->
        if (uri == null || saving) return@rememberLauncherForActivityResult
        saving = true
        scope.launch {
            val savedUrl = withContext(Dispatchers.IO) {
                LocalPlaylistArtworkStore.saveImageUri(context, target.browseId, uri)
            }
            saving = false
            if (savedUrl != null) onSaved(savedUrl)
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(R.string.customize_artwork),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = target.title,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(16.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth(0.56f)
                .aspectRatio(1f)
                .shadow(14.dp, RoundedCornerShape(20.dp))
                .clip(RoundedCornerShape(20.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        ) {
            Image(
                bitmap = previewBitmap.asImageBitmap(),
                contentDescription = target.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }

        Spacer(Modifier.height(18.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.artwork_style),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val chipInteraction = remember { MutableInteractionSource() }
            val chipPressed by chipInteraction.collectIsPressedAsState()
            val chipCorner by animateDpAsState(
                targetValue = when {
                    chipPressed -> 8.dp
                    showTitle -> 10.dp
                    else -> 20.dp
                },
                animationSpec = ExpressiveMotion.fastSpatial(),
                label = "artworkChipCorner",
            )
            val chipScale by animateFloatAsState(
                targetValue = if (chipPressed) 0.92f else 1f,
                animationSpec = ExpressiveMotion.fastSpatial(),
                label = "artworkChipScale",
            )
            val chipBg by animateColorAsState(
                targetValue = if (showTitle) {
                    MaterialTheme.colorScheme.secondaryContainer
                } else {
                    androidx.compose.ui.graphics.Color.Transparent
                },
                animationSpec = ExpressiveMotion.fastEffects(),
                label = "artworkChipBg",
            )
            val chipFg by animateColorAsState(
                targetValue = if (showTitle) {
                    MaterialTheme.colorScheme.onSecondaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                animationSpec = ExpressiveMotion.fastEffects(),
                label = "artworkChipFg",
            )
            val chipShape = RoundedCornerShape(chipCorner)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .graphicsLayer {
                        scaleX = chipScale
                        scaleY = chipScale
                    }
                    .clip(chipShape)
                    .background(chipBg)
                    .then(
                        if (showTitle) Modifier
                        else Modifier.border(1.dp, MaterialTheme.colorScheme.outline, chipShape),
                    )
                    .clickable(
                        interactionSource = chipInteraction,
                        indication = LocalIndication.current,
                    ) { showTitle = !showTitle }
                    .padding(horizontal = 14.dp, vertical = 7.dp),
            ) {
                Text(
                    text = stringResource(R.string.artwork_show_title),
                    style = MaterialTheme.typography.labelLarge,
                    color = chipFg,
                )
            }
        }

        Spacer(Modifier.height(8.dp))

        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(horizontal = 2.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            items(ArtworkPatternStyle.entries, key = { it.name }) { style ->
                val thumb = remember(style, selectedTheme) {
                    renderLocalPlaylistArtworkBitmap(
                        sizePx = 144,
                        title = target.title,
                        style = style,
                        theme = selectedTheme,
                        showTitle = false,
                    )
                }
                val active = style == selectedStyle
                val styleCorner by animateDpAsState(
                    targetValue = if (active) 18.dp else 12.dp,
                    animationSpec = ExpressiveMotion.fastSpatial(),
                    label = "artworkStyleCorner",
                )
                val styleShape = RoundedCornerShape(styleCorner)
                val styleInteraction = remember { MutableInteractionSource() }
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .expressivePressScale(styleInteraction, targetScale = 0.93f)
                        .clip(RoundedCornerShape(18.dp))
                        .clickable(
                            interactionSource = styleInteraction,
                            indication = androidx.compose.foundation.LocalIndication.current,
                        ) { selectedStyle = style }
                        .padding(4.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(64.dp)
                            .clip(styleShape)
                            .then(
                                if (active) {
                                    Modifier.border(
                                        2.5.dp,
                                        MaterialTheme.colorScheme.primary,
                                        styleShape,
                                    )
                                } else {
                                    Modifier
                                },
                            ),
                    ) {
                        Image(
                            bitmap = thumb.asImageBitmap(),
                            contentDescription = stringResource(style.labelRes),
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(style.labelRes),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (active) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        Text(
            text = stringResource(R.string.artwork_colors),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.align(Alignment.Start),
        )
        Spacer(Modifier.height(8.dp))

        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(horizontal = 2.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            items(themes, key = { it.id }) { theme ->
                val active = theme.id == selectedTheme.id
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { selectedThemeId = theme.id }
                        .padding(horizontal = 2.dp, vertical = 4.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(
                                Brush.linearGradient(
                                    listOf(
                                        ComposeColor(theme.bgStart),
                                        ComposeColor(theme.accent1),
                                        ComposeColor(theme.bgEnd),
                                    ),
                                ),
                            )
                            .then(
                                if (active) {
                                    Modifier.border(
                                        2.5.dp,
                                        MaterialTheme.colorScheme.onBackground,
                                        CircleShape,
                                    )
                                } else {
                                    Modifier.border(
                                        0.8.dp,
                                        MaterialTheme.colorScheme.outlineVariant,
                                        CircleShape,
                                    )
                                },
                            ),
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(theme.labelRes),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (active) {
                            MaterialTheme.colorScheme.onBackground
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
        }

        Spacer(Modifier.height(20.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val pickInteraction = remember { MutableInteractionSource() }
            val pickPressed by pickInteraction.collectIsPressedAsState()
            val pickCorner by animateDpAsState(
                targetValue = if (pickPressed) 12.dp else 24.dp,
                animationSpec = ExpressiveMotion.fastSpatial(),
                label = "artworkPickCorner",
            )
            val pickScale by animateFloatAsState(
                targetValue = if (pickPressed) 0.94f else 1f,
                animationSpec = ExpressiveMotion.fastSpatial(),
                label = "artworkPickScale",
            )
            OutlinedButton(
                onClick = {
                    photoPicker.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                    )
                },
                enabled = !saving,
                interactionSource = pickInteraction,
                shape = RoundedCornerShape(pickCorner),
                modifier = Modifier
                    .weight(1f)
                    .graphicsLayer {
                        scaleX = pickScale
                        scaleY = pickScale
                    },
            ) {
                Icon(
                    imageVector = SfIcons.Appearance,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.artwork_choose_photo),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val saveInteraction = remember { MutableInteractionSource() }
            val savePressed by saveInteraction.collectIsPressedAsState()
            val saveCorner by animateDpAsState(
                targetValue = if (savePressed) 12.dp else 24.dp,
                animationSpec = ExpressiveMotion.fastSpatial(),
                label = "artworkSaveCorner",
            )
            val saveScale by animateFloatAsState(
                targetValue = if (savePressed) 0.94f else 1f,
                animationSpec = ExpressiveMotion.fastSpatial(),
                label = "artworkSaveScale",
            )
            Button(
                onClick = {
                    if (saving) return@Button
                    saving = true
                    scope.launch {
                        val savedUrl = withContext(Dispatchers.Default) {
                            val hiRes = renderLocalPlaylistArtworkBitmap(
                                sizePx = 1024,
                                title = target.title,
                                style = selectedStyle,
                                theme = selectedTheme,
                                showTitle = showTitle,
                            )
                            try {
                                withContext(Dispatchers.IO) {
                                    LocalPlaylistArtworkStore.saveBitmap(context, target.browseId, hiRes)
                                }
                            } finally {
                                if (!hiRes.isRecycled) hiRes.recycle()
                            }
                        }
                        saving = false
                        if (savedUrl != null) onSaved(savedUrl)
                    }
                },
                enabled = !saving,
                interactionSource = saveInteraction,
                shape = RoundedCornerShape(saveCorner),
                colors = ButtonDefaults.buttonColors(
                    containerColor = ComposeColor(selectedTheme.bgStart),
                    contentColor = ComposeColor.White,
                ),
                modifier = Modifier
                    .weight(1f)
                    .graphicsLayer {
                        scaleX = saveScale
                        scaleY = saveScale
                    },
            ) {
                Text(
                    text = stringResource(R.string.artwork_save),
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
        }

        if (hasCustomCover) {
            Spacer(Modifier.height(6.dp))
            val resetInteraction = remember { MutableInteractionSource() }
            TextButton(
                onClick = {
                    if (!saving) onReset()
                },
                interactionSource = resetInteraction,
                modifier = Modifier.expressivePressScale(resetInteraction, enabled = !saving, targetScale = 0.93f),
            ) {
                Text(
                    text = stringResource(R.string.artwork_reset),
                    color = MaterialTheme.colorScheme.error,
                )
            }
        } else {
            Spacer(Modifier.height(6.dp))
            val cancelInteraction = remember { MutableInteractionSource() }
            Surface(color = ComposeColor.Transparent) {
                TextButton(
                    onClick = onDismiss,
                    interactionSource = cancelInteraction,
                    modifier = Modifier.expressivePressScale(cancelInteraction, targetScale = 0.93f),
                ) {
                    Text(stringResource(R.string.cancel))
                }
            }
        }
    }
}

private suspend fun extractThemeFromImageUrl(context: Context, imageUrl: String): ArtworkColorTheme? =
    withContext(Dispatchers.IO) {
        val coilBitmap = runCatching {
            val request = ImageRequest.Builder(context)
                .data(imageUrl)
                .size(128)
                .allowHardware(false)
                .memoryCachePolicy(CachePolicy.DISABLED)
                .build()
            SingletonImageLoader.get(context).execute(request).image?.toBitmap()
        }.getOrNull()
        val localBitmap = if (coilBitmap == null) {
            runCatching {
                if (imageUrl.startsWith("file://")) {
                    val path = Uri.parse(imageUrl).path ?: return@runCatching null
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(path, bounds)
                    var sample = 1
                    while (bounds.outWidth / sample > 256 || bounds.outHeight / sample > 256) {
                        sample *= 2
                    }
                    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                    BitmapFactory.decodeFile(path, opts)
                } else {
                    null
                }
            }.getOrNull()
        } else {
            null
        }
        val bitmap = coilBitmap ?: localBitmap ?: return@withContext null

        try {
            extractVibrantTheme(bitmap)
        } finally {
            // Only recycle bitmaps we decoded directly; never recycle Coil-managed bitmaps.
            if (localBitmap != null && !localBitmap.isRecycled) localBitmap.recycle()
        }
    }

private fun extractVibrantTheme(bitmap: Bitmap): ArtworkColorTheme {
    val buckets = HashMap<Int, Int>()
    val stepX = (bitmap.width / 16).coerceAtLeast(1)
    val stepY = (bitmap.height / 16).coerceAtLeast(1)
    val hsv = FloatArray(3)
    var y = 0
    while (y < bitmap.height) {
        var x = 0
        while (x < bitmap.width) {
            val pixel = bitmap.getPixel(x, y)
            if (Color.alpha(pixel) > 128) {
                Color.colorToHSV(pixel, hsv)
                if (hsv[1] >= 0.20f && hsv[2] in 0.16f..0.95f) {
                    val quantized = ((Color.red(pixel) shr 4) shl 8) or
                        ((Color.green(pixel) shr 4) shl 4) or
                        (Color.blue(pixel) shr 4)
                    buckets[quantized] = (buckets[quantized] ?: 0) + 1
                }
            }
            x += stepX
        }
        y += stepY
    }
    val topColors = buckets.entries
        .sortedByDescending { it.value }
        .take(3)
        .map { (key, _) ->
            val r = ((key shr 8) and 0xF) * 17
            val g = ((key shr 4) and 0xF) * 17
            val b = (key and 0xF) * 17
            Color.rgb(r, g, b)
        }
    val primary = topColors.getOrElse(0) { 0xFFFA233B.toInt() }
    val secondary = topColors.getOrElse(1) { shiftHueAndBoost(primary, 38f, 0.92f) }
    val accentA = shiftHueAndBoost(primary, -28f, 1.0f)
    val accentB = topColors.getOrElse(2) { shiftHueAndBoost(secondary, 65f, 0.95f) }
    val accentC = shiftHueAndBoost(primary, 150f, 0.96f)
    return ArtworkColorTheme(
        id = "matched",
        labelRes = R.string.artwork_match_song,
        bgStart = darkenOrBoost(primary, 0.92f),
        bgEnd = darkenOrBoost(secondary, 0.42f),
        accent1 = accentA,
        accent2 = accentB,
        accent3 = accentC,
    )
}

private fun shiftHueAndBoost(color: Int, hueDelta: Float, valueTarget: Float): Int {
    val hsv = FloatArray(3)
    Color.colorToHSV(color, hsv)
    hsv[0] = (hsv[0] + hueDelta + 360f) % 360f
    hsv[1] = maxOf(hsv[1], 0.68f)
    hsv[2] = valueTarget
    return Color.HSVToColor(hsv)
}

private fun darkenOrBoost(color: Int, factor: Float): Int {
    val hsv = FloatArray(3)
    Color.colorToHSV(color, hsv)
    hsv[1] = maxOf(hsv[1], 0.55f)
    hsv[2] = (hsv[2] * factor).coerceIn(0.14f, 0.95f)
    return Color.HSVToColor(hsv)
}

fun renderLocalPlaylistArtworkBitmap(
    sizePx: Int,
    title: String,
    style: ArtworkPatternStyle,
    theme: ArtworkColorTheme,
    showTitle: Boolean,
): Bitmap {
    val size = sizePx.coerceAtLeast(64)
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val f = size.toFloat()

    // Base vibrant gradient
    val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            0f, 0f, f, f,
            intArrayOf(theme.bgStart, theme.bgEnd),
            null,
            Shader.TileMode.CLAMP,
        )
    }
    canvas.drawRect(0f, 0f, f, f, basePaint)

    when (style) {
        ArtworkPatternStyle.AURORA -> drawAurora(canvas, f, theme)
        ArtworkPatternStyle.RIBBON -> drawRibbon(canvas, f, theme)
        ArtworkPatternStyle.BAUHAUS -> drawBauhaus(canvas, f, theme)
        ArtworkPatternStyle.SOLAR_RINGS -> drawSolarRings(canvas, f, theme)
        ArtworkPatternStyle.MESH -> drawMesh(canvas, f, theme)
        ArtworkPatternStyle.SPECTRUM -> drawSpectrum(canvas, f, theme)
        ArtworkPatternStyle.STUDIO_SPLIT -> drawStudioSplit(canvas, f, theme)
        ArtworkPatternStyle.CRYSTAL -> drawCrystal(canvas, f, theme)
    }

    if (showTitle && title.isNotBlank()) {
        drawTitleOverlay(canvas, f, title.trim())
    }
    return bitmap
}

private fun withAlpha(color: Int, alpha: Int): Int =
    Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

private fun drawAurora(canvas: Canvas, f: Float, theme: ArtworkColorTheme) {
    fun drawOrb(cx: Float, cy: Float, radius: Float, color: Int, peakAlpha: Int) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                cx, cy, radius,
                intArrayOf(withAlpha(color, peakAlpha), withAlpha(color, peakAlpha / 3), withAlpha(color, 0)),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawCircle(cx, cy, radius, paint)
    }
    drawOrb(f * 0.22f, f * 0.24f, f * 0.65f, theme.accent1, 225)
    drawOrb(f * 0.85f, f * 0.32f, f * 0.62f, theme.accent2, 210)
    drawOrb(f * 0.56f, f * 0.88f, f * 0.72f, theme.accent3, 195)
}

private fun drawRibbon(canvas: Canvas, f: Float, theme: ArtworkColorTheme) {
    val layers = listOf(
        Triple(0.32f, theme.accent1, 200),
        Triple(0.54f, theme.accent2, 185),
        Triple(0.76f, theme.accent3, 175),
    )
    layers.forEachIndexed { idx, (yFrac, color, alpha) ->
        val path = Path().apply {
            moveTo(-f * 0.1f, f * yFrac)
            cubicTo(
                f * 0.28f, f * (yFrac - 0.26f + idx * 0.05f),
                f * 0.68f, f * (yFrac + 0.26f - idx * 0.04f),
                f * 1.1f, f * (yFrac - 0.12f),
            )
            lineTo(f * 1.1f, f * (yFrac + 0.28f))
            cubicTo(
                f * 0.66f, f * (yFrac + 0.50f),
                f * 0.24f, f * (yFrac + 0.02f),
                -f * 0.1f, f * (yFrac + 0.34f),
            )
            close()
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, f, f,
                intArrayOf(withAlpha(color, alpha), withAlpha(theme.bgEnd, alpha)),
                null,
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawPath(path, paint)
    }
}

private fun drawBauhaus(canvas: Canvas, f: Float, theme: ArtworkColorTheme) {
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    // Large bottom-right quarter circle
    paint.color = withAlpha(theme.accent1, 230)
    canvas.drawArc(RectF(0f, 0f, f * 2f, f * 2f), 180f, 90f, true, paint)
    // Top-left sweeping circle
    paint.color = withAlpha(theme.accent2, 215)
    canvas.drawCircle(f * 0.25f, f * 0.30f, f * 0.34f, paint)
    //Crisp overlapping accent sphere
    paint.color = withAlpha(theme.accent3, 225)
    canvas.drawCircle(f * 0.72f, f * 0.72f, f * 0.22f, paint)
    // Vertical color block strip
    paint.color = withAlpha(theme.bgStart, 140)
    canvas.drawRect(0f, f * 0.56f, f * 0.38f, f, paint)
}

private fun drawSolarRings(canvas: Canvas, f: Float, theme: ArtworkColorTheme) {
    val cx = f * 0.64f
    val cy = f * 0.58f
    val ringColors = listOf(theme.accent3, theme.accent1, theme.accent2, theme.bgStart)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    for (i in 6 downTo 1) {
        val radius = f * (0.14f + i * 0.13f)
        paint.strokeWidth = f * 0.068f
        paint.color = withAlpha(ringColors[i % ringColors.size], 205 - i * 16)
        canvas.drawCircle(cx, cy, radius, paint)
    }
    paint.style = Paint.Style.FILL
    paint.color = withAlpha(theme.accent3, 240)
    canvas.drawCircle(cx, cy, f * 0.11f, paint)
}

private fun drawMesh(canvas: Canvas, f: Float, theme: ArtworkColorTheme) {
    val corners = listOf(
        Triple(0f, 0f, theme.accent1),
        Triple(f, 0f, theme.accent2),
        Triple(0f, f, theme.accent3),
        Triple(f, f, theme.bgStart),
    )
    corners.forEach { (cx, cy, c) ->
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                cx, cy, f * 1.05f,
                intArrayOf(withAlpha(c, 220), withAlpha(c, 0)),
                null,
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, f, f, paint)
    }
    // Diagonal soft prism sheen
    val sheen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            0f, f * 0.2f, f, f * 0.8f,
            intArrayOf(0x00FFFFFF, 0x38FFFFFF, 0x00FFFFFF),
            floatArrayOf(0.15f, 0.50f, 0.85f),
            Shader.TileMode.CLAMP,
        )
    }
    canvas.drawRect(0f, 0f, f, f, sheen)
}

private fun drawSpectrum(canvas: Canvas, f: Float, theme: ArtworkColorTheme) {
    val barCount = 7
    val gap = f * 0.042f
    val margin = f * 0.11f
    val barWidth = (f - margin * 2 - gap * (barCount - 1)) / barCount
    val heights = floatArrayOf(0.36f, 0.62f, 0.80f, 0.54f, 0.86f, 0.68f, 0.44f)
    val colors = listOf(theme.accent1, theme.accent2, theme.accent3)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    for (i in 0 until barCount) {
        val left = margin + i * (barWidth + gap)
        val bh = f * heights[i]
        val top = (f - bh) / 2f + f * 0.06f
        val cTop = colors[i % colors.size]
        val cBot = colors[(i + 1) % colors.size]
        paint.shader = LinearGradient(
            left, top, left, top + bh,
            withAlpha(cTop, 235), withAlpha(cBot, 210),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRoundRect(
            RectF(left, top, left + barWidth, top + bh),
            barWidth / 2f,
            barWidth / 2f,
            paint,
        )
    }
}

private fun drawStudioSplit(canvas: Canvas, f: Float, theme: ArtworkColorTheme) {
    val diag = Path().apply {
        moveTo(0f, f * 0.58f)
        lineTo(f, f * 0.18f)
        lineTo(f, f)
        lineTo(0f, f)
        close()
    }
    val splitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            0f, f * 0.2f, f, f,
            withAlpha(theme.accent2, 235), withAlpha(theme.bgEnd, 240),
            Shader.TileMode.CLAMP,
        )
    }
    canvas.drawPath(diag, splitPaint)

    val orbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            f * 0.25f, f * 0.25f, f * 0.78f, f * 0.78f,
            theme.accent3, theme.accent1,
            Shader.TileMode.CLAMP,
        )
    }
    canvas.drawCircle(f * 0.52f, f * 0.54f, f * 0.26f, orbPaint)
}

private fun drawCrystal(canvas: Canvas, f: Float, theme: ArtworkColorTheme) {
    val palette = listOf(theme.accent1, theme.accent2, theme.accent3, theme.bgStart)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    val cols = 3
    val rows = 3
    val cellW = f / cols
    val cellH = f / rows
    for (r in 0 until rows) {
        for (c in 0 until cols) {
            val x0 = c * cellW
            val y0 = r * cellH
            val cx = x0 + cellW * (0.5f + 0.14f * cos((r * 3 + c).toDouble()).toFloat())
            val cy = y0 + cellH * (0.5f + 0.14f * sin((r * 2 + c).toDouble()).toFloat())
            val tris = listOf(
                floatArrayOf(x0, y0, x0 + cellW, y0, cx, cy),
                floatArrayOf(x0 + cellW, y0, x0 + cellW, y0 + cellH, cx, cy),
                floatArrayOf(x0 + cellW, y0 + cellH, x0, y0 + cellH, cx, cy),
                floatArrayOf(x0, y0 + cellH, x0, y0, cx, cy),
            )
            tris.forEachIndexed { tIdx, pts ->
                val p = Path().apply {
                    moveTo(pts[0], pts[1])
                    lineTo(pts[2], pts[3])
                    lineTo(pts[4], pts[5])
                    close()
                }
                val color = palette[(r + c + tIdx) % palette.size]
                val alpha = 105 + ((r * 29 + c * 47 + tIdx * 37) % 115)
                paint.color = withAlpha(color, alpha)
                canvas.drawPath(p, paint)
            }
        }
    }
}

private fun drawTitleOverlay(canvas: Canvas, f: Float, title: String) {
    // Subtle dark vignette at top for legibility across bright palettes
    val topScrim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            0f, 0f, 0f, f * 0.45f,
            intArrayOf(0x66000000, 0x00000000),
            null,
            Shader.TileMode.CLAMP,
        )
    }
    canvas.drawRect(0f, 0f, f, f * 0.45f, topScrim)

    val margin = f * 0.085f
    val maxWidth = (f - margin * 2).toInt().coerceAtLeast(16)
    val textSize = when {
        title.length <= 10 -> f * 0.135f
        title.length <= 20 -> f * 0.112f
        else -> f * 0.095f
    }
    val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        this.textSize = textSize
        letterSpacing = -0.02f
        setShadowLayer(f * 0.018f, 0f, f * 0.008f, 0x55000000)
    }
    val layout = StaticLayout.Builder
        .obtain(title, 0, title.length, textPaint, maxWidth)
        .setAlignment(Layout.Alignment.ALIGN_NORMAL)
        .setLineSpacing(0f, 0.94f)
        .setMaxLines(3)
        .build()

    canvas.save()
    canvas.translate(margin, margin)
    layout.draw(canvas)
    canvas.restore()
}
