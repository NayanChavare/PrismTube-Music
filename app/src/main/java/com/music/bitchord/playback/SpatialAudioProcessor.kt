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
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Multi-band psychoacoustic Binaural / Atmos-style Spatializer running directly
 * inside ExoPlayer's Float32 DSP pipeline (where OEM audio effects cannot
 * intercept or dull it).
 *
 * Stages six complementary spatial cues modeled after studio Atmos headphone
 * rendering (or transaural wide-stage projection when [speakerMode] is active):
 *  1. **Sub-bass punch anchor (< 110 Hz)**: keeps kick drums and 808s tight,
 *     solid, and full-weight with low-end makeup so widening never thins bass.
 *  2. **3-band Mid/Side expansion + Pinna spectral elevation (~4.6 kHz)**:
 *     locks lead vocals up front at unity punch while widening mid instrumentation
 *     and sculpting upper pinna/air harmonics so synths, percussion, and halls
 *     lift upward above the ears.
 *  3. **3-stage asymmetric Schroeder All-Pass phase decorrelation (1.3–6.1 ms)**:
 *     uncorrelates spatial ambiance (> 180 Hz) between left and right ears via
 *     unit-magnitude all-pass dispersion so sounds detach completely from the
 *     earpieces without comb-filtering center vocals or bass.
 *  4. **Anatomical HRTF ITD + ILD crossfeed (~0.48 ms head diffraction @ 1.5 kHz)**:
 *     wraps opposite-channel acoustics around a modeled head width on
 *     headphones (automatically bypassed in [speakerMode] so physical speakers
 *     never lose stereo dipole separation).
 *  5. **Damped 4-tap early-reflection room matrix (7.3–23.3 ms)**: band-limited
 *     cross-polarized early reflections add tactile front-to-back depth and
 *     3D hall envelopment.
 *  6. **Calibrated makeup gain + look-ahead [PeakLimiter]**: matches bypassed LUFS
 *     loudness so engaging Spatial Audio immediately expands the room without
 *     any perceived volume drop or digital clipping.
 */
@UnstableApi
class SpatialAudioProcessor : BaseAudioProcessor() {

    @Volatile
    var enabled: Boolean = false

    @Volatile
    var speakerMode: Boolean = false

    val isConfigured: Boolean
        get() = delaySize > 0 && sampleRate > 0 && channelCount == 2

    private var sampleRate: Int = 0
    private var channelCount: Int = 0

    // Frequency-shaping coefficients
    private var bassCoef = 0f
    private var airCoef = 0f
    private var ildCoef = 0f
    private var reflLowCoef = 0f
    private var reflHighCoef = 0f
    private var decHpCoef = 0f

    // 2nd-order Pinna elevation peaking biquad coefficients (normalized by a0)
    private var pinnaB0 = 1f
    private var pinnaB1 = 0f
    private var pinnaB2 = 0f
    private var pinnaA1 = 0f
    private var pinnaA2 = 0f

    // Crossover & filter states
    private var bassLpMid = 0f
    private var bassLpSide = 0f
    private var airLpMid = 0f
    private var airLpSide = 0f
    private var decHpIn = 0f
    private var decHpOut = 0f
    private var pinnaZ1 = 0f
    private var pinnaZ2 = 0f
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
    private var delayMask = 0
    private var writeIndex = 0

