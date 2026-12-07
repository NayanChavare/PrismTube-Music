package com.music.bitchord.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.music.bitchord.playback.audio.AudioBlock
import com.music.bitchord.playback.audio.PcmBoundary
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * Multi-band psychoacoustic Binaural / Atmos-style Spatializer running directly
 * inside ExoPlayer's Float32 DSP pipeline (where OEM audio effects cannot
 * intercept or dull it).
 *
 * Instead of boosting the full-band difference signal alone (which hollows out
 * sub-bass and produces comb-filtered transients), this stages four perceptual
 * cues modeled after studio binaural & Atmos headphone rendering:
 *  1. **Sub-bass anchor (< 160 Hz)**: keeps kick drums and 808s tight and centered
 *     with subtle low-punch makeup so spatial widening never thins the low end.
 *  2. **Shaped soundstage + height air (> 2.8 kHz)**: locks lead vocals in the
 *     center while expanding mid body (~1.95x) and upper pinna/air harmonics
 *     (~2.35x + air tilt) outward above and around the listener.
 *  3. **Anatomical HRTF ITD + ILD crossfeed (~0.48 ms head diffraction @ 1.5 kHz)**:
 *     wraps opposite-channel acoustics around a modeled head width rather than
 *     playing an artificial long slap delay.
 *  4. **Damped 4-tap early-reflection room matrix (7.3–23.3 ms)**: band-limited
 *     decorrelated early reflections add tactile front-to-back depth and 3D
 *     envelopment without smearing transients or muddying vocals.
 */
@UnstableApi
class SpatialAudioProcessor : BaseAudioProcessor() {

    @Volatile
    var enabled: Boolean = false

    private var sampleRate: Int = 0
    private var channelCount: Int = 0

    // Frequency-shaping coefficients
    private var bassCoef = 0f
    private var airCoef = 0f
    private var ildCoef = 0f
    private var reflLowCoef = 0f
    private var reflHighCoef = 0f

    // Crossover & filter states
    private var bassLpMid = 0f
    private var bassLpSide = 0f
    private var airLpMid = 0f
    private var airLpSide = 0f
    private var ildL1 = 0f
    private var ildL2 = 0f
    private var ildR1 = 0f
    private var ildR2 = 0f
    private var reflLpL = 0f
    private var reflLpR = 0f
    private var reflHpPrevInL = 0f
    private var reflHpPrevInR = 0f
    private var reflHpPrevOutL = 0f
    private var reflHpPrevOutR = 0f

    // Shared ring buffers for anatomical ITD + early reflections
    private var delayLeft = FloatArray(0)
    private var delayRight = FloatArray(0)
    private var delaySize = 0
    private var writeIndex = 0

    // Precomputed integer delay offsets (samples)
    private var itdSamples = 1
    private var tap1Samples = 1
    private var tap2Samples = 1
    private var tap3Samples = 1
    private var tap4Samples = 1

    private val limiter = PeakLimiter()

    /**
     * Configures the Float32 DSP engine for [sampleRate] and [channelCount].
     */
    fun configure(sampleRate: Int, channelCount: Int) {
        this.sampleRate = sampleRate
        this.channelCount = channelCount
        limiter.configure(sampleRate)
        if (channelCount != 2 || sampleRate <= 0) {
            delayLeft = FloatArray(0)
            delayRight = FloatArray(0)
            delaySize = 0
            writeIndex = 0
            resetFilterState()
            return
        }

        bassCoef = onePoleCoef(BASS_CROSSOVER_HZ, sampleRate)
        airCoef = onePoleCoef(AIR_SHELF_HZ, sampleRate)
        ildCoef = onePoleCoef(ILD_SHADOW_HZ, sampleRate)
        reflLowCoef = onePoleCoef(REFL_LOWPASS_HZ, sampleRate)
        reflHighCoef = exp(-2.0 * PI * REFL_HIGHPASS_HZ / sampleRate).toFloat()

        itdSamples = msToSamples(ITD_MS, sampleRate)
        tap1Samples = msToSamples(TAP1_MS, sampleRate)
        tap2Samples = msToSamples(TAP2_MS, sampleRate)
        tap3Samples = msToSamples(TAP3_MS, sampleRate)
        tap4Samples = msToSamples(TAP4_MS, sampleRate)

        val requiredSize = maxOf(itdSamples, tap1Samples, tap2Samples, tap3Samples, tap4Samples) + 2
        if (delayLeft.size != requiredSize) {
            delayLeft = FloatArray(requiredSize)
            delayRight = FloatArray(requiredSize)
        }
        delaySize = requiredSize
        onFlush()
    }

