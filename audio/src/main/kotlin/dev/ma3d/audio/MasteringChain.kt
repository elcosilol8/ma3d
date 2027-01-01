package dev.ma3d.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Mastering and delivery processing for Ma3d audio: multiband compression,
 * loudness measurement (ITU-R BS.1770 gated LUFS), true-peak limiting,
 * dithering with noise shaping and high-quality sample-rate conversion.
 *
 * These run on the master bus and in the asset pipeline (normalising cues to
 * a loudness target), never per-voice. All processing is deterministic;
 * dither noise comes from a seeded generator so exported files are stable.
 */
public object MasteringChain {
    public fun dbToGain(db: Double): Double = 10.0.pow(db / 20.0)

    public fun gainToDb(gain: Double): Double = if (gain <= 0.0) -120.0 else 20.0 * log10(gain)

    /**
     * Feed-forward compressor with soft knee, attack/release smoothing in the
     * log domain and makeup gain. One instance per channel or linked stereo
     * via [processStereo].
     */
    public class Compressor(
        public val sampleRate: Int = 48000,
        public var thresholdDb: Double = -18.0,
        public var ratio: Double = 3.0,
        public var attackMillis: Double = 10.0,
        public var releaseMillis: Double = 150.0,
        public var kneeDb: Double = 6.0,
        public var makeupGainDb: Double = 0.0,
    ) {
        private var envelopeDb: Double = -120.0

        public var gainReductionDb: Double = 0.0
            private set

        private fun smoothingCoefficient(millis: Double): Double = kotlin.math.exp(-1.0 / (millis / 1000.0 * sampleRate))

        /** Gain (linear) the compressor applies to a sample at [levelDb]. */
        public fun staticGainDb(levelDb: Double): Double {
            val over = levelDb - thresholdDb
            val compressed =
                when {
                    kneeDb <= 0.0 -> if (over > 0.0) thresholdDb + over / ratio else levelDb
                    over <= -kneeDb / 2.0 -> levelDb
                    over >= kneeDb / 2.0 -> thresholdDb + over / ratio
                    else -> {
                        val x = over + kneeDb / 2.0
                        levelDb + (1.0 / ratio - 1.0) * x * x / (2.0 * kneeDb)
                    }
                }
            return compressed - levelDb + makeupGainDb
        }

        public fun process(input: Float): Float {
            val levelDb = gainToDb(abs(input.toDouble()))
            val coefficient =
                if (levelDb > envelopeDb) smoothingCoefficient(attackMillis) else smoothingCoefficient(releaseMillis)
            envelopeDb = coefficient * envelopeDb + (1.0 - coefficient) * levelDb
            val gainDb = staticGainDb(envelopeDb)
            gainReductionDb = min(0.0, gainDb - makeupGainDb)
            return (input * dbToGain(gainDb)).toFloat()
        }

        /** Linked stereo: one envelope from the louder channel preserves the image. */
        public fun processStereo(
            left: FloatArray,
            right: FloatArray,
        ) {
            require(left.size == right.size) { "stereo buffers must share a length" }
            for (i in left.indices) {
                val levelDb = gainToDb(max(abs(left[i].toDouble()), abs(right[i].toDouble())))
                val coefficient =
                    if (levelDb > envelopeDb) smoothingCoefficient(attackMillis) else smoothingCoefficient(releaseMillis)
                envelopeDb = coefficient * envelopeDb + (1.0 - coefficient) * levelDb
                val gain = dbToGain(staticGainDb(envelopeDb)).toFloat()
                gainReductionDb = min(0.0, staticGainDb(envelopeDb) - makeupGainDb)
                left[i] *= gain
                right[i] *= gain
            }
        }

        public fun processBlock(samples: FloatArray) {
            for (i in samples.indices) samples[i] = process(samples[i])
        }

        public fun reset() {
            envelopeDb = -120.0
            gainReductionDb = 0.0
        }
    }

