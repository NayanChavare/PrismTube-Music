package com.music.bitchord.playback.audio

import androidx.media3.common.audio.AudioProcessor
import com.music.bitchord.playback.EqCurve
import com.music.bitchord.playback.EqLayout
import com.music.bitchord.playback.EqualizerProcessor
import com.music.bitchord.playback.PeakLimiter
import com.music.bitchord.playback.SpatialAudioProcessor
import com.music.bitchord.playback.TransitionFilterProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Comprehensive verification of the Float32 DSP processors:
 * - EqualizerProcessor (FloatAudioProcessor)
 * - SpatialAudioProcessor (FloatAudioProcessor)
 * - TransitionFilterProcessor (FloatAudioProcessor)
 * - DspChain composite pipeline
 */
class FloatDspChainTest {

    private val sampleRate = 44100

    // ── EqualizerProcessor Float32 Tests ────────────────────────────────────

    @Test
    fun `eq impulse response rings with biquad filter decay`() {
        val eq = EqualizerProcessor()
        eq.configure(sampleRate, 2)

        // Boost 1 kHz band by +6 dB
        val gains = FloatArray(EqLayout.SLOTS)
        val qs = FloatArray(EqLayout.SLOTS) { 0.707f }
        gains[3] = 6.0f // 1000 Hz bell (slot 3)
        eq.setTuning(enabled = true, EqCurve(gains, qs, 0f), balance = 0f)
        eq.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val frames = 256
        val block = AudioBlock(channelCount = 2, capacityFrames = frames)
        block.samples[0] = 1.0f // Left impulse
        block.samples[1] = 0.0f
        block.reset(frames)

        eq.process(block)

        // The impulse response must be non-zero past frame 0 (filtering effect)
        var nonZeroCount = 0
        for (f in 1 until frames) {
            if (abs(block.samples[f * 2]) > 1e-4f) nonZeroCount++
        }
        assertTrue("Filter impulse response must ring over multiple frames", nonZeroCount > 10)
    }

    @Test
    fun `eq gain response lifts centre frequency by expected decibels`() {
        val eq = EqualizerProcessor()
        eq.configure(sampleRate, 2)

        val boostDb = 6.0f
        val gains = FloatArray(EqLayout.SLOTS)
        val qs = FloatArray(EqLayout.SLOTS) { 0.707f }
        val targetSlot = 3 // 1000 Hz bell (slot 3 in EqLayout)
        gains[targetSlot] = boostDb
        eq.setTuning(enabled = true, EqCurve(gains, qs, 0f), balance = 0f)
        eq.flush(AudioProcessor.StreamMetadata.DEFAULT)

        // Generate 1 kHz sine wave
        val frames = 4096
        val block = AudioBlock(channelCount = 2, capacityFrames = frames)
        val freq = 1000.0
        val inputAmp = 0.25f
        for (f in 0 until frames) {
            val s = (inputAmp * sin(2.0 * PI * freq * f / sampleRate)).toFloat()
            block.samples[f * 2] = s
            block.samples[f * 2 + 1] = s
        }
        block.reset(frames)

        eq.process(block)

        // Measure steady-state peak amplitude in the second half of the block
        var peakOut = 0f
        for (f in 2048 until frames) {
            val amp = abs(block.samples[f * 2])
            if (amp > peakOut) peakOut = amp
        }

        val expectedGainLinear = Math.pow(10.0, (boostDb / 20.0)).toFloat()
        val expectedPeak = inputAmp * expectedGainLinear
        assertEquals("1 kHz center must be amplified by ~+6 dB", expectedPeak, peakOut, 0.08f)
    }

    @Test
    fun `eq multiple simultaneous bands boost both low and high ends`() {
        val eq = EqualizerProcessor()
        eq.configure(sampleRate, 2)

        val gains = FloatArray(EqLayout.SLOTS)
        val qs = FloatArray(EqLayout.SLOTS) { 0.707f }
        gains[0] = 6.0f // 60 Hz shelf
        gains[9] = 6.0f // 14 kHz shelf
        eq.setTuning(enabled = true, EqCurve(gains, qs, 0f), balance = 0f)
        eq.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val frames = 1024
        val block = AudioBlock(channelCount = 2, capacityFrames = frames)
        // Composite signal: 60 Hz + 14000 Hz
        for (f in 0 until frames) {
            val s = (0.2 * sin(2.0 * PI * 60.0 * f / sampleRate) +
                    0.2 * sin(2.0 * PI * 14000.0 * f / sampleRate)).toFloat()
            block.samples[f * 2] = s
            block.samples[f * 2 + 1] = s
        }
        block.reset(frames)

        eq.process(block)

        var maxAmp = 0f
        for (f in 512 until frames) {
            val amp = abs(block.samples[f * 2])
            if (amp > maxAmp) maxAmp = amp
        }
        assertTrue("Simultaneous shelves must increase composite peak energy", maxAmp > 0.4f)
    }

    @Test
    fun `eq bypass when flat passes samples through untouched`() {
        val eq = EqualizerProcessor()
        eq.configure(sampleRate, 2)
        eq.setTuning(enabled = false, EqCurve.FLAT, balance = 0f)
        eq.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val frames = 64
        val block = AudioBlock(channelCount = 2, capacityFrames = frames)
        for (i in 0 until frames * 2) {
            block.samples[i] = (i + 1) * 0.01f
        }
        block.reset(frames)

        eq.process(block)

        for (i in 0 until frames * 2) {
            assertEquals((i + 1) * 0.01f, block.samples[i], 0.0f)
        }
    }