    /**
     * Processes interleaved Float32 audio samples in [block] in-place.
     * Preserves dynamic headroom without clamping to [-1.0f, +1.0f].
     */
    fun process(block: AudioBlock) {
        if (!enabled || block.frameCount == 0 || block.channelCount != 2) return
        val ringSize = delaySize
        if (ringSize <= 0) return

        val samples = block.samples
        val totalSamples = block.frameCount * 2
        var idx = 0
        var w = writeIndex
        val dL = delayLeft
        val dR = delayRight

        val cBass = bassCoef
        val cAir = airCoef
        val cIld = ildCoef
        val cReflLp = reflLowCoef
        val cReflHp = reflHpPrevOutCoef()

        var sBassMid = bassLpMid
        var sBassSide = bassLpSide
        var sAirMid = airLpMid
        var sAirSide = airLpSide
        var sIldL1 = ildL1
        var sIldL2 = ildL2
        var sIldR1 = ildR1
        var sIldR2 = ildR2
        var sReflLpL = reflLpL
        var sReflLpR = reflLpR
        var sReflHpInL = reflHpPrevInL
        var sReflHpInR = reflHpPrevInR
        var sReflHpOutL = reflHpPrevOutL
        var sReflHpOutR = reflHpPrevOutR

        val oItd = itdSamples
        val oT1 = tap1Samples
        val oT2 = tap2Samples
        val oT3 = tap3Samples
        val oT4 = tap4Samples

        while (idx < totalSamples) {
            val left = samples[idx]
            val right = samples[idx + 1]

            // Store dry signal in delay line before stage shaping
            dL[w] = left
            dR[w] = right

            // 1. Mid / Side decomposition + 3-band spatial separation
            val mid = (left + right) * 0.5f
            val side = (left - right) * 0.5f

            sBassMid += cBass * (mid - sBassMid)
            sBassSide += cBass * (side - sBassSide)
            val upperMid = mid - sBassMid
            val upperSide = side - sBassSide

            sAirMid += cAir * (upperMid - sAirMid)
            sAirSide += cAir * (upperSide - sAirSide)
            val bodyMid = sAirMid
            val airMid = upperMid - sAirMid
            val bodySide = sAirSide
            val airSide = upperSide - sAirSide

            // Tight, punchy bass anchor; locked center vocals; lifted 3D outer stage & air height
            val shapedMid = sBassMid * BASS_ANCHOR_GAIN + bodyMid * CENTER_BODY_GAIN + airMid * AIR_MID_GAIN
            val shapedSide = sBassSide * BASS_SIDE_GAIN + bodySide * BODY_SIDE_WIDTH + airSide * AIR_SIDE_WIDTH

            var spatialL = shapedMid + shapedSide
            var spatialR = shapedMid - shapedSide

            // 2. Anatomical HRTF ITD (~0.48ms) + 2-stage 1.5kHz head-shadow crossfeed
            val itdIdx = wrapIndex(w - oItd, ringSize)
            val rawItdR = dR[itdIdx]
            val rawItdL = dL[itdIdx]
            sIldL1 += cIld * (rawItdR - sIldL1)
            sIldL2 += cIld * (sIldL1 - sIldL2)
            sIldR1 += cIld * (rawItdL - sIldR1)
            sIldR2 += cIld * (sIldR1 - sIldR2)
            spatialL += sIldL2 * ITD_CROSSFEED_GAIN
            spatialR += sIldR2 * ITD_CROSSFEED_GAIN

            // 3. Asymmetric 4-tap early room reflections (band-limited 320Hz - 5.2kHz)
            val t1Idx = wrapIndex(w - oT1, ringSize)
            val t2Idx = wrapIndex(w - oT2, ringSize)
            val t3Idx = wrapIndex(w - oT3, ringSize)
            val t4Idx = wrapIndex(w - oT4, ringSize)

            // Cross-polarized opposite/same ear reflection sums keep vocals out of mud
            val rawReflL = dR[t1Idx] * REFL_W1 - dL[t2Idx] * REFL_W2 + dR[t3Idx] * REFL_W3 - dL[t4Idx] * REFL_W4
            val rawReflR = dL[t1Idx] * REFL_W1 - dR[t2Idx] * REFL_W2 + dL[t3Idx] * REFL_W3 - dR[t4Idx] * REFL_W4

            // High-pass ~320Hz then Low-pass ~5.2kHz
            val hpL = cReflHp * (sReflHpOutL + rawReflL - sReflHpInL)
            sReflHpInL = rawReflL
            sReflHpOutL = hpL
            sReflLpL += cReflLp * (hpL - sReflLpL)

            val hpR = cReflHp * (sReflHpOutR + rawReflR - sReflHpInR)
            sReflHpInR = rawReflR
            sReflHpOutR = hpR
            sReflLpR += cReflLp * (hpR - sReflLpR)

            spatialL += sReflLpL * REFL_MIX_GAIN
            spatialR += sReflLpR * REFL_MIX_GAIN

            samples[idx] = spatialL * OUTPUT_GAIN
            samples[idx + 1] = spatialR * OUTPUT_GAIN

            w++
            if (w >= ringSize) w = 0
            idx += 2
        }

        writeIndex = w
        bassLpMid = sBassMid
        bassLpSide = sBassSide
        airLpMid = sAirMid
        airLpSide = sAirSide
        ildL1 = sIldL1
        ildL2 = sIldL2
        ildR1 = sIldR1
        ildR2 = sIldR2
        reflLpL = sReflLpL
        reflLpR = sReflLpR
        reflHpPrevInL = sReflHpInL
        reflHpPrevInR = sReflHpInR
        reflHpPrevOutL = sReflHpOutL
        reflHpPrevOutR = sReflHpOutR
    }

