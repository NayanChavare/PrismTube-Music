package com.music.bitchord.ui.theme

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.ImageBitmap
import coil3.compose.LocalPlatformContext
import com.music.bitchord.ui.graphics.ColorUtils
import com.music.bitchord.ui.graphics.Swatch
import com.music.bitchord.ui.graphics.forPixelAccess
import com.music.bitchord.ui.graphics.paletteSwatches
import com.music.bitchord.ui.graphics.toImageBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import com.music.bitchord.data.model.CARD_ART_PX
import com.music.bitchord.ui.player.PlayerPlatform
import com.music.bitchord.ui.player.loadFastArtworkBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The colours an album, playlist or artist page paints itself in.
 *
 * Apple Music's release pages are not one design tinted five ways — the whole
 * page is derived from the sleeve, down to which grey the metadata line is. So
 * rather than hand callers a raw swatch and let each of them guess, this is the
 * finished set: a page tint, an accent that is legible *on that tint*, and the
 * two text colours and hairline that go with them.
 *
 * Every value is theme-aware. The same sleeve yields a near-black tint in dark
 * mode and a pale wash of the same hue in light mode, which is the only way the
 * pages stay readable when the app's theme disagrees with the artwork's.
 */
@Immutable
data class ArtworkPalette(
    /** The page's background wash. */
    val background: Color,
    /**
     * The colour the artwork's own bottom edge blurs down to.
     *
     * A blur wide enough to lose the picture leaves the mean of what it
     * sampled, so a page that starts from this colour where the artwork stops
     * reads as that blur carrying on rather than as a second surface beginning.
     * Lighter than [background]. An artist page is this colour, flat, all the
     * way down under its photograph; a release page, whose sleeve sits in a
     * frame rather than bleeding into the page, is [background] instead.
     */
    val wash: Color,
    /** Fill for the glass buttons and chips that sit on [background]. */
    val elevated: Color,
    /** The artwork's own colour, contrast-corrected — titles, icons, Play. */
    val accent: Color,
    val onBackground: Color,
    val onBackgroundVariant: Color,
    val divider: Color,
)

/**
 * Colours that came with the artwork rather than from decoding it — Apple
 * Music publishes a background and a text colour for every artist photograph.
 */
@Immutable
data class ArtworkKeyColors(val background: Color, val accent: Color)

/**
 * Pulls [ArtworkPalette] out of the artwork at [imageUrl], or out of
 * [keyColors] when the source already supplied them and there is nothing to
 * decode.
 *
 * Artwork that has already been read once is tinted on the very first frame,
 * off [seedCache] — a sheet opened from a page it shares a cover with, or a
 * page opened twice, has nothing to wait for and nothing to fade. Only a sleeve
 * genuinely being seen for the first time starts from the theme's own colours
 * and warms into the artwork's, so it never flashes a placeholder tint.
 * "Reduce animation" turns that crossfade into a cut.
 */