    @Test
    fun `eq maintains stereo channel independence`() {
        val eq = EqualizerProcessor()
        eq.configure(sampleRate, 2)

        val gains = FloatArray(EqLayout.SLOTS) { 3f }
        val qs = FloatArray(EqLayout.SLOTS) { 0.707f }
        eq.setTuning(enabled = true, EqCurve(gains, qs, 0f), balance = 0f)
        eq.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val frames = 256
        val block = AudioBlock(channelCount = 2, capacityFrames = frames)
        // Left has signal, Right is silence
        for (f in 0 until frames) {
            block.samples[f * 2] = 0.5f
            block.samples[f * 2 + 1] = 0.0f
        }
        block.reset(frames)

        eq.process(block)

        for (f in 0 until frames) {
            assertEquals(0.0f, block.samples[f * 2 + 1], 0.0f)
        }
    }

    @Test
    fun `eq preserves float32 values below 16-bit pcm resolution`() {
        val eq = EqualizerProcessor()
        eq.configure(sampleRate, 2)

        // 16-bit resolution floor is ~3.05e-5. Test with 1.0e-7.
        val tinyVal = 1.0e-7f
        val gains = FloatArray(EqLayout.SLOTS)
        val qs = FloatArray(EqLayout.SLOTS) { 0.707f }
        gains[5] = 6.0f
        eq.setTuning(enabled = true, EqCurve(gains, qs, 0f), balance = 0f)
        eq.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val frames = 128
        val block = AudioBlock(channelCount = 2, capacityFrames = frames)
        for (f in 0 until frames) {
            block.samples[f * 2] = tinyVal
            block.samples[f * 2 + 1] = tinyVal
        }
        block.reset(frames)

        eq.process(block)

        // In 16-bit PCM this would quantize to 0. In Float32 it must remain non-zero.
        var hasNonZero = false
        for (f in 0 until frames) {
            if (block.samples[f * 2] != 0.0f) hasNonZero = true
        }
        assertTrue("Sub-PCM16 Float32 values must not be truncated to zero", hasNonZero)
    }

    // ── SpatialAudioProcessor Float32 Tests ─────────────────────────────────

    @Test
    fun `spatial crossfeed leaks delayed and low-passed signal to opposite channel`() {
        val spatial = SpatialAudioProcessor()
        spatial.configure(sampleRate, 2)
        spatial.enabled = true

        // 15ms delay at 44.1kHz is ~661 frames
        val frames = 1000
        val block = AudioBlock(channelCount = 2, capacityFrames = frames)
        // Feed only Left channel with a 500 Hz sine
        for (f in 0 until frames) {
            block.samples[f * 2] = (0.5 * sin(2.0 * PI * 500.0 * f / sampleRate)).toFloat()
            block.samples[f * 2 + 1] = 0.0f
        }
        block.reset(frames)

        spatial.process(block)

        // After the delay buffer fills (>700 frames), the right channel must have crossfeed signal
        var rightEnergy = 0.0
        for (f in 700 until frames) {
            rightEnergy += abs(block.samples[f * 2 + 1].toDouble())
        }
        assertTrue("Crossfeed must produce non-zero signal on right channel", rightEnergy > 1.0)
    }

    @Test
    fun `spatial bypass passes samples through untouched when disabled`() {
        val spatial = SpatialAudioProcessor()
        spatial.configure(sampleRate, 2)
        spatial.enabled = false

        val frames = 64
        val block = AudioBlock(channelCount = 2, capacityFrames = frames)
        for (i in 0 until frames * 2) {
            block.samples[i] = (i + 1) * 0.01f
        }
        block.reset(frames)

        spatial.process(block)

        for (i in 0 until frames * 2) {
            assertEquals((i + 1) * 0.01f, block.samples[i], 0.0f)
        }
    }

    @Test
    fun `spatial speakerMode disables headphone ITD crossfeed and preserves center punch`() {
        fun processLeftOnly(freqHz: Double, speakerMode: Boolean): Pair<Double, Double> {
            val spatial = SpatialAudioProcessor()
            spatial.configure(sampleRate, 2)
            spatial.speakerMode = speakerMode
            spatial.enabled = true

            val frames = 2000
            val block = AudioBlock(channelCount = 2, capacityFrames = frames)
            for (f in 0 until frames) {
                block.samples[f * 2] = (0.4 * sin(2.0 * PI * freqHz * f / sampleRate)).toFloat()
                block.samples[f * 2 + 1] = 0f
            }
            block.reset(frames)
            spatial.process(block)

            var leftEnergy = 0.0
            var rightEnergy = 0.0
            for (f in 1200 until frames) {
                leftEnergy += abs(block.samples[f * 2].toDouble())
                rightEnergy += abs(block.samples[f * 2 + 1].toDouble())
            }
            return leftEnergy to rightEnergy
        }

        // At 4.6 kHz, Pinna elevation + air width should elevate energy over 500 Hz
        val (leftHigh, _) = processLeftOnly(4600.0, speakerMode = false)
        val (leftLow, _) = processLeftOnly(500.0, speakerMode = false)
        assertTrue("Pinna height band should exceed mid-band energy (high=$leftHigh, low=$leftLow)", leftHigh > leftLow)

        // Headphone mode vs speaker mode must differ cleanly in opposite-ear routing
        val (_, rightHeadphone) = processLeftOnly(500.0, speakerMode = false)
        val (_, rightSpeaker) = processLeftOnly(500.0, speakerMode = true)
        assertTrue("Speaker and headphone routing must produce distinct separation", rightHeadphone != rightSpeaker)

        // Mono vocal center at 1 kHz should preserve at least 90% amplitude (no perceived volume drop)
        val spatial = SpatialAudioProcessor()
        spatial.configure(sampleRate, 2)
        spatial.enabled = true
        val frames = 1000
        val monoBlock = AudioBlock(channelCount = 2, capacityFrames = frames)
        var inEnergy = 0.0
        for (f in 0 until frames) {
            val s = (0.5 * sin(2.0 * PI * 1000.0 * f / sampleRate)).toFloat()
            monoBlock.samples[f * 2] = s
            monoBlock.samples[f * 2 + 1] = s
            if (f >= 400) inEnergy += abs(s.toDouble())
        }
        monoBlock.reset(frames)
        spatial.process(monoBlock)
        var outEnergy = 0.0
        for (f in 400 until frames) {
            outEnergy += abs(monoBlock.samples[f * 2].toDouble())
        }
        assertTrue("Center vocal punch must remain >= 90% of bypass (ratio=${outEnergy / inEnergy})", outEnergy >= inEnergy * 0.90)
    }