    private fun reflHpPrevOutCoef(): Float = reflHighCoef

    private fun onePoleCoef(cutoffHz: Float, sr: Int): Float =
        (1.0 - exp(-2.0 * PI * cutoffHz / sr)).toFloat()

    private fun msToSamples(ms: Float, sr: Int): Int =
        (sr * ms / 1000f).roundToInt().coerceAtLeast(1)

    private fun wrapIndex(idx: Int, size: Int): Int = if (idx < 0) idx + size else idx

    private fun resetFilterState() {
        bassLpMid = 0f
        bassLpSide = 0f
        airLpMid = 0f
        airLpSide = 0f
        ildL1 = 0f
        ildL2 = 0f
        ildR1 = 0f
        ildR2 = 0f
        reflLpL = 0f
        reflLpR = 0f
        reflHpPrevInL = 0f
        reflHpPrevInR = 0f
        reflHpPrevOutL = 0f
        reflHpPrevOutR = 0f
    }

    /**
     * Stereo 16-bit only: the widening is written in terms of a left and a
     * right sample, and there is no mid/side of a mono voice note or of a 5.1
     * mix to widen.
     *
     * Bowing out with [AudioProcessor.AudioFormat.NOT_SET] rather than an
     * [AudioProcessor.UnhandledAudioFormatException] is what keeps those
     * tracks playable at all.
     * [DefaultAudioSink][androidx.media3.exoplayer.audio.DefaultAudioSink]
     * configures every processor in its chain whether or not the effect is
     * switched on, and a throw from any
     * of them fails the whole sink — the renderer dies with
     * "MediaCodecAudioRenderer error" before a sample is written. NOT_SET
     * means "inactive for this format" and the chain routes around this
     * processor instead.
     *
     * Nothing from YouTube is anything but stereo, so this only ever showed
     * itself on files from the device: every mono or multichannel track in the
     * local library failed to play while downloads were fine.
     */
    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT || inputAudioFormat.channelCount != 2) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        configure(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
        return inputAudioFormat
    }

    override fun onFlush() {
        delayLeft.fill(0f)
        delayRight.fill(0f)
        writeIndex = 0
        resetFilterState()
        limiter.reset()
    }

    override fun onReset() {
        delayLeft = FloatArray(0)
        delayRight = FloatArray(0)
        delaySize = 0
        writeIndex = 0
        channelCount = 0
        sampleRate = 0
        resetFilterState()
        limiter.reset()
    }

    override fun queueInput(inputBuffer: java.nio.ByteBuffer) {
        val frameCount = inputBuffer.remaining() / BYTES_PER_FRAME
        if (frameCount == 0) return
        val outputBuffer = replaceOutputBuffer(frameCount * BYTES_PER_FRAME)

        if (!enabled || delaySize <= 0) {
            outputBuffer.put(inputBuffer)
            outputBuffer.flip()
            return
        }

        inputBuffer.order(ByteOrder.nativeOrder())
        outputBuffer.order(ByteOrder.nativeOrder())

        val block = legacyScratchBlock(frameCount)
        PcmBoundary.decode(
            inputBuffer = inputBuffer,
            encoding = com.music.bitchord.playback.audio.PcmEncoding.PCM_16BIT,
            destinationBlock = block,
            maxFrames = frameCount,
        )
        process(block)
        val total = block.frameCount * 2
        val samples = block.samples
        var i = 0
        while (i < total) {
            val left = samples[i]
            val right = samples[i + 1]
            val peak = maxOf(abs(left), abs(right))
            val limiterGain = limiter.gainFor(peak)
            outputBuffer.putShort(PcmBoundary.clamp16FromFloat(left * limiterGain))
            outputBuffer.putShort(PcmBoundary.clamp16FromFloat(right * limiterGain))
            i += 2
        }

        outputBuffer.flip()
    }

    private var scratchBlock: AudioBlock? = null

    private fun legacyScratchBlock(frames: Int): AudioBlock {
        val current = scratchBlock
        if (current != null && current.capacityFrames >= frames) return current
        return AudioBlock(channelCount = 2, capacityFrames = frames).also { scratchBlock = it }
    }

    private companion object {
        const val BYTES_PER_FRAME = 4 // stereo, 16-bit

        const val BASS_CROSSOVER_HZ = 110f
        const val AIR_SHELF_HZ = 2_800f
        const val ILD_SHADOW_HZ = 1_500f
        const val REFL_HIGHPASS_HZ = 320f
        const val REFL_LOWPASS_HZ = 5_200f

        const val ITD_MS = 0.48f
        const val TAP1_MS = 7.3f
        const val TAP2_MS = 11.7f
        const val TAP3_MS = 17.9f
        const val TAP4_MS = 23.3f

        const val BASS_ANCHOR_GAIN = 1.12f
        const val BASS_SIDE_GAIN = 1.45f
        const val CENTER_BODY_GAIN = 0.94f
        const val AIR_MID_GAIN = 1.06f
        const val BODY_SIDE_WIDTH = 2.05f
        const val AIR_SIDE_WIDTH = 2.45f

        const val ITD_CROSSFEED_GAIN = 0.22f
        const val REFL_MIX_GAIN = 0.16f
        const val REFL_W1 = 0.42f
        const val REFL_W2 = 0.28f
        const val REFL_W3 = 0.18f
        const val REFL_W4 = 0.12f

        const val OUTPUT_GAIN = 0.82f
    }
}