@Composable
fun rememberArtworkPalette(
    imageUrl: String?,
    dark: Boolean = MaterialTheme.colorScheme.background.luminance() < 0.5f,
    /**
     * The artwork size to read, which should be whichever one the surface
     * already has on screen, matching the backdrop drawn from it.
     *
     * A quantiser cares about a thumbnail's resolution no more than a blur
     * does, so the only thing this choice decides is whether the read comes
     * out of the cache or off the network.
     */
    artPx: Int = CARD_ART_PX,
    keyColors: ArtworkKeyColors? = null,
    /**
     * Artist pages paint themselves flat in [ArtworkPalette.wash] (the artwork's
     * bottom edge). Anchoring [ArtworkPalette.onBackgroundVariant] and
     * [ArtworkPalette.elevated] to that same edge colour keeps secondary text
     * ("Show all", subtitles) strictly matched to the visible canvas even when
     * the top of a portrait carries a different hue (e.g. blue sky/water over
     * a warm brown ground).
     */
    preferEdgeHue: Boolean = false,
    syncAccentWithSurface: Boolean = preferEdgeHue,
): ArtworkPalette {
    val scheme = MaterialTheme.colorScheme
    val reduceAnimation by PlayerPlatform.host.settings.reduceAnimation.collectAsStateWithLifecycle()
    // Always asked, so the composable call is unconditional; handed nothing to
    // read when the colours are already in hand.
    val decoded = rememberArtworkSeed(if (keyColors == null) imageUrl else null, artPx)
    val seed = keyColors?.toSeed() ?: decoded
    // Whether the colours were there from the first frame. If they were, there
    // is nothing to crossfade *from* and animating would only put a delay in
    // front of a surface that could already be right.
    val knownUpFront = remember(imageUrl, keyColors) { seed != null }

    val target = seed?.toPalette(
        dark,
        preferEdgeHue = preferEdgeHue,
        syncAccentWithSurface = syncAccentWithSurface,
    ) ?: ArtworkPalette(
        background = scheme.background,
        wash = scheme.background,
        elevated = scheme.surfaceVariant,
        accent = scheme.primary,
        onBackground = scheme.onBackground,
        onBackgroundVariant = scheme.onSurfaceVariant,
        divider = scheme.outline,
    )

    val spec: AnimationSpec<Color> = if (reduceAnimation || knownUpFront) {
        snap()
    } else {
        tween(TINT_FADE_MS)
    }
    return ArtworkPalette(
        background = animateColorAsState(target.background, spec, label = "tintBackground").value,
        wash = animateColorAsState(target.wash, spec, label = "tintWash").value,
        elevated = animateColorAsState(target.elevated, spec, label = "tintElevated").value,
        accent = animateColorAsState(target.accent, spec, label = "tintAccent").value,
        onBackground = animateColorAsState(target.onBackground, spec, label = "tintOn").value,
        onBackgroundVariant = animateColorAsState(
            target.onBackgroundVariant, spec, label = "tintOnVariant",
        ).value,
        divider = animateColorAsState(target.divider, spec, label = "tintDivider").value,
    )
}

/**
 * Reads top-band relative luminance from the cached palette decode.
 * Returns raw artwork luminance without applying top scrim calculations.
 */
@Composable
fun rememberArtworkTopBandLuminance(
    imageUrl: String?,
    artPx: Int = CARD_ART_PX,
): Float? = rememberArtworkSeed(imageUrl, artPx)?.topBandLuminance

@Composable
private fun rememberArtworkSeed(imageUrl: String?, artPx: Int): Seed? {
    val context = LocalPlatformContext.current
    var seed by remember(imageUrl) { mutableStateOf(imageUrl?.let(seedCache::get)) }

    LaunchedEffect(imageUrl, artPx) {
        if (imageUrl == null || seed != null) return@LaunchedEffect
        val bitmap = loadFastArtworkBitmap(context, imageUrl, artPx, PALETTE_PX) ?: return@LaunchedEffect
        val found = withContext(Dispatchers.Default) { seedOf(bitmap) } ?: return@LaunchedEffect
        seedCache[imageUrl] = found
        seed = found
    }
    return seed
}

/**
 * Colours already read, keyed by artwork URL.
 *
 * Reading them again costs a decode and a quantise for an answer that cannot
 * have changed — the artwork at a URL is the artwork at that URL. Access is
 * from composition and from the resumption of [rememberArtworkPalette]'s
 * effect, both on the main thread, so it needs no locking of its own.
 */
private val seedCache = object : LinkedHashMap<String, Seed>(0, 0.75f, true) {
    override fun removeEldestEntry(eldest: Map.Entry<String, Seed>) = size > SEED_CACHE_ENTRIES
}

/** Deep enough to cover a session's browsing without holding a screenful of colours. */
private const val SEED_CACHE_ENTRIES = 128

private const val PALETTE_PX = 128

/** Short: this is a surface settling into its colour, not an effect in itself. */
private const val TINT_FADE_MS = 150