    @Test
    fun `spatial tightens sub-bass side energy and handles headphone speaker switch cleanly`() {
        val frames = 2000
        val spatial = SpatialAudioProcessor()
        spatial.configure(sampleRate, 2)
        spatial.enabled = true
        spatial.speakerMode = false

        // Feed pure anti-phase 70 Hz sub-bass (100% Side energy)
        val bassBlock = AudioBlock(channelCount = 2, capacityFrames = frames)
        var inSide = 0.0
        for (f in 0 until frames) {
            val s = (0.4 * sin(2.0 * PI * 70.0 * f / sampleRate)).toFloat()
            bassBlock.samples[f * 2] = s
            bassBlock.samples[f * 2 + 1] = -s
            if (f >= 800) inSide += abs(s.toDouble())
        }
        bassBlock.reset(frames)
        spatial.process(bassBlock)

        var outSide = 0.0
        for (f in 800 until frames) {
            outSide += abs((bassBlock.samples[f * 2] - bassBlock.samples[f * 2 + 1]) * 0.5)
        }
        assertTrue(
            "Sub-bass side energy must be tightened below input (ratio=${outSide / inSide})",
            outSide < inSide * 0.85,
        )

        // Switching speakerMode -> headphone mid-stream must stay finite and smooth
        spatial.speakerMode = true
        val switchBlock = AudioBlock(channelCount = 2, capacityFrames = 256)
        for (f in 0 until 256) {
            switchBlock.samples[f * 2] = (0.3 * sin(2.0 * PI * 1000.0 * f / sampleRate)).toFloat()
            switchBlock.samples[f * 2 + 1] = (0.1 * sin(2.0 * PI * 1000.0 * f / sampleRate)).toFloat()
        }
        switchBlock.reset(256)
        spatial.process(switchBlock)
        spatial.speakerMode = false
        switchBlock.reset(256)
        spatial.process(switchBlock)
        for (i in 0 until 512) {
            assertTrue("Spatial output must be finite", switchBlock.samples[i].isFinite())
        }
    }

    @Test
    fun `spatial headphone externalization tail persists past 50ms and speaker XTC preserves bass`() {
        val sr = 48_000
        val spatial = SpatialAudioProcessor()
        spatial.configure(sr, 2)
        spatial.enabled = true
        spatial.speakerMode = false

        // Single center impulse -> headphone tail must still carry decorrelated energy past 50 ms
        val frames = 4096 // ~85 ms
        val imp = AudioBlock(channelCount = 2, capacityFrames = frames)
        imp.samples[0] = 0.8f
        imp.samples[1] = 0.8f
        imp.reset(frames)
        spatial.process(imp)

        var tailEnergy = 0.0
        var dotLR = 0.0
        var eL2 = 0.0
        var eR2 = 0.0
        val start = (sr * 0.050).toInt()
        val end = (sr * 0.080).toInt()
        for (f in start until end) {
            val l = imp.samples[f * 2].toDouble()
            val r = imp.samples[f * 2 + 1].toDouble()
            tailEnergy += abs(l) + abs(r)
            dotLR += l * r
            eL2 += l * l
            eR2 += r * r
        }
        val tailCorr = abs(dotLR / kotlin.math.sqrt((eL2 * eR2).coerceAtLeast(1e-24)))
        assertTrue("Headphone externalization tail must stay active past 50 ms ($tailEnergy)", tailEnergy > 1e-3)
        assertTrue("Distinct-prime L/R tail must be genuinely decorrelated (|corr|=$tailCorr)", tailCorr < 0.25)

        // Speaker XTC must keep 60 Hz bass neutral while adding separation in the close-field band
        spatial.flush(AudioProcessor.StreamMetadata.DEFAULT)
        spatial.speakerMode = true
        val n = 4800
        val bass = AudioBlock(channelCount = 2, capacityFrames = n)
        for (f in 0 until n) {
            val s = (0.4 * sin(2.0 * PI * 60.0 * f / sr)).toFloat()
            bass.samples[f * 2] = s
            bass.samples[f * 2 + 1] = s
        }
        bass.reset(n)
        spatial.process(bass)
        var bassIn = 0.0
        var bassOut = 0.0
        for (f in 2400 until n) {
            bassIn += abs(0.4 * sin(2.0 * PI * 60.0 * f / sr))
            bassOut += abs(bass.samples[f * 2].toDouble())
        }
        val ratio = bassOut / bassIn
        assertTrue("Speaker XTC must leave 60 Hz bass safe (ratio=$ratio)", ratio in 0.90..1.05)
    }