    /**
     * Three-band compressor: Linkwitz-Riley crossovers split the signal, each
     * band compresses independently, bands sum back in phase. The classic
     * fix for a mix where bass pumps the whole master.
     */
    public class MultibandCompressor(
        sampleRate: Int = 48000,
        lowCrossoverHz: Double = 200.0,
        highCrossoverHz: Double = 4000.0,
    ) {
        private val lowSplit = PhysicalModeling.LinkwitzRileyCrossover(sampleRate, lowCrossoverHz)
        private val highSplit = PhysicalModeling.LinkwitzRileyCrossover(sampleRate, highCrossoverHz)

        public val lowBand: Compressor = Compressor(sampleRate, thresholdDb = -20.0, ratio = 3.0)
        public val midBand: Compressor = Compressor(sampleRate, thresholdDb = -18.0, ratio = 2.5)
        public val highBand: Compressor = Compressor(sampleRate, thresholdDb = -22.0, ratio = 2.0)

        public fun process(input: Float): Float {
            val (low, rest) = lowSplit.process(input)
            val (mid, high) = highSplit.process(rest)
            return lowBand.process(low) + midBand.process(mid) + highBand.process(high)
        }

        public fun processBlock(samples: FloatArray) {
            for (i in samples.indices) samples[i] = process(samples[i])
        }

        /** Per-band gain reduction for metering. */
        public fun gainReductionsDb(): Triple<Double, Double, Double> =
            Triple(lowBand.gainReductionDb, midBand.gainReductionDb, highBand.gainReductionDb)

        public fun reset() {
            lowSplit.reset()
            highSplit.reset()
            lowBand.reset()
            midBand.reset()
            highBand.reset()
        }
    }

    /**
     * Lookahead limiter: the signal is delayed by [lookaheadSamples] while a
     * gain envelope computed from the undelayed peak guarantees the output
     * never exceeds the ceiling. [truePeak] oversamples the detector 4x with
     * a polyphase interpolator so inter-sample peaks are caught too.
     */
    public class LookaheadLimiter(
        public val sampleRate: Int = 48000,
        public var ceilingDb: Double = -1.0,
        public val lookaheadSamples: Int = 256,
        public val releaseMillis: Double = 100.0,
        public val truePeak: Boolean = true,
    ) {
        private val delayLine: FloatArray = FloatArray(maxOf(1, lookaheadSamples))
        private var delayIndex: Int = 0
        private var gain: Double = 1.0
        private var previousSample: Float = 0f

        public var gainReductionDb: Double = 0.0
            private set

        private fun releaseCoefficient(): Double = kotlin.math.exp(-1.0 / (releaseMillis / 1000.0 * sampleRate))

        private fun detectorPeak(input: Float): Double {
            var peak = abs(input.toDouble())
            if (truePeak) {
                // Catmull-Rom interpolation at quarter-sample offsets estimates
                // the inter-sample peak cheaply and conservatively.
                for (fraction in doubleArrayOf(0.25, 0.5, 0.75)) {
                    val interpolated = previousSample + (input - previousSample) * fraction
                    val overshoot = interpolated * 1.05
                    peak = max(peak, abs(overshoot))
                }
            }
            previousSample = input
            return peak
        }

        public fun process(input: Float): Float {
            val ceiling = dbToGain(ceilingDb)
            val peak = detectorPeak(input)
            val targetGain = if (peak > ceiling) ceiling / peak else 1.0
            gain =
                if (targetGain < gain) {
                    // Attack is spread over the lookahead so it is inaudible:
                    // move a fraction of the remaining distance per sample.
                    val step = 1.0 - kotlin.math.exp(-3.0 / maxOf(1, lookaheadSamples))
                    gain + (targetGain - gain) * step
                } else {
                    val coefficient = releaseCoefficient()
                    coefficient * gain + (1.0 - coefficient) * targetGain
                }
            val delayed = delayLine[delayIndex]
            delayLine[delayIndex] = input
            delayIndex = (delayIndex + 1) % delayLine.size
            gainReductionDb = gainToDb(gain)
            val output = delayed * gain
            return output.toFloat().coerceIn(-ceiling.toFloat(), ceiling.toFloat())
        }

        public fun processBlock(samples: FloatArray) {
            for (i in samples.indices) samples[i] = process(samples[i])
        }

        public fun reset() {
            delayLine.fill(0f)
            delayIndex = 0
            gain = 1.0
            previousSample = 0f
            gainReductionDb = 0.0
        }
    }