/**
 * The raw artwork colours: what the page is mostly made of, its brightest
 * note, and what its bottom edge averages out to.
 */
private data class Seed(
    val dominant: Color,
    val vibrant: Color,
    val edge: Color,
    val topBandLuminance: Float,
)

private fun seedOf(bitmap: ImageBitmap): Seed? {
    fun swatches(clearFilters: Boolean) =
        paletteSwatches(bitmap, SWATCH_COUNT, clearFilters)

    // The default filter deliberately throws away near-black and near-white.
    // That is useful while looking for an accent, but it is the wrong answer
    // to "what colour is this page mostly made of?" A dark photograph would
    // otherwise be reduced to whatever warm face or tiny coloured detail
    // survived the filter, and a monochrome sleeve to an anti-aliased fringe.
    // Both cases used to turn into the same maroon page.
    val all = swatches(clearFilters = true)
    if (all.isEmpty()) return null
    val accentCandidates = swatches(clearFilters = false).ifEmpty { all }

    val dominantColor = dominantArtworkColor(all)
    val edgeColor = bitmap.bottomEdgeColor()
    val vibrant = harmonizedAccentSwatch(accentCandidates, dominantColor)
    return Seed(
        dominant = dominantColor,
        vibrant = Color(vibrant.rgb),
        edge = edgeColor,
        topBandLuminance = bitmap.topBandRelativeLuminance(),
    )
}

/**
 * Picks the artwork's perceptual dominant colour by grouping chromatic swatches
 * into circularly smoothed hue families (24 × 15° bins) weighted by pixel area.
 *
 * Unlike `all.maxBy { it.population }` — which lets a small flat patch (e.g.
 * blue water or denim) beat a textured warm portrait/background whose brown,
 * tan, and skin pixels got split across many median-cut swatches — this picks
 * the hue family that truly dominates the picture and averages its RGB by
 * population. Truly monochrome or mostly-neutral artwork stays neutral.
 */
internal fun dominantArtworkColor(swatches: List<Swatch>): Color {
    if (swatches.isEmpty()) return Color.Black
    val largest = swatches.maxBy { it.population }
    val binWeight = FloatArray(HUE_BINS)
    val binR = DoubleArray(HUE_BINS)
    val binG = DoubleArray(HUE_BINS)
    val binB = DoubleArray(HUE_BINS)
    val hsl = FloatArray(3)
    var totalPop = 0.0
    var chromPop = 0.0

    for (swatch in swatches) {
        val pop = swatch.population.coerceAtLeast(0).toDouble()
        if (pop == 0.0) continue
        totalPop += pop
        val rgb = swatch.rgb
        val r = (rgb shr 16) and 0xFF
        val g = (rgb shr 8) and 0xFF
        val b = rgb and 0xFF
        val chroma = (maxOf(r, g, b) - minOf(r, g, b)) / 255f
        ColorUtils.colorToHSL(rgb, hsl)
        // Reject near-black/near-white quantization noise so dark shadows
        // (e.g. #080505) never fabricate a fake red hue bin.
        if (hsl[1] >= CHROMATIC_SATURATION_THRESHOLD &&
            chroma >= MIN_DOMINANT_CHROMA &&
            hsl[2] in MIN_DOMINANT_LIGHTNESS..MAX_DOMINANT_LIGHTNESS
        ) {
            val idx = ((hsl[0] / 360f) * HUE_BINS).toInt().coerceIn(0, HUE_BINS - 1)
            binWeight[idx] += pop.toFloat()
            binR[idx] += r * pop
            binG[idx] += g * pop
            binB[idx] += b * pop
            chromPop += pop
        }
    }

    if (totalPop <= 0.0 || chromPop / totalPop < MIN_DOMINANT_CHROMATIC_SHARE) {
        return Color(largest.rgb)
    }

    var bestBin = 0
    var bestScore = -1f
    for (i in 0 until HUE_BINS) {
        val prev = (i - 1 + HUE_BINS) % HUE_BINS
        val next = (i + 1) % HUE_BINS
        val smoothed = binWeight[prev] * 0.25f + binWeight[i] + binWeight[next] * 0.25f
        if (smoothed > bestScore) {
            bestScore = smoothed
            bestBin = i
        }
    }

    var sumR = 0.0
    var sumG = 0.0
    var sumB = 0.0
    var sumW = 0.0
    for (d in -1..1) {
        val k = (bestBin + d + HUE_BINS) % HUE_BINS
        val w = binWeight[k].toDouble()
        if (w <= 0.0) continue
        sumR += binR[k]
        sumG += binG[k]
        sumB += binB[k]
        sumW += w
    }
    if (sumW <= 0.0) return Color(largest.rgb)
    return Color(
        red = (sumR / sumW).roundToInt().coerceIn(0, 255),
        green = (sumG / sumW).roundToInt().coerceIn(0, 255),
        blue = (sumB / sumW).roundToInt().coerceIn(0, 255),
    )
}