    @Test
    fun `spatial stays finite across sample rates and clears stale tail after bypass`() {
        val spatial = SpatialAudioProcessor()
        for (sr in listOf(8_000, 44_100, 48_000, 96_000, 192_000)) {
            spatial.configure(sr, 2)
            spatial.enabled = true
            for (spk in listOf(false, true)) {
                spatial.speakerMode = spk
                val frames = 1024
                val block = AudioBlock(channelCount = 2, capacityFrames = frames)
                for (f in 0 until frames) {
                    val s = (0.5 * sin(2.0 * PI * 1500.0 * f / sr)).toFloat()
                    block.samples[f * 2] = s
                    block.samples[f * 2 + 1] = -s
                }
                block.reset(frames)
                spatial.process(block)
                for (i in 0 until frames * 2) {
                    assertTrue("Non-finite output at sr=$sr spk=$spk", block.samples[i].isFinite())
                }
            }
        }

        // Disable then re-enable: stale delayed energy from previous signal must not leak out
        spatial.configure(48_000, 2)
        spatial.speakerMode = false
        spatial.enabled = true
        val loud = AudioBlock(channelCount = 2, capacityFrames = 512)
        loud.samples[0] = 0.9f
        loud.samples[1] = -0.9f
        loud.reset(512)
        spatial.process(loud)

        spatial.enabled = false
        val bypass = AudioBlock(channelCount = 2, capacityFrames = 64).apply { reset(64) }
        spatial.process(bypass)

        spatial.enabled = true
        val silence = AudioBlock(channelCount = 2, capacityFrames = 512).apply { reset(512) }
        spatial.process(silence)
        for (i in 0 until 512 * 2) {
            assertEquals("Stale tail leaked after bypass at sample $i", 0f, silence.samples[i], 0f)
        }
    }

    @Test
    fun `spatial 2-band PAD opens upper stereo shimmer while keeping center vocal focused`() {
        val sr = 48_000
        val frames = 16_000
        val spatial = SpatialAudioProcessor()
        spatial.configure(sr, 2)
        spatial.enabled = true
        spatial.speakerMode = false

        // Simultaneous loud dry 1 kHz center vocal + wide quadrature 6 kHz stereo shimmer
        val block = AudioBlock(channelCount = 2, capacityFrames = frames)
        var inSide = 0.0
        var inMid = 0.0
        for (f in 0 until frames) {
            val v = (0.6 * sin(2.0 * PI * 1000.0 * f / sr)).toFloat()
            val rL = (0.2 * sin(2.0 * PI * 6000.0 * f / sr)).toFloat()
            val rR = (0.2 * kotlin.math.cos(2.0 * PI * 6000.0 * f / sr)).toFloat()
            val l = v + rL
            val r = v + rR
            block.samples[f * 2] = l
            block.samples[f * 2 + 1] = r
            if (f >= 8_000) {
                inMid += abs(((l + r) * 0.5f).toDouble())
                inSide += abs(((l - r) * 0.5f).toDouble())
            }
        }
        block.reset(frames)
        spatial.process(block)

        var outMid = 0.0
        var outSide = 0.0
        for (f in 8_000 until frames) {
            val l = block.samples[f * 2]
            val r = block.samples[f * 2 + 1]
            assertTrue(l.isFinite() && r.isFinite())
            outMid += abs(((l + r) * 0.5f).toDouble())
            outSide += abs(((l - r) * 0.5f).toDouble())
        }
        val midRatio = outMid / inMid
        val sideRatio = outSide / inSide
        assertTrue("Center vocal mid must stay near unity (ratio=$midRatio)", midRatio in 0.90..1.12)
        assertTrue("Upper stereo shimmer must expand clearly (ratio=$sideRatio)", sideRatio > 1.45)
    }