    // 3-stage asymmetric Schroeder all-pass ring buffers (zero allocation during process)
    private var ap1L = FloatArray(0)
    private var ap2L = FloatArray(0)
    private var ap3L = FloatArray(0)
    private var ap1R = FloatArray(0)
    private var ap2R = FloatArray(0)
    private var ap3R = FloatArray(0)
    private var apIdx1L = 0
    private var apIdx2L = 0
    private var apIdx3L = 0
    private var apIdx1R = 0
    private var apIdx2R = 0
    private var apIdx3R = 0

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
            delayMask = 0
            writeIndex = 0
            clearAllPassBuffers(reallocateZero = true)
            resetFilterState()
            return
        }

        bassCoef = onePoleCoef(BASS_CROSSOVER_HZ, sampleRate)
        airCoef = onePoleCoef(AIR_SHELF_HZ, sampleRate)
        ildCoef = onePoleCoef(ILD_SHADOW_HZ, sampleRate)
        reflLowCoef = onePoleCoef(REFL_LOWPASS_HZ, sampleRate)
        reflHighCoef = exp(-2.0 * PI * REFL_HIGHPASS_HZ / sampleRate).toFloat()
        decHpCoef = exp(-2.0 * PI * DECORR_HIGHPASS_HZ / sampleRate).toFloat()
        configurePinnaBiquad(sampleRate)

        itdSamples = msToSamples(ITD_MS, sampleRate)
        tap1Samples = msToSamples(TAP1_MS, sampleRate)
        tap2Samples = msToSamples(TAP2_MS, sampleRate)
        tap3Samples = msToSamples(TAP3_MS, sampleRate)
        tap4Samples = msToSamples(TAP4_MS, sampleRate)

        val requiredSize = maxOf(itdSamples, tap1Samples, tap2Samples, tap3Samples, tap4Samples) + 2
        val powerOfTwoSize = Integer.highestOneBit((requiredSize - 1).coerceAtLeast(1)) shl 1
        if (delayLeft.size != powerOfTwoSize) {
            delayLeft = FloatArray(powerOfTwoSize)
            delayRight = FloatArray(powerOfTwoSize)
        }
        delaySize = powerOfTwoSize
        delayMask = powerOfTwoSize - 1

        ap1L = ensureAllPassBuffer(ap1L, msToSamples(AP1_L_MS, sampleRate))
        ap2L = ensureAllPassBuffer(ap2L, msToSamples(AP2_L_MS, sampleRate))
        ap3L = ensureAllPassBuffer(ap3L, msToSamples(AP3_L_MS, sampleRate))
        ap1R = ensureAllPassBuffer(ap1R, msToSamples(AP1_R_MS, sampleRate))
        ap2R = ensureAllPassBuffer(ap2R, msToSamples(AP2_R_MS, sampleRate))
        ap3R = ensureAllPassBuffer(ap3R, msToSamples(AP3_R_MS, sampleRate))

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
        val mask = delayMask
        val dL = delayLeft
        val dR = delayRight
        val onSpeakers = speakerMode

        val cBass = bassCoef
        val cAir = airCoef
        val cIld = ildCoef
        val cReflLp = reflLowCoef
        val cReflHp = reflHighCoef
        val cDecHp = decHpCoef

        val pB0 = pinnaB0
        val pB1 = pinnaB1
        val pB2 = pinnaB2
        val pA1 = pinnaA1
        val pA2 = pinnaA2

        var sBassMid = bassLpMid
        var sBassSide = bassLpSide
        var sAirMid = airLpMid
        var sAirSide = airLpSide
        var sDecHpIn = decHpIn
        var sDecHpOut = decHpOut
        var sPinnaZ1 = pinnaZ1
        var sPinnaZ2 = pinnaZ2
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

        val ap1LBuf = ap1L
        val ap2LBuf = ap2L
        val ap3LBuf = ap3L
        val ap1RBuf = ap1R
        val ap2RBuf = ap2R
        val ap3RBuf = ap3R
        var iAp1L = apIdx1L
        var iAp2L = apIdx2L
        var iAp3L = apIdx3L
        var iAp1R = apIdx1R
        var iAp2R = apIdx2R
        var iAp3R = apIdx3R

        val bodyWidth = if (onSpeakers) BODY_SIDE_WIDTH_SPEAKER else BODY_SIDE_WIDTH
        val airWidth = if (onSpeakers) AIR_SIDE_WIDTH_SPEAKER else AIR_SIDE_WIDTH
        val decGain = if (onSpeakers) ALLPASS_DECORR_GAIN_SPEAKER else ALLPASS_DECORR_GAIN
        val ap1LLen = ap1LBuf.size
        val ap2LLen = ap2LBuf.size
        val ap3LLen = ap3LBuf.size
        val ap1RLen = ap1RBuf.size
        val ap2RLen = ap2RBuf.size
        val ap3RLen = ap3RBuf.size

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

            // Pinna elevation sculpting (~4.6 kHz height cue) applied cleanly to the
            // spatial Side energy so overhead harmonics lift without harshing center vocals.
            val sideShaped = sBassSide * BASS_SIDE_GAIN + bodySide * bodyWidth + airSide * airWidth
            val pinnaSide = pB0 * sideShaped + sPinnaZ1
            sPinnaZ1 = pB1 * sideShaped - pA1 * pinnaSide + sPinnaZ2
            sPinnaZ2 = pB2 * sideShaped - pA2 * pinnaSide

            // Tight, punchy bass anchor + unity center presence + elevated 3D outer stage
            val shapedMid = sBassMid * BASS_ANCHOR_GAIN + bodyMid * CENTER_BODY_GAIN + airMid * AIR_MID_GAIN

            var spatialL = shapedMid + pinnaSide
            var spatialR = shapedMid - pinnaSide

            // 2. 3-stage asymmetric Schroeder All-Pass phase decorrelation (> 180 Hz)
            // Uncorrelates left/right ambiance across frequency so sounds float outside
            // the earpieces rather than snapping flat inside the head.
            val hpSide = cDecHp * (sDecHpOut + side - sDecHpIn)
            sDecHpIn = side
            sDecHpOut = hpSide

            var apOutL = ap1LBuf[iAp1L]
            var apNext = hpSide - ALLPASS_FEEDBACK * apOutL
            ap1LBuf[iAp1L] = apNext
            var stageL = apOutL + ALLPASS_FEEDBACK * apNext
            if (++iAp1L >= ap1LLen) iAp1L = 0

            apOutL = ap2LBuf[iAp2L]
            apNext = stageL - ALLPASS_FEEDBACK * apOutL
            ap2LBuf[iAp2L] = apNext
            stageL = apOutL + ALLPASS_FEEDBACK * apNext
            if (++iAp2L >= ap2LLen) iAp2L = 0

            apOutL = ap3LBuf[iAp3L]
            apNext = stageL - ALLPASS_FEEDBACK * apOutL
            ap3LBuf[iAp3L] = apNext
            stageL = apOutL + ALLPASS_FEEDBACK * apNext
            if (++iAp3L >= ap3LLen) iAp3L = 0

            var apOutR = ap1RBuf[iAp1R]
            apNext = -hpSide - ALLPASS_FEEDBACK * apOutR
            ap1RBuf[iAp1R] = apNext
            var stageR = apOutR + ALLPASS_FEEDBACK * apNext
            if (++iAp1R >= ap1RLen) iAp1R = 0

            apOutR = ap2RBuf[iAp2R]
            apNext = stageR - ALLPASS_FEEDBACK * apOutR
            ap2RBuf[iAp2R] = apNext
            stageR = apOutR + ALLPASS_FEEDBACK * apNext
            if (++iAp2R >= ap2RLen) iAp2R = 0

            apOutR = ap3RBuf[iAp3R]
            apNext = stageR - ALLPASS_FEEDBACK * apOutR
            ap3RBuf[iAp3R] = apNext
            stageR = apOutR + ALLPASS_FEEDBACK * apNext
            if (++iAp3R >= ap3RLen) iAp3R = 0

            spatialL += stageL * decGain
            spatialR += stageR * decGain

            // 3. Lateralized Anatomical HRTF ITD (~0.48ms) + 2-stage 850Hz head-shadow crossfeed
            // Active on headphones/BT/USB only; completely skipped on physical speakers to save CPU.
            if (!onSpeakers) {
                val itdIdx = (w - oItd) and mask
                val itdR = dR[itdIdx]
                val itdL = dL[itdIdx]
                val itdMidSuppress = (itdL + itdR) * 0.275f
                val latItdR = itdR - itdMidSuppress
                val latItdL = itdL - itdMidSuppress
                sIldL1 += cIld * (latItdR - sIldL1)
                sIldL2 += cIld * (sIldL1 - sIldL2)
                sIldR1 += cIld * (latItdL - sIldR1)
                sIldR2 += cIld * (sIldR1 - sIldR2)
                spatialL += sIldL2 * ITD_CROSSFEED_GAIN
                spatialR += sIldR2 * ITD_CROSSFEED_GAIN
            }

            // 4. Asymmetric 4-tap early room reflections (band-limited 320Hz - 5.6kHz)
            val t1Idx = (w - oT1) and mask
            val t2Idx = (w - oT2) and mask
            val t3Idx = (w - oT3) and mask
            val t4Idx = (w - oT4) and mask

            // Cross-polarized opposite/same ear reflection sums keep vocals out of mud
            val rawReflL = dR[t1Idx] * REFL_W1 - dL[t2Idx] * REFL_W2 + dR[t3Idx] * REFL_W3 - dL[t4Idx] * REFL_W4
            val rawReflR = dL[t1Idx] * REFL_W1 - dR[t2Idx] * REFL_W2 + dL[t3Idx] * REFL_W3 - dR[t4Idx] * REFL_W4

            // High-pass ~320Hz then Low-pass ~5.6kHz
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

            w = (w + 1) and mask
            idx += 2
        }

        writeIndex = w
        bassLpMid = sBassMid
        bassLpSide = sBassSide
        airLpMid = sAirMid
        airLpSide = sAirSide
        decHpIn = sDecHpIn
        decHpOut = sDecHpOut
        pinnaZ1 = sPinnaZ1
        pinnaZ2 = sPinnaZ2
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
        apIdx1L = iAp1L
        apIdx2L = iAp2L
        apIdx3L = iAp3L
        apIdx1R = iAp1R
        apIdx2R = iAp2R
        apIdx3R = iAp3R
    }

    private fun configurePinnaBiquad(sr: Int) {
        val omega = 2.0 * PI * PINNA_PEAK_HZ / sr
        val aGain = 10.0.pow(PINNA_PEAK_DB / 40.0)
        val alpha = sin(omega) / (2.0 * PINNA_PEAK_Q)
        val cosW = cos(omega)
        val b0 = 1.0 + alpha * aGain
        val b1 = -2.0 * cosW
        val b2 = 1.0 - alpha * aGain
        val a0 = 1.0 + alpha / aGain
        val a1 = -2.0 * cosW
        val a2 = 1.0 - alpha / aGain
        val invA0 = 1.0 / a0
        pinnaB0 = (b0 * invA0).toFloat()
        pinnaB1 = (b1 * invA0).toFloat()
        pinnaB2 = (b2 * invA0).toFloat()
        pinnaA1 = (a1 * invA0).toFloat()
        pinnaA2 = (a2 * invA0).toFloat()
    }

    private fun ensureAllPassBuffer(existing: FloatArray, size: Int): FloatArray =
        if (existing.size == size) existing else FloatArray(size)

    private fun clearAllPassBuffers(reallocateZero: Boolean) {
        if (reallocateZero) {
            ap1L = FloatArray(0)
            ap2L = FloatArray(0)
            ap3L = FloatArray(0)
            ap1R = FloatArray(0)
            ap2R = FloatArray(0)
            ap3R = FloatArray(0)
        } else {
            ap1L.fill(0f)
            ap2L.fill(0f)
            ap3L.fill(0f)
            ap1R.fill(0f)
            ap2R.fill(0f)
            ap3R.fill(0f)
        }
        apIdx1L = 0
        apIdx2L = 0
        apIdx3L = 0
        apIdx1R = 0
        apIdx2R = 0
        apIdx3R = 0
    }

    private fun onePoleCoef(cutoffHz: Float, sr: Int): Float =
        (1.0 - exp(-2.0 * PI * cutoffHz / sr)).toFloat()

    private fun msToSamples(ms: Float, sr: Int): Int =
        (sr * ms / 1000f).roundToInt().coerceAtLeast(1)

    private fun resetFilterState() {
        bassLpMid = 0f
        bassLpSide = 0f
        airLpMid = 0f
        airLpSide = 0f
        decHpIn = 0f
        decHpOut = 0f
        pinnaZ1 = 0f
        pinnaZ2 = 0f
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
        clearAllPassBuffers(reallocateZero = false)
        resetFilterState()
        limiter.reset()
    }

    override fun onReset() {
        delayLeft = FloatArray(0)
        delayRight = FloatArray(0)
        delaySize = 0
        delayMask = 0
        writeIndex = 0
        channelCount = 0
        sampleRate = 0
        clearAllPassBuffers(reallocateZero = true)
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
        const val ILD_SHADOW_HZ = 850f
        const val REFL_HIGHPASS_HZ = 320f
        const val REFL_LOWPASS_HZ = 5_600f
        const val DECORR_HIGHPASS_HZ = 180f

        const val PINNA_PEAK_HZ = 4_600.0
        const val PINNA_PEAK_DB = 2.8
        const val PINNA_PEAK_Q = 1.15

        const val ITD_MS = 0.48f
        const val TAP1_MS = 7.3f
        const val TAP2_MS = 11.7f
        const val TAP3_MS = 17.9f
        const val TAP4_MS = 23.3f

        // Asymmetric prime-millisecond Schroeder all-pass stage lengths
        const val AP1_L_MS = 1.31f
        const val AP2_L_MS = 2.83f
        const val AP3_L_MS = 5.21f
        const val AP1_R_MS = 1.67f
        const val AP2_R_MS = 3.47f
        const val AP3_R_MS = 6.07f
        const val ALLPASS_FEEDBACK = 0.46f
        const val ALLPASS_DECORR_GAIN = 0.36f
        const val ALLPASS_DECORR_GAIN_SPEAKER = 0.24f

        const val BASS_ANCHOR_GAIN = 1.18f
        const val BASS_SIDE_GAIN = 1.50f
        const val CENTER_BODY_GAIN = 1.03f
        const val AIR_MID_GAIN = 1.10f
        const val BODY_SIDE_WIDTH = 2.15f
        const val AIR_SIDE_WIDTH = 2.60f
        const val BODY_SIDE_WIDTH_SPEAKER = 2.30f
        const val AIR_SIDE_WIDTH_SPEAKER = 2.65f

        const val ITD_CROSSFEED_GAIN = 0.24f
        const val REFL_MIX_GAIN = 0.20f
        const val REFL_W1 = 0.42f
        const val REFL_W2 = 0.28f
        const val REFL_W3 = 0.18f
        const val REFL_W4 = 0.12f

        // Unity subjective loudness makeup so toggling Spatial expands the stage without dropping volume
        const val OUTPUT_GAIN = 0.93f
    }
}