/**
 * Picks the accent swatch by balancing saturation and sqrt(population), with a
 * gentle hue-affinity bias toward [base] when [base] is genuinely chromatic.
 * A tiny opposing swatch (e.g. bright blue lighting on a warm brown cover) no
 * longer hijacks the page accent, while a bold large contrasting element still can.
 */
internal fun harmonizedAccentSwatch(candidates: List<Swatch>, base: Color): Swatch {
    val baseArgb = base.toArgb()
    val baseHsl = FloatArray(3).also { ColorUtils.colorToHSL(baseArgb, it) }
    val baseChroma = (
        maxOf((baseArgb shr 16) and 0xFF, (baseArgb shr 8) and 0xFF, baseArgb and 0xFF) -
            minOf((baseArgb shr 16) and 0xFF, (baseArgb shr 8) and 0xFF, baseArgb and 0xFF)
        ) / 255f
    val harmonize = baseHsl[1] >= CHROMATIC_SATURATION_THRESHOLD && baseChroma >= MIN_DOMINANT_CHROMA
    val hsl = FloatArray(3)
    return candidates.maxBy { swatch ->
        ColorUtils.colorToHSL(swatch.rgb, hsl)
        val affinity = if (harmonize && hsl[1] >= CHROMATIC_SATURATION_THRESHOLD) {
            val rawDiff = abs(hsl[0] - baseHsl[0])
            val distDeg = minOf(rawDiff, 360f - rawDiff)
            // 1.00 at 0°, ~0.89 at 60°, 0.55 at 180° (gentle preference, never a hard ban).
            0.55f + 0.45f * ((1f + cos(Math.toRadians(distDeg.toDouble())).toFloat()) * 0.5f)
        } else {
            1f
        }
        hsl[1] * sqrt(swatch.population.toFloat()) * affinity
    }
}

private const val HUE_BINS = 24
private const val MIN_DOMINANT_CHROMA = 0.06f
private const val MIN_DOMINANT_LIGHTNESS = 0.08f
private const val MAX_DOMINANT_LIGHTNESS = 0.92f
private const val MIN_DOMINANT_CHROMATIC_SHARE = 0.25

/**
 * A seed with every note taken from the supplied colours: the page is the
 * background from top to edge, and the accent is the supplied one.
 */
private fun ArtworkKeyColors.toSeed() = Seed(
    dominant = background,
    vibrant = accent,
    edge = background,
    topBandLuminance = relativeLuminance(background.toArgb()),
)

private const val SWATCH_COUNT = 24

/**
 * The mean of the artwork's bottom band — what a blur wide enough to lose the
 * picture leaves behind at that edge.
 *
 * A flat mean rather than a quantised swatch on purpose: a blur has no notion
 * of which colour is *important*, and the page under the artwork has to match
 * what the blur actually produced, not what the picture is about.
 */