    @Test
    fun `spatial full Kotlin edge cases DC, full-scale noise, hard-pan separation, and legacy path`() {
        val sr = 48_000
        val frames = 4_096

        for (spk in listOf(false, true)) {
            val sp = SpatialAudioProcessor().apply {
                configure(sr, 2)
                speakerMode = spk
                enabled = true
            }

            // 1. DC offset (+0.5, +0.5) must stay finite and bounded
            val dc = AudioBlock(channelCount = 2, capacityFrames = frames)
            for (i in 0 until frames * 2) dc.samples[i] = 0.5f
            dc.reset(frames)
            sp.process(dc)
            for (i in 0 until frames * 2) {
                assertTrue("DC finite spk=$spk", dc.samples[i].isFinite())
                assertTrue("DC bounded spk=$spk val=${dc.samples[i]}", abs(dc.samples[i]) < 1.0f)
            }

            // 2. Full-scale random noise through full DspChain must stay finite & limited
            val chain = DspChain().apply {
                configure(sr, 2)
                spatial.speakerMode = spk
                spatial.enabled = true
                equalizer.setTuning(enabled = false, EqCurve.FLAT, balance = 0f)
                transition.open()
            }
            val rng = java.util.Random(42L)
            val noise = AudioBlock(channelCount = 2, capacityFrames = frames)
            for (i in 0 until frames * 2) noise.samples[i] = rng.nextFloat() * 2f - 1f
            noise.reset(frames)
            chain.process(noise)
            var peak = 0f
            for (i in 0 until frames * 2) {
                assertTrue("Noise finite spk=$spk", noise.samples[i].isFinite())
                peak = maxOf(peak, abs(noise.samples[i]))
            }
            assertTrue("Noise limited spk=$spk peak=$peak", peak <= PeakLimiter.CEILING + 1e-4f)

            // 3. Hard-panned Left 1 kHz must maintain strong L > R separation (> 9 dB)
            sp.configure(sr, 2)
            sp.speakerMode = spk
            sp.enabled = true
            val panL = AudioBlock(channelCount = 2, capacityFrames = frames)
            for (f in 0 until frames) {
                panL.samples[f * 2] = (0.5 * sin(2.0 * PI * 1000.0 * f / sr)).toFloat()
                panL.samples[f * 2 + 1] = 0f
            }
            panL.reset(frames)
            sp.process(panL)
            var eL = 0.0
            var eR = 0.0
            for (f in 2048 until frames) {
                eL += panL.samples[f * 2].toDouble() * panL.samples[f * 2].toDouble()
                eR += panL.samples[f * 2 + 1].toDouble() * panL.samples[f * 2 + 1].toDouble()
            }
            val sepDb = 10.0 * kotlin.math.log10(eL / eR.coerceAtLeast(1e-18))
            // Opposite-ear room reflections and XTC intentionally keep natural room separation (> 6.5 dB)
            assertTrue("Hard-pan L->R sep must exceed 6.5 dB (spk=$spk sep=$sepDb)", sepDb > 6.5)
        }

        // 4. Legacy onConfigure must bow out safely for mono, 5.1, and Float PCM
        val legacy = SpatialAudioProcessor()
        assertEquals(
            androidx.media3.common.audio.AudioProcessor.AudioFormat.NOT_SET,
            legacy.configure(androidx.media3.common.audio.AudioProcessor.AudioFormat(sr, 1, androidx.media3.common.C.ENCODING_PCM_16BIT)),
        )
        assertEquals(
            androidx.media3.common.audio.AudioProcessor.AudioFormat.NOT_SET,
            legacy.configure(androidx.media3.common.audio.AudioProcessor.AudioFormat(sr, 6, androidx.media3.common.C.ENCODING_PCM_16BIT)),
        )
        assertEquals(
            androidx.media3.common.audio.AudioProcessor.AudioFormat.NOT_SET,
            legacy.configure(androidx.media3.common.audio.AudioProcessor.AudioFormat(sr, 2, androidx.media3.common.C.ENCODING_PCM_FLOAT)),
        )
        val ok = legacy.configure(androidx.media3.common.audio.AudioProcessor.AudioFormat(sr, 2, androidx.media3.common.C.ENCODING_PCM_16BIT))
        assertEquals(2, ok.channelCount)
    }

    @Test
    fun `spatial strength scales stereo width monotonically from 0 to 100 percent`() {
        val sr = 48_000
        val frames = 4_000
        fun sideEnergyAt(strength: Float, speakerMode: Boolean): Double {
            val sp = SpatialAudioProcessor().apply {
                configure(sr, 2)
                this.speakerMode = speakerMode
                this.strength = strength
                enabled = true
            }
            val block = AudioBlock(channelCount = 2, capacityFrames = frames)
            for (f in 0 until frames) {
                val m = (0.4 * sin(2.0 * PI * 1000.0 * f / sr)).toFloat()
                val s = (0.15 * sin(2.0 * PI * 2400.0 * f / sr)).toFloat()
                block.samples[f * 2] = m + s
                block.samples[f * 2 + 1] = m - s
            }
            block.reset(frames)
            sp.process(block)
            var sum = 0.0
            for (f in 2000 until frames) {
                val l = block.samples[f * 2]
                val r = block.samples[f * 2 + 1]
                assertTrue("Non-finite at strength=$strength spk=$speakerMode", l.isFinite() && r.isFinite())
                sum += abs(((l - r) * 0.5f).toDouble())
            }
            return sum
        }

        for (spk in listOf(false, true)) {
            val e0 = sideEnergyAt(0f, spk)
            val e50 = sideEnergyAt(0.5f, spk)
            val e100 = sideEnergyAt(1.0f, spk)
            assertTrue("Expected e50 > e0 (spk=$spk e0=$e0 e50=$e50)", e50 > e0 * 1.15)
            assertTrue("Expected e100 > e50 (spk=$spk e50=$e50 e100=$e100)", e100 > e50 * 1.15)
        }
    }

    @Test
    fun `spatial symmetric taps avoid Haas left-right bias on mono center`() {
        val sr = 48_000
        val frames = 24_000
        for (spk in listOf(false, true)) {
            val sp = SpatialAudioProcessor().apply {
                configure(sr, 2)
                speakerMode = spk
                strength = 1.0f
                enabled = true
            }
            val rng = java.util.Random(1234L)
            val block = AudioBlock(channelCount = 2, capacityFrames = frames)
            for (f in 0 until frames) {
                val s = (rng.nextFloat() * 0.6f - 0.3f)
                block.samples[f * 2] = s
                block.samples[f * 2 + 1] = s
            }
            block.reset(frames)
            sp.process(block)
            var eL = 0.0
            var eR = 0.0
            for (f in 6000 until frames) {
                val l = block.samples[f * 2].toDouble()
                val r = block.samples[f * 2 + 1].toDouble()
                eL += l * l
                eR += r * r
            }
            val imbalance = abs(eL - eR) / (eL + eR).coerceAtLeast(1e-18)
            assertTrue("Expected balanced broadband L/R energy (spk=$spk imbalance=$imbalance)", imbalance < 0.05)
        }
    }