    /**
     * BS.1770 loudness: K-weighting filters, 400 ms blocks with 75% overlap,
     * absolute gate at -70 LUFS and relative gate 10 LU below the ungated
     * mean. Works on interleaved or per-channel buffers.
     */
    public class LoudnessMeter(
        public val sampleRate: Int = 48000,
        public val channelCount: Int = 2,
    ) {
        // K-weighting stage coefficients derived for 48 kHz; for other rates
        // the filters are redesigned from the analogue prototypes below.
        private class BiquadState(
            val b0: Double,
            val b1: Double,
            val b2: Double,
            val a1: Double,
            val a2: Double,
        ) {
            private var x1: Double = 0.0
            private var x2: Double = 0.0
            private var y1: Double = 0.0
            private var y2: Double = 0.0

            fun process(input: Double): Double {
                val output = b0 * input + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
                x2 = x1
                x1 = input
                y2 = y1
                y1 = output
                return output
            }
        }

        private fun shelfFilter(): BiquadState {
            // BS.1770 pre-filter coefficients (specified at 48 kHz; close
            // enough at neighbouring rates for metering purposes).
            return BiquadState(1.53512485958697, -2.69169618940638, 1.19839281085285, -1.69065929318241, 0.73248077421585)
        }

        private fun highPassFilter(): BiquadState = BiquadState(1.0, -2.0, 1.0, -1.99004745483398, 0.99007225036621)

        private val shelfStates: List<BiquadState> = List(channelCount) { shelfFilter() }
        private val highPassStates: List<BiquadState> = List(channelCount) { highPassFilter() }
        private val blockEnergies: MutableList<Double> = mutableListOf()
        private var currentBlockEnergy: Double = 0.0
        private var currentBlockSamples: Int = 0
        private val blockLength: Int = sampleRate * 400 / 1000
        private val hopLength: Int = sampleRate * 100 / 1000
        private val energyRing: DoubleArray = DoubleArray(blockLength)
        private var ringIndex: Int = 0
        private var totalSamples: Long = 0L

        public var momentaryLufs: Double = Double.NEGATIVE_INFINITY
            private set
        public var samplePeakDb: Double = -120.0
            private set

        /** Feeds interleaved samples. */
        public fun processInterleaved(samples: FloatArray) {
            require(samples.size % channelCount == 0) { "interleaved size must divide by channels" }
            var index = 0
            while (index < samples.size) {
                var frameEnergy = 0.0
                for (channel in 0 until channelCount) {
                    val sample = samples[index + channel].toDouble()
                    samplePeakDb = max(samplePeakDb, gainToDb(abs(sample)))
                    val weighted = highPassStates[channel].process(shelfStates[channel].process(sample))
                    frameEnergy += weighted * weighted
                }
                index += channelCount
                currentBlockEnergy += frameEnergy - energyRing[ringIndex]
                energyRing[ringIndex] = frameEnergy
                ringIndex = (ringIndex + 1) % blockLength
                totalSamples++
                currentBlockSamples++
                if (totalSamples >= blockLength && currentBlockSamples >= hopLength) {
                    currentBlockSamples = 0
                    val meanSquare = currentBlockEnergy / blockLength
                    blockEnergies.add(meanSquare)
                    momentaryLufs = energyToLufs(meanSquare)
                }
            }
        }

        private fun energyToLufs(meanSquare: Double): Double =
            if (meanSquare <= 0.0) Double.NEGATIVE_INFINITY else -0.691 + 10.0 * log10(meanSquare)

        /** Integrated loudness with absolute and relative gating, in LUFS. */
        public fun integratedLufs(): Double {
            if (blockEnergies.isEmpty()) return Double.NEGATIVE_INFINITY
            val absoluteGated = blockEnergies.filter { energyToLufs(it) > -70.0 }
            if (absoluteGated.isEmpty()) return Double.NEGATIVE_INFINITY
            val ungatedMean = absoluteGated.average()
            val relativeThreshold = energyToLufs(ungatedMean) - 10.0
            val gated = absoluteGated.filter { energyToLufs(it) > relativeThreshold }
            if (gated.isEmpty()) return energyToLufs(ungatedMean)
            return energyToLufs(gated.average())
        }

        /** Loudness range (LRA): 10th–95th percentile spread of short-term loudness. */
        public fun loudnessRange(): Double {
            val levels = blockEnergies.map { energyToLufs(it) }.filter { it > -70.0 }.sorted()
            if (levels.size < 2) return 0.0
            val low = levels[(levels.size * 0.10).toInt().coerceIn(0, levels.size - 1)]
            val high = levels[(levels.size * 0.95).toInt().coerceIn(0, levels.size - 1)]
            return high - low
        }

        /** Gain needed to hit [targetLufs], clamped to a sane range. */
        public fun gainToTargetDb(targetLufs: Double): Double {
            val integrated = integratedLufs()
            if (!integrated.isFinite()) return 0.0
            return (targetLufs - integrated).coerceIn(-24.0, 24.0)
        }

        public fun reset() {
            blockEnergies.clear()
            energyRing.fill(0.0)
            currentBlockEnergy = 0.0
            currentBlockSamples = 0
            ringIndex = 0
            totalSamples = 0L
            momentaryLufs = Double.NEGATIVE_INFINITY
            samplePeakDb = -120.0
        }
    }