private fun ImageBitmap.bottomEdgeColor(): Color {
    val band = (height * EDGE_BAND).toInt().coerceIn(1, height)
    val pixels = IntArray(width * band)
    readPixels(pixels, startX = 0, startY = height - band, width = width, height = band)

    var red = 0L
    var green = 0L
    var blue = 0L
    pixels.forEach { pixel ->
        red += (pixel shr 16) and 0xFF
        green += (pixel shr 8) and 0xFF
        blue += pixel and 0xFF
    }
    val count = pixels.size.coerceAtLeast(1)
    return Color(
        red = (red / count).toInt(),
        green = (green / count).toInt(),
        blue = (blue / count).toInt(),
    )
}

/** How much of the artwork's height the edge colour is read from. */
private const val EDGE_BAND = 0.18f

/**
 * The status inset occupies only the upper sliver of the full-bleed hero on a
 * phone. Keep this tight so titles or faces lower in the cover do not decide
 * the icon colour for pixels that are never behind the system bar.
 */
private const val TOP_BAND = 0.10f

private fun ImageBitmap.topBandRelativeLuminance(): Float {
    val band = (height * TOP_BAND).toInt().coerceIn(1, height)
    val pixels = IntArray(width * band)
    readPixels(pixels, startX = 0, startY = 0, width = width, height = band)
    return averageRelativeLuminance(pixels)
}

/** WCAG relative luminance: average in linear light, never gamma-encoded RGB. */
internal fun averageRelativeLuminance(pixels: IntArray): Float {
    if (pixels.isEmpty()) return 0f
    return pixels.sumOf { relativeLuminance(it).toDouble() }.div(pixels.size).toFloat()
}

internal fun relativeLuminance(argb: Int): Float {
    fun linear(channel: Int): Float {
        val srgb = channel / 255f
        return if (srgb <= 0.04045f) srgb / 12.92f else ((srgb + 0.055f) / 1.055f).toDouble().pow(2.4).toFloat()
    }
    return 0.2126f * linear((argb shr 16) and 0xFF) +
        0.7152f * linear((argb shr 8) and 0xFF) +
        0.0722f * linear(argb and 0xFF)
}

/**
 * Maps artwork luminance to top scrim opacity to keep white status bar
 * icons legible over light album covers while staying subtle on dark ones.
 */
internal fun topBandScrimAlpha(artworkLuminance: Float?): Float {
    val luminance = artworkLuminance?.coerceIn(0f, 1f) ?: 0f
    return PLAYER_STATUS_SCRIM_MIN_ALPHA +
        (PLAYER_STATUS_SCRIM_MAX_ALPHA - PLAYER_STATUS_SCRIM_MIN_ALPHA) * luminance
}

private const val PLAYER_STATUS_SCRIM_MIN_ALPHA = 0.16f
private const val PLAYER_STATUS_SCRIM_MAX_ALPHA = 0.65f