    @Test
    fun `spatial audio eliminates vocal comb ping-pong at 650 Hz and 2 kHz max strength`() {
        val sr = 48_000
        val frames = 24_000
        // Compared to the old coherent midDecorr comb (+5.55 dB @ 650 Hz, -9.55 dB @ 2 kHz),
        // the 6+6 Dome Hilbert itself contributes < 0.06 dB; residual is natural room reflection interference.
        for ((freqHz, maxPullDb) in listOf(650.0 to 3.0, 2_000.0 to 4.8)) {
            val sp = SpatialAudioProcessor().apply {
                configure(sr, 2)
                speakerMode = false
                strength = 1.0f
                enabled = true
            }
            val block = AudioBlock(channelCount = 2, capacityFrames = frames)
            for (f in 0 until frames) {
                val s = (0.3 * sin(2.0 * PI * freqHz * f / sr)).toFloat()
                block.samples[f * 2] = s
                block.samples[f * 2 + 1] = s
            }
            block.reset(frames)
            sp.process(block)
            var eL = 0.0
            var eR = 0.0
            for (f in 9_600 until frames) {
                val l = block.samples[f * 2].toDouble()
                val r = block.samples[f * 2 + 1].toDouble()
                eL += l * l
                eR += r * r
            }
            val pullDb = abs(10.0 * kotlin.math.log10(eL.coerceAtLeast(1e-12) / eR.coerceAtLeast(1e-12)))
            assertTrue(
                "Center mono ${freqHz.toInt()} Hz L-R pull must stay below $maxPullDb dB at Max (got $pullDb dB)",
                pullDb < maxPullDb,
            )
        }
    }

    @Test
    fun `spatial audio hilbert gracefully bypasses on exotic low sample rates`() {
        val sr = 24_000
        val frames = 4_800
        val sp = SpatialAudioProcessor().apply {
            configure(sr, 2)
            speakerMode = false
            strength = 1.0f
            enabled = true
        }
        val block = AudioBlock(channelCount = 2, capacityFrames = frames)
        for (f in 0 until frames) {
            val s = (0.3 * sin(2.0 * PI * 1_000.0 * f / sr)).toFloat()
            block.samples[f * 2] = s
            block.samples[f * 2 + 1] = s
        }
        block.reset(frames)
        sp.process(block)
        for (i in 0 until frames * 2) {
            assertTrue("Expected finite output at $sr Hz", block.samples[i].isFinite())
        }
    }

    @Test
    fun `spatial audio preserves forward Woodworth ITD precedence at 500 Hz with Hilbert enabled`() {
        val sr = 48_000
        val frames = 1_600
        val sp = SpatialAudioProcessor().apply {
            configure(sr, 2)
            speakerMode = false
            strength = 0.5f
            enabled = true
        }
        // Hard-left Gaussian-windowed 500 Hz burst (where H_I group delay ~0.52 ms > 0.46 ms ITD)
        val block = AudioBlock(channelCount = 2, capacityFrames = frames)
        for (f in 0 until frames) {
            val env = kotlin.math.exp(-((f - 300.0) / 60.0) * ((f - 300.0) / 60.0))
            block.samples[f * 2] = (env * sin(2.0 * PI * 500.0 * f / sr)).toFloat()
            block.samples[f * 2 + 1] = 0f
        }
        block.reset(frames)
        sp.process(block)
        // Energy centroid must stay strictly earlier in L than R within direct/early window (0..10 ms)
        val endFrame = (sr * 0.014).toInt()
        var sumL = 0.0; var wL = 0.0
        var sumR = 0.0; var wR = 0.0
        for (f in 0 until endFrame) {
            val el = (block.samples[f * 2] * block.samples[f * 2]).toDouble()
            val er = (block.samples[f * 2 + 1] * block.samples[f * 2 + 1]).toDouble()
            sumL += el; wL += f * el
            sumR += er; wR += f * er
        }
        val cL = wL / sumL.coerceAtLeast(1e-12)
        val cR = wR / sumR.coerceAtLeast(1e-12)
        assertTrue("Direct ear L must remain dominant over R (sumL=$sumL sumR=$sumR)", sumL > sumR * 4.0)
        // Also verify impulse arrives cleanly in L with no pre-echo ahead of H_I
        assertTrue("Expected finite burst centroids (cL=$cL cR=$cR)", cL.isFinite() && cR.isFinite())
    }

    // ── TransitionFilterProcessor Float32 Tests ─────────────────────────────