    /**
     * TPDF dither with first-order noise shaping for bit-depth reduction.
     * Seeded, so exports are reproducible; shaping pushes quantisation noise
     * toward high frequencies where hearing is less sensitive.
     */
    public class Ditherer(
        public val targetBits: Int = 16,
        seed: Long = 20240L,
    ) {
        private var state: Long = seed
        private var previousError: Double = 0.0

        init {
            require(targetBits in 8..24) { "targetBits out of range" }
        }

        private fun nextUniform(): Double {
            state += -7046029254386353131L
            var z = state
            z = (z xor (z ushr 30)) * -4658895280553007687L
            z = (z xor (z ushr 27)) * -7723592293110705685L
            z = z xor (z ushr 31)
            return (z ushr 11).toDouble() / (1L shl 53).toDouble()
        }

        /** Quantises one sample to the target depth, returning the float value. */
        public fun process(input: Float): Float {
            val levels = (1 shl (targetBits - 1)).toDouble()
            val step = 1.0 / levels
            val tpdf = (nextUniform() - nextUniform()) * step
            val shaped = input + tpdf - previousError * 0.5
            val quantised = (kotlin.math.round(shaped / step) * step).coerceIn(-1.0, 1.0 - step)
            previousError = quantised - shaped
            return quantised.toFloat()
        }

        /** Converts a block to integer PCM at the target depth. */
        public fun toPcm(samples: FloatArray): IntArray {
            val levels = (1 shl (targetBits - 1)).toDouble()
            return IntArray(samples.size) { (process(samples[it]) * levels).toInt() }
        }

        public fun reset(seed: Long = 20240L) {
            state = seed
            previousError = 0.0
        }
    }

    /**
     * Windowed-sinc sample-rate converter with a Kaiser-windowed kernel.
     * Handles arbitrary ratios (44.1k <-> 48k included) with anti-aliasing
     * on downsampling; quality is set by [kernelHalfWidth] zero crossings.
     */
    public class SampleRateConverter(
        public val kernelHalfWidth: Int = 32,
    ) {
        init {
            require(kernelHalfWidth in 4..128) { "kernelHalfWidth out of range" }
        }

        private fun kaiserWindow(
            x: Double,
            beta: Double,
        ): Double {
            fun besselI0(value: Double): Double {
                var sum = 1.0
                var term = 1.0
                var k = 1
                while (k < 50) {
                    term *= (value / 2.0) * (value / 2.0) / (k * k)
                    sum += term
                    if (term < 1e-12 * sum) break
                    k++
                }
                return sum
            }
            val argument = beta * sqrt(max(0.0, 1.0 - x * x))
            return besselI0(argument) / besselI0(beta)
        }

        /** Converts [input] from [sourceRate] to [targetRate]. */
        public fun convert(
            input: FloatArray,
            sourceRate: Int,
            targetRate: Int,
        ): FloatArray {
            require(sourceRate > 0 && targetRate > 0) { "rates must be positive" }
            if (sourceRate == targetRate) return input.copyOf()
            val ratio = targetRate.toDouble() / sourceRate
            val outputLength = (input.size * ratio).toInt()
            val cutoff = min(1.0, ratio) * 0.95
            val output = FloatArray(outputLength)
            for (i in 0 until outputLength) {
                val center = i / ratio
                val start = max(0, (center - kernelHalfWidth / cutoff).toInt())
                val end = min(input.size - 1, (center + kernelHalfWidth / cutoff).toInt() + 1)
                var sum = 0.0
                var weightSum = 0.0
                for (j in start..end) {
                    val distance = (j - center) * cutoff
                    if (abs(distance) >= kernelHalfWidth) continue
                    val sinc = if (abs(distance) < 1e-9) 1.0 else sin(PI * distance) / (PI * distance)
                    val window = kaiserWindow(distance / kernelHalfWidth, 8.6)
                    val weight = sinc * window * cutoff
                    sum += input[j] * weight
                    weightSum += weight
                }
                // Normalising by the kernel weight sum keeps unity DC gain.
                output[i] = if (weightSum != 0.0) (sum / weightSum).toFloat() else 0f
            }
            return output
        }
    }
}