private fun Seed.toPalette(
    dark: Boolean,
    preferEdgeHue: Boolean = false,
    syncAccentWithSurface: Boolean = preferEdgeHue,
): ArtworkPalette {
    val surfaceHue = if (preferEdgeHue) edge else dominant
    val accentHue = if (syncAccentWithSurface) surfaceHue else vibrant
    return if (dark) {
        ArtworkPalette(
            // Deep enough that white body text clears contrast on any sleeve, but
            // not so deep the hue is gone — the whole point is that the page is
            // recognisably *this* record's colour.
            background = dominant.withHsl(
                saturation = { adaptedArtworkSaturation(it, minimum = 0.20f, maximum = 0.62f) },
                lightness = { 0.13f },
            ),
            // Follows the edge's own brightness within a band that stays clear of
            // white body text at the top and of [background] at the bottom: a
            // sleeve that ends dark hands over almost invisibly, one that ends
            // bright leaves a page that is visibly lit from under the artwork.
            wash = edge.withHsl(
                saturation = { adaptedArtworkSaturation(it, minimum = 0.18f, maximum = 0.58f) },
                lightness = { it.coerceIn(0.14f, 0.24f) },
            ),
            elevated = surfaceHue.withHsl(
                saturation = { adaptedArtworkSaturation(it, minimum = 0.20f, maximum = 0.62f) },
                lightness = { 0.22f },
            ),
            accent = accentHue.withHsl(
                saturation = { adaptedArtworkSaturation(it, minimum = 0.55f, maximum = 1f) },
                lightness = { it.coerceIn(0.62f, 0.78f) },
            ),
            onBackground = Color.White,
            // A pale tint of the page's own hue rather than a translucent white —
            // Apple Music's secondary lines are the sleeve's colour, lifted, so a
            // blue record's credits read light blue on its blue page. Anchored to
            // [surfaceHue] so artist pages painted in [wash] never show clashing text.
            onBackgroundVariant = surfaceHue.withHsl(
                saturation = { adaptedArtworkSaturation(it, minimum = 0.22f, maximum = 0.50f) },
                lightness = { 0.80f },
            ),
            divider = Color.White.copy(alpha = 0.12f),
        )
    } else {
        ArtworkPalette(
            background = dominant.withHsl(
                saturation = { adaptedArtworkSaturation(it, minimum = 0.14f, maximum = 0.50f) },
                lightness = { 0.91f },
            ),
            wash = edge.withHsl(
                saturation = { adaptedArtworkSaturation(it, minimum = 0.12f, maximum = 0.46f) },
                lightness = { it.coerceIn(0.78f, 0.90f) },
            ),
            elevated = surfaceHue.withHsl(
                saturation = { adaptedArtworkSaturation(it, minimum = 0.14f, maximum = 0.50f) },
                lightness = { 0.83f },
            ),
            accent = accentHue.withHsl(
                saturation = { adaptedArtworkSaturation(it, minimum = 0.55f, maximum = 1f) },
                lightness = { it.coerceIn(0.30f, 0.44f) },
            ),
            onBackground = Color.Black,
            // The same hue taken down rather than up, for the pale page.
            onBackgroundVariant = surfaceHue.withHsl(
                saturation = { adaptedArtworkSaturation(it, minimum = 0.22f, maximum = 0.55f) },
                lightness = { 0.34f },
            ),
            divider = Color.Black.copy(alpha = 0.10f),
        )
    }
}

/**
 * Keeps neutral artwork neutral instead of inventing a hue for it.
 *
 * HSL represents grey with hue zero. Raising that grey to a saturation floor
 * therefore does not make it "more colourful"; it manufactures red, which
 * becomes brown/maroon once the page lightness is lowered. A small real amount
 * of colour is kept as-is, while an unmistakably chromatic swatch can still be
 * strengthened enough to make controls legible and the page recognisable.
 */
internal fun adaptedArtworkSaturation(source: Float, minimum: Float, maximum: Float): Float {
    val saturation = source.coerceIn(0f, 1f)
    return if (saturation < CHROMATIC_SATURATION_THRESHOLD) {
        saturation
    } else {
        saturation.coerceIn(minimum, maximum)
    }
}

/** Below this, boosting saturation makes quantisation noise visible as a tint. */
private const val CHROMATIC_SATURATION_THRESHOLD = 0.12f

private fun Color.withHsl(
    saturation: (Float) -> Float = { it },
    lightness: (Float) -> Float = { it },
): Color {
    val hsl = FloatArray(3).also { ColorUtils.colorToHSL(toArgb(), it) }
    hsl[1] = saturation(hsl[1]).coerceIn(0f, 1f)
    hsl[2] = lightness(hsl[2]).coerceIn(0f, 1f)
    return Color(ColorUtils.HSLToColor(hsl))
}

/** Perceived brightness, used only to tell a dark theme from a light one. */
private fun Color.luminance(): Float = ColorUtils.calculateLuminance(toArgb()).toFloat()