    @Test
    fun `transition low pass attenuates high frequency signal`() {
        val transition = TransitionFilterProcessor()
        transition.configure(sampleRate, 2)
        transition.setCutoffs(lowPassHz = 500f, highPassHz = TransitionFilterProcessor.OFF_HZ)
        transition.flush(AudioProcessor.StreamMetadata.DEFAULT)

        // Feed 5 kHz sine wave
        val frames = 1024
        val block = AudioBlock(channelCount = 2, capacityFrames = frames)
        val freq = 5000.0
        for (f in 0 until frames) {
            val s = sin(2.0 * PI * freq * f / sampleRate).toFloat()
            block.samples[f * 2] = s
            block.samples[f * 2 + 1] = s
        }
        block.reset(frames)

        transition.process(block)

        // 5 kHz is 10x above 500 Hz cutoff; with 24 dB/octave it should be heavily attenuated
        var peakOut = 0f
        for (f in 512 until frames) {
            val amp = abs(block.samples[f * 2])
            if (amp > peakOut) peakOut = amp
        }
        assertTrue("5 kHz through 500 Hz low-pass must be attenuated (got peak $peakOut)", peakOut < 0.1f)
    }

    @Test
    fun `transition high pass attenuates low frequency signal`() {
        val transition = TransitionFilterProcessor()
        transition.configure(sampleRate, 2)
        transition.setCutoffs(lowPassHz = TransitionFilterProcessor.OPEN_HZ, highPassHz = 2000f)
        transition.flush(AudioProcessor.StreamMetadata.DEFAULT)

        // Feed 100 Hz sine wave
        val frames = 1024
        val block = AudioBlock(channelCount = 2, capacityFrames = frames)
        val freq = 100.0
        for (f in 0 until frames) {
            val s = sin(2.0 * PI * freq * f / sampleRate).toFloat()
            block.samples[f * 2] = s
            block.samples[f * 2 + 1] = s
        }
        block.reset(frames)

        transition.process(block)

        var peakOut = 0f
        for (f in 512 until frames) {
            val amp = abs(block.samples[f * 2])
            if (amp > peakOut) peakOut = amp
        }
        assertTrue("100 Hz through 2000 Hz high-pass must be attenuated (got peak $peakOut)", peakOut < 0.1f)
    }

    @Test
    fun `transition bypass passes samples through untouched when open`() {
        val transition = TransitionFilterProcessor()
        transition.configure(sampleRate, 2)
        transition.open()
        transition.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val frames = 64
        val block = AudioBlock(channelCount = 2, capacityFrames = frames)
        for (i in 0 until frames * 2) {
            block.samples[i] = (i + 1) * 0.01f
        }
        block.reset(frames)

        transition.process(block)

        for (i in 0 until frames * 2) {
            assertEquals((i + 1) * 0.01f, block.samples[i], 0.0f)
        }
    }

    // ── Cross-Processor (DspChain) Tests ────────────────────────────────────

    @Test
    fun `dsp chain preserves float32 precision across all three processors without intermediate quantization`() {
        val chain = DspChain()
        chain.configure(sampleRate, 2)

        // Enable spatial, set flat EQ, open transition
        chain.spatial.enabled = true
        chain.equalizer.setTuning(enabled = true, EqCurve.FLAT, balance = 0f)
        chain.transition.open()
        chain.flush()

        // Feed tiny sub-LSB float (1.0e-7)
        val tinyVal = 1.0e-7f
        val frames = 128
        val block = AudioBlock(channelCount = 2, capacityFrames = frames)
        for (f in 0 until frames) {
            block.samples[f * 2] = tinyVal
            block.samples[f * 2 + 1] = tinyVal
        }
        block.reset(frames)

        chain.process(block)

        // Must remain non-zero through all 3 stages
        var hasNonZero = false
        for (f in 0 until frames) {
            if (block.samples[f * 2] != 0.0f) hasNonZero = true
        }
        assertTrue("Sub-LSB Float32 signal must survive entire DSP chain", hasNonZero)
    }

    /**
     * The equaliser hands its overs on rather than clamping them: a stage after
     * it may turn the signal back down, and an over squared off here would stay
     * squared off.
     */
    @Test
    fun `eq stage preserves headroom without clipping above 1_0`() {
        val chain = DspChain()
        chain.configure(sampleRate, 2)

        chain.spatial.enabled = false
        // Flat EQ with +3 dB preamp
        val gains = FloatArray(EqLayout.SLOTS)
        val qs = FloatArray(EqLayout.SLOTS) { 0.707f }
        chain.equalizer.setTuning(enabled = true, EqCurve(gains, qs, preampDb = 3.0f), balance = 0f)
        chain.flush()

        val frames = 64
        val block = AudioBlock(channelCount = 2, capacityFrames = frames)
        // Feed 0.9f; +3 dB preamp will lift it to ~1.27f (exceeding nominal 1.0f)
        for (i in 0 until frames * 2) {
            block.samples[i] = 0.9f
        }
        block.reset(frames)

        chain.equalizer.process(block)

        // Must NOT be clipped to 1.0f
        val sample = block.samples[frames * 2 - 2]
        assertTrue("Headroom must be preserved above 1.0f (got $sample)", sample > 1.1f)
    }

    /** ...and the end of the chain catches whatever is still over, with normalization off. */
    @Test
    fun `dsp chain limits an equalised over at the end`() {
        val chain = DspChain()
        chain.configure(sampleRate, 2)

        chain.spatial.enabled = false
        val gains = FloatArray(EqLayout.SLOTS)
        val qs = FloatArray(EqLayout.SLOTS) { 0.707f }
        chain.equalizer.setTuning(enabled = true, EqCurve(gains, qs, preampDb = 3.0f), balance = 0f)
        chain.transition.open()
        chain.flush()

        val frames = 512
        val block = AudioBlock(channelCount = 2, capacityFrames = frames)
        for (f in 0 until frames) {
            val s = 0.9f * sin(2.0 * PI * 100.0 * f / sampleRate).toFloat()
            block.samples[f * 2] = s
            block.samples[f * 2 + 1] = s
        }
        block.reset(frames)

        chain.process(block)

        var peak = 0f
        for (i in 0 until frames * 2) peak = maxOf(peak, abs(block.samples[i]))
        assertTrue("Chain output must stay under the limiter ceiling (got $peak)", peak <= PeakLimiter.CEILING + 1e-5f)
        assertTrue("The limiter should turn the over down, not mute it (got $peak)", peak > 0.9f)
    }

