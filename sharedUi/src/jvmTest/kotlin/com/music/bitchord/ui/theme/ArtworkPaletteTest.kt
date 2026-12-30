package com.music.bitchord.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.music.bitchord.ui.graphics.ColorUtils
import com.music.bitchord.ui.graphics.Swatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtworkPaletteTest {
    @Test
    fun grayscaleDoesNotAcquireTheDefaultRedHue() {
        assertEquals(0f, adaptedArtworkSaturation(0f, minimum = 0.20f, maximum = 0.62f), 0f)
        assertEquals(0f, adaptedArtworkSaturation(0f, minimum = 0.55f, maximum = 1f), 0f)
    }

    @Test
    fun nearlyNeutralArtworkKeepsItsSubtleSaturation() {
        assertEquals(0.08f, adaptedArtworkSaturation(0.08f, minimum = 0.20f, maximum = 0.62f), 0f)
    }

    @Test
    fun genuinelyChromaticArtworkIsStillStrengthenedAndCapped() {
        assertEquals(0.55f, adaptedArtworkSaturation(0.25f, minimum = 0.55f, maximum = 1f), 0f)
        assertEquals(0.62f, adaptedArtworkSaturation(0.90f, minimum = 0.20f, maximum = 0.62f), 0f)
    }

    @Test
    fun splitWarmDominantFamilyBeatsSingleFlatMinorityBlueSwatch() {
        // Mirrors Tate McRae's portrait: warm brown/tan/gold spread across multiple
        // swatches (~75% total) while a uniform blue patch packs into one swatch (~22%).
        val swatches = listOf(
            Swatch(0xFF4B84A8.toInt(), 2200), // flat blue water/top (largest single swatch)
            Swatch(0xFF6A4832.toInt(), 1800), // warm brown hair
            Swatch(0xFF8C6244.toInt(), 1700), // warm mid-brown
            Swatch(0xFFA97B58.toInt(), 1500), // tan skin
            Swatch(0xFF533928.toInt(), 1300), // dark brown shadow
            Swatch(0xFFB89268.toInt(), 1200), // golden highlight
        )
        val dominant = dominantArtworkColor(swatches)
        val hsl = FloatArray(3).also { ColorUtils.colorToHSL(dominant.toArgb(), it) }
        assertTrue("Expected warm brown hue (0-50°), got ${hsl[0]}°", hsl[0] in 0f..50f)
    }

    @Test
    fun mostlyNeutralArtworkStaysNeutralDespiteSmallColorNoise() {
        val swatches = listOf(
            Swatch(0xFF181818.toInt(), 7000),
            Swatch(0xFF2A2A2A.toInt(), 1500),
            Swatch(0xFF080505.toInt(), 1000), // shadow quantization noise
            Swatch(0xFF4060A0.toInt(), 500),  // 5% blue detail
        )
        val dominant = dominantArtworkColor(swatches)
        assertEquals(0xFF181818.toInt(), dominant.toArgb())
    }

    @Test
    fun smallContrastingBlueOutlierDoesNotHijackWarmAccent() {
        val warmCanvas = Color(0xFF805D43.toInt())
        val warmAmber = Swatch(0xFFC07A38.toInt(), 420) // sat ~0.55, warm (~29°)
        val tinyBlue = Swatch(0xFF2088C8.toInt(), 200)  // sat ~0.72, opposing (~203°)
        val chosen = harmonizedAccentSwatch(listOf(tinyBlue, warmAmber), warmCanvas)
        assertEquals(warmAmber.rgb, chosen.rgb)
    }

    @Test
    fun largeContrastingAccentStillWinsOverSubtleBase() {
        val warmCanvas = Color(0xFF805D43.toInt())
        val mutedWarm = Swatch(0xFF907660.toInt(), 300) // low sat ~0.20
        val boldBlue = Swatch(0xFF1E88E5.toInt(), 900)  // high sat ~0.79 & large area
        val chosen = harmonizedAccentSwatch(listOf(mutedWarm, boldBlue), warmCanvas)
        assertEquals(boldBlue.rgb, chosen.rgb)
    }

}