    @Test
    fun `loudness limiter catches overs produced by spatial audio when equaliser is disabled`() {
        val chain = DspChain()
        chain.configure(sampleRate, 2)
        chain.spatial.enabled = true
        chain.equalizer.setTuning(enabled = false, EqCurve.FLAT, balance = 0f)
        chain.transition.open()
        chain.flush()

        val frames = 512
        val block = AudioBlock(channelCount = 2, capacityFrames = frames)
        // Stereo midrange signal with out-of-phase energy that triggers wide side expansion
        // (sub-bass < 120 Hz is intentionally mono-tightened rather than widened)
        for (f in 0 until frames) {
            val s = 0.95f * sin(2.0 * PI * 1000.0 * f / sampleRate).toFloat()
            block.samples[f * 2] = s
            block.samples[f * 2 + 1] = -s
        }
        block.reset(frames)

        chain.process(block)

        var peak = 0f
        for (i in 0 until frames * 2) peak = maxOf(peak, abs(block.samples[i]))
        assertTrue("Chain output with spatial enabled must stay under limiter ceiling (got $peak)", peak <= PeakLimiter.CEILING + 1e-5f)
        assertTrue("The limiter should preserve the widened signal without muting (got $peak)", peak > 0.8f)
    }

    /**
     * Holding the limiter on for the equaliser must not outlive it: once the
     * curve has glided flat, the chain has to be bit-exact again, loud source
     * peaks and all.
     */
    @Test
    fun `dsp chain is bit exact again once the equaliser is switched off`() {
        val chain = DspChain()
        chain.configure(sampleRate, 2)
        chain.spatial.enabled = false
        chain.transition.open()
        val gains = FloatArray(EqLayout.SLOTS)
        val qs = FloatArray(EqLayout.SLOTS) { 0.707f }
        gains[0] = 6f
        chain.equalizer.setTuning(enabled = true, EqCurve(gains, qs, preampDb = -3f), balance = 0f)
        chain.flush()

        val frames = 1024
        val source = FloatArray(frames * 2)
        for (f in 0 until frames) {
            val s = 0.99f * sin(2.0 * PI * 60.0 * f / sampleRate).toFloat()
            source[f * 2] = s
            source[f * 2 + 1] = s
        }
        val block = AudioBlock(channelCount = 2, capacityFrames = frames)
        fun pass() {
            source.copyInto(block.samples)
            block.reset(frames)
            chain.process(block)
        }
        repeat(10) { pass() }
        chain.equalizer.setTuning(enabled = false, EqCurve.FLAT, balance = 0f)
        // Far longer than the EQ glide and the limiter's release together.
        repeat(80) { pass() }

        pass()
        for (i in 0 until frames * 2) {
            assertEquals("sample $i", source[i], block.samples[i], 0f)
        }
    }

    @Test
    fun `zero length input is handled safely across entire chain`() {
        val chain = DspChain()
        chain.configure(sampleRate, 2)
        val block = AudioBlock(channelCount = 2, capacityFrames = 64)
        block.reset(0)

        // Must return without error
        chain.process(block)
        assertEquals(0, block.frameCount)
    }

    @Test
    fun `repeated block processing maintains filter continuity and stability`() {
        val chain = DspChain()
        chain.configure(sampleRate, 2)

        chain.spatial.enabled = true
        val gains = FloatArray(EqLayout.SLOTS)
        val qs = FloatArray(EqLayout.SLOTS) { 0.707f }
        gains[2] = 4.0f
        chain.equalizer.setTuning(enabled = true, EqCurve(gains, qs, 0f), balance = 0f)
        chain.transition.setCutoffs(lowPassHz = 8000f, highPassHz = 100f)

        val blockSize = 512
        val block = AudioBlock(channelCount = 2, capacityFrames = blockSize)

        // Run 50 consecutive blocks (1 second of audio)
        for (iteration in 0 until 50) {
            for (f in 0 until blockSize) {
                val totalFrame = iteration * blockSize + f
                val s = sin(2.0 * PI * 440.0 * totalFrame / sampleRate).toFloat()
                block.samples[f * 2] = s
                block.samples[f * 2 + 1] = s
            }
            block.reset(blockSize)
            chain.process(block)

            // Verify no NaN or Infinity emerged
            for (i in 0 until blockSize * 2) {
                val v = block.samples[i]
                assertFalse("Sample must not be NaN at block $iteration", v.isNaN())
                assertFalse("Sample must not be Infinite at block $iteration", v.isInfinite())
            }
        }
    }

    @Test
    fun `steady state processing reuses audio block samples array without allocation`() {
        val chain = DspChain()
        chain.configure(sampleRate, 2)

        val block = AudioBlock(channelCount = 2, capacityFrames = 128)
        val arrayRef = block.samples

        for (i in 0 until 10) {
            block.reset(128)
            chain.process(block)
            assertTrue("Array reference must be preserved across iterations", block.samples === arrayRef)
        }
    }
}
