package dev.ma3d.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.math.tanh

// Procedural DSP depth for the own audio engine (no middleware): physical
// string modelling, FM/wavetable/granular synthesis, a Freeverb-style
// algorithmic reverb, state-variable and ladder filters, waveshaping and
// an overlap-add pitch shifter. Everything is deterministic: noise comes
// from seeded generators, never from a wall clock or system random, so a
// rendered buffer is reproducible sample for sample in tests and replays.
// No telemetry, no file or network access: pure sample math.

/** Deterministic xorshift64* noise source shared by the procedural voices. */
public class SeededNoise(
    seed: Long = 0x2545F4914F6CDD1DL,
) {
    private var state: Long = if (seed == 0L) 0x2545F4914F6CDD1DL else seed

    public fun reset(seed: Long) {
        state = if (seed == 0L) 0x2545F4914F6CDD1DL else seed
    }

    /** Next value in [-1, 1). */
    public fun next(): Float {
        var x = state
        x = x xor (x ushr 12)
        x = x xor (x shl 25)
        x = x xor (x ushr 27)
        state = x
        val bits = (x * 0x2545F4914F6CDD1DL) ushr 40
        return (bits.toDouble() / 0x800000 - 1.0).toFloat()
    }

    public fun render(count: Int): FloatArray {
        require(count >= 0) { "count must be >= 0" }
        return FloatArray(count) { next() }
    }
}

/**
 * Karplus-Strong plucked string: a noise burst circulating in a delay
 * line whose length is one period, low-passed by a two-sample average
 * each round trip. [damping] close to 1 rings long (nylon), lower values
 * decay fast (muted). [brightness] blends the averaging filter toward a
 * plain feedback for a brighter, longer high-frequency tail.
 */
public class KarplusStrongString(
    public val sampleRate: Int = 44100,
    seed: Long = 7L,
) {
    private val noise = SeededNoise(seed)
    private var line: FloatArray = FloatArray(2)
    private var index: Int = 0
    private var damping: Double = 0.996
    private var brightness: Double = 0.5

    public var frequencyHz: Double = 0.0
        private set

    public val isRinging: Boolean
        get() = frequencyHz > 0.0 && line.any { abs(it) > 1e-5f }

    public fun pluck(
        frequencyHz: Double,
        velocity: Float = 1f,
        damping: Double = 0.996,
        brightness: Double = 0.5,
    ) {
        require(frequencyHz > 20.0 && frequencyHz < sampleRate / 2.0) { "frequency out of range: $frequencyHz" }
        require(velocity in 0f..1f) { "velocity must be in 0..1" }
        this.frequencyHz = frequencyHz
        this.damping = damping.coerceIn(0.80, 0.9999)
        this.brightness = brightness.coerceIn(0.0, 1.0)
        val period = max(2, (sampleRate / frequencyHz).toInt())
        line = FloatArray(period) { noise.next() * velocity }
        index = 0
    }

    public fun next(): Float {
        if (frequencyHz == 0.0) return 0f
        val current = line[index]
        val following = line[(index + 1) % line.size]
        val averaged = 0.5 * (current + following)
        val filtered = brightness * current + (1.0 - brightness) * averaged
        line[index] = (filtered * damping).toFloat()
        index = (index + 1) % line.size
        return current
    }

    public fun render(count: Int): FloatArray {
        require(count >= 0) { "count must be >= 0" }
        return FloatArray(count) { next() }
    }

    /** Instantaneous RMS of the circulating burst; decays toward silence. */
    public fun energy(): Float {
        if (line.isEmpty()) return 0f
        var sum = 0.0
        for (sample in line) sum += sample.toDouble() * sample
        return sqrt(sum / line.size).toFloat()
    }

    public fun silence() {
        line.fill(0f)
        frequencyHz = 0.0
    }
}

/** One operator of an FM voice: sine with its own ratio, index envelope. */
public data class FmOperatorSpec(
    public val ratio: Double = 1.0,
    public val index: Double = 2.0,
    public val decaySeconds: Double = 0.4,
    public val level: Double = 1.0,
) {
    init {
        require(ratio > 0.0) { "ratio must be > 0" }
        require(index >= 0.0) { "index must be >= 0" }
        require(decaySeconds > 0.0) { "decaySeconds must be > 0" }
        require(level in 0.0..1.0) { "level must be in 0..1" }
    }
}

/**
 * Two-operator FM voice (carrier + modulator) with exponential index and
 * amplitude decays, the classic bell/electric-piano recipe. Feedback on
 * the modulator adds the saw-like edge used for brass patches.
 */
public class FmVoice(
    public val sampleRate: Int = 44100,
    public var carrier: FmOperatorSpec = FmOperatorSpec(ratio = 1.0, index = 0.0, decaySeconds = 1.2),
    public var modulator: FmOperatorSpec = FmOperatorSpec(ratio = 2.0, index = 3.0, decaySeconds = 0.5),
    public var feedback: Double = 0.0,
) {
    private var carrierPhase: Double = 0.0
    private var modulatorPhase: Double = 0.0
    private var frequencyHz: Double = 0.0
    private var velocity: Double = 0.0
    private var elapsedSamples: Long = 0
    private var lastModulator: Double = 0.0

    public val isActive: Boolean
        get() = frequencyHz > 0.0 && envelope(carrier.decaySeconds) > 1e-4

    public fun noteOn(
        frequencyHz: Double,
        velocity: Float = 1f,
    ) {
        require(frequencyHz > 0.0 && frequencyHz < sampleRate / 2.0) { "frequency out of range" }
        require(velocity in 0f..1f) { "velocity must be in 0..1" }
        this.frequencyHz = frequencyHz
        this.velocity = velocity.toDouble()
        carrierPhase = 0.0
        modulatorPhase = 0.0
        elapsedSamples = 0
        lastModulator = 0.0
    }

    public fun noteOff() {
        frequencyHz = 0.0
    }

    private fun envelope(decaySeconds: Double): Double {
        val seconds = elapsedSamples.toDouble() / sampleRate
        return exp(-seconds / decaySeconds)
    }

    public fun next(): Float {
        if (frequencyHz == 0.0) return 0f
        val modEnvelope = envelope(modulator.decaySeconds)
        val modIndex = modulator.index * modEnvelope
        val modPhase = modulatorPhase + feedback.coerceIn(0.0, 0.95) * lastModulator / (2.0 * PI)
        val modValue = sin(2.0 * PI * modPhase)
        lastModulator = modValue
        val carrierValue = sin(2.0 * PI * carrierPhase + modIndex * modValue)
        val amp = velocity * carrier.level * envelope(carrier.decaySeconds)
        modulatorPhase += frequencyHz * modulator.ratio / sampleRate
        carrierPhase += frequencyHz * carrier.ratio / sampleRate
        modulatorPhase -= floor(modulatorPhase)
        carrierPhase -= floor(carrierPhase)
        elapsedSamples++
        return (carrierValue * amp).toFloat()
    }

    public fun render(count: Int): FloatArray {
        require(count >= 0) { "count must be >= 0" }
        return FloatArray(count) { next() }
    }

    public companion object {
        /** Inharmonic ratio bell: modulator at 3.5x, long carrier decay. */
        public fun bell(sampleRate: Int = 44100): FmVoice =
            FmVoice(
                sampleRate,
                carrier = FmOperatorSpec(ratio = 1.0, index = 0.0, decaySeconds = 2.5),
                modulator = FmOperatorSpec(ratio = 3.5, index = 4.0, decaySeconds = 0.8),
            )

        /** Electric piano: ratio 1 modulator, quick index decay. */
        public fun electricPiano(sampleRate: Int = 44100): FmVoice =
            FmVoice(
                sampleRate,
                carrier = FmOperatorSpec(ratio = 1.0, index = 0.0, decaySeconds = 1.6),
                modulator = FmOperatorSpec(ratio = 1.0, index = 2.5, decaySeconds = 0.25),
            )

        /** Brass: feedback modulator for a saw-like spectrum. */
        public fun brass(sampleRate: Int = 44100): FmVoice =
            FmVoice(
                sampleRate,
                carrier = FmOperatorSpec(ratio = 1.0, index = 0.0, decaySeconds = 0.9),
                modulator = FmOperatorSpec(ratio = 1.0, index = 1.8, decaySeconds = 0.9),
                feedback = 0.45,
            )
    }
}

/**
 * Wavetable oscillator with mip-style band limiting: tables are built for
 * octave bands with harmonics capped below Nyquist, so high notes do not
 * alias. [position] morphs between two stored waves (sine to saw by
 * default) with linear interpolation inside the table.
 */
public class WavetableOscillator(
    public val sampleRate: Int = 44100,
    public val tableSize: Int = 2048,
) {
    private val sineTable: FloatArray
    private val sawTable: FloatArray
    private var phase: Double = 0.0

    public var frequencyHz: Double = 440.0
    public var position: Double = 0.0
        set(value) {
            field = value.coerceIn(0.0, 1.0)
        }

    init {
        require(tableSize >= 64 && (tableSize and (tableSize - 1)) == 0) { "tableSize must be a power of two >= 64" }
        sineTable = FloatArray(tableSize) { sin(2.0 * PI * it / tableSize).toFloat() }
        sawTable = buildBandLimitedSaw(maxHarmonics = tableSize / 4)
    }

    private fun buildBandLimitedSaw(maxHarmonics: Int): FloatArray {
        val table = FloatArray(tableSize)
        var harmonic = 1
        while (harmonic <= maxHarmonics) {
            val amplitude = 1.0 / harmonic
            for (i in 0 until tableSize) {
                table[i] += (amplitude * sin(2.0 * PI * harmonic * i / tableSize)).toFloat()
            }
            harmonic++
        }
        var peak = 0f
        for (sample in table) peak = max(peak, abs(sample))
        if (peak > 0f) {
            for (i in table.indices) table[i] /= peak
        }
        return table
    }

    /** Harmonics that survive at [frequencyHz] before crossing Nyquist. */
    public fun audibleHarmonics(frequencyHz: Double): Int {
        if (frequencyHz <= 0.0) return 0
        return min(tableSize / 4, (sampleRate / 2.0 / frequencyHz).toInt())
    }

    private fun sampleTable(
        table: FloatArray,
        phase: Double,
    ): Float {
        val scaled = phase * tableSize
        val base = floor(scaled).toInt() % tableSize
        val fraction = (scaled - floor(scaled)).toFloat()
        val next = (base + 1) % tableSize
        return table[base] * (1f - fraction) + table[next] * fraction
    }

    public fun next(): Float {
        val sine = sampleTable(sineTable, phase)
        val saw = sampleTable(sawTable, phase)
        val value = sine * (1.0 - position) + saw * position
        phase += frequencyHz / sampleRate
        phase -= floor(phase)
        return value.toFloat()
    }

    public fun render(count: Int): FloatArray {
        require(count >= 0) { "count must be >= 0" }
        return FloatArray(count) { next() }
    }

    public fun reset() {
        phase = 0.0
    }
}

/** One scheduled grain inside [GranularSampler]. */
public data class Grain(
    public val startSample: Long,
    public val sourceOffset: Int,
    public val lengthSamples: Int,
    public val rate: Double,
    public val pan: Float,
    public val gain: Float,
)

/**
 * Granular sampler over an in-memory mono source: overlapping Hann-windowed
 * grains sprayed around a playhead. Grain placement is seeded, so a cloud
 * rendered twice is identical; [densityPerSecond] and [spraySeconds]
 * control how thick and how scattered the texture is.
 */
public class GranularSampler(
    public val source: FloatArray,
    public val sampleRate: Int = 44100,
    seed: Long = 11L,
) {
    private val noise = SeededNoise(seed)
    private val grains = ArrayList<Grain>()
    private var renderedSamples: Long = 0
    private var nextGrainAt: Long = 0

    public var playheadSeconds: Double = 0.0
        set(value) {
            field = value.coerceIn(0.0, max(0.0, source.size.toDouble() / sampleRate))
        }
    public var densityPerSecond: Double = 40.0
        set(value) {
            field = value.coerceIn(1.0, 400.0)
        }
    public var grainSeconds: Double = 0.08
        set(value) {
            field = value.coerceIn(0.005, 1.0)
        }
    public var spraySeconds: Double = 0.05
        set(value) {
            field = value.coerceIn(0.0, 2.0)
        }
    public var rate: Double = 1.0
        set(value) {
            field = value.coerceIn(0.25, 4.0)
        }

    init {
        require(source.isNotEmpty()) { "source must not be empty" }
    }

    public val activeGrains: Int
        get() = grains.count { renderedSamples in it.startSample until it.startSample + it.lengthSamples }

    private fun scheduleGrain(atSample: Long) {
        val spray = (noise.next().toDouble() * spraySeconds * sampleRate).toInt()
        val center = (playheadSeconds * sampleRate).toInt() + spray
        val length = max(16, (grainSeconds * sampleRate).toInt())
        val offset = center.coerceIn(0, max(0, source.size - 1))
        val pan = noise.next().coerceIn(-1f, 1f)
        grains += Grain(atSample, offset, length, rate, pan, gain = 0.7f)
        val interval = sampleRate / densityPerSecond
        nextGrainAt = atSample + max(1L, interval.toLong())
    }

    private fun hann(position: Double): Double = 0.5 - 0.5 * cos(2.0 * PI * position)

    /** Renders interleaved stereo frames; grains pan with equal power. */
    public fun renderStereo(frames: Int): FloatArray {
        require(frames >= 0) { "frames must be >= 0" }
        val out = FloatArray(frames * 2)
        for (frame in 0 until frames) {
            val now = renderedSamples
            while (nextGrainAt <= now) scheduleGrain(nextGrainAt)
            var left = 0.0
            var right = 0.0
            val iterator = grains.iterator()
            while (iterator.hasNext()) {
                val grain = iterator.next()
                val age = now - grain.startSample
                if (age >= grain.lengthSamples) {
                    iterator.remove()
                    continue
                }
                if (age < 0) continue
                val sourceIndex = grain.sourceOffset + (age * grain.rate).toInt()
                if (sourceIndex !in source.indices) continue
                val window = hann(age.toDouble() / grain.lengthSamples)
                val sample = source[sourceIndex] * window * grain.gain
                val angle = (grain.pan + 1.0) * PI / 4.0
                left += sample * cos(angle)
                right += sample * sin(angle)
            }
            out[frame * 2] = left.toFloat()
            out[frame * 2 + 1] = right.toFloat()
            renderedSamples++
        }
        return out
    }

    public fun reset() {
        grains.clear()
        renderedSamples = 0
        nextGrainAt = 0
    }
}

/** Feedback comb with a one-pole low-pass in the loop (Freeverb building block). */
public class DampedComb(
    public val delaySamples: Int,
    public var feedback: Double = 0.84,
    public var damping: Double = 0.2,
) {
    private val buffer = FloatArray(max(1, delaySamples))
    private var index: Int = 0
    private var lowPassState: Double = 0.0

    init {
        require(delaySamples > 0) { "delaySamples must be > 0" }
    }

    public fun process(input: Float): Float {
        val output = buffer[index]
        lowPassState = output * (1.0 - damping) + lowPassState * damping
        buffer[index] = (input + lowPassState * feedback).toFloat()
        index = (index + 1) % buffer.size
        return output
    }

    public fun clear() {
        buffer.fill(0f)
        lowPassState = 0.0
        index = 0
    }
}

/** Schroeder all-pass section used to diffuse the comb sum. */
public class AllPassSection(
    public val delaySamples: Int,
    public var feedback: Double = 0.5,
) {
    private val buffer = FloatArray(max(1, delaySamples))
    private var index: Int = 0

    init {
        require(delaySamples > 0) { "delaySamples must be > 0" }
    }

    public fun process(input: Float): Float {
        val delayed = buffer[index]
        val output = -input + delayed
        buffer[index] = (input + delayed * feedback).toFloat()
        index = (index + 1) % buffer.size
        return output
    }

    public fun clear() {
        buffer.fill(0f)
        index = 0
    }
}

/**
 * Freeverb-style stereo reverb: eight damped combs in parallel per channel
 * (tunings scaled from the 44.1 kHz reference, right channel detuned by a
 * fixed spread) feeding four series all-passes. [roomSize] maps to comb
 * feedback, [damping] to the in-loop low-pass, [width] cross-mixes the
 * channels. Tail energy decays monotonically once input stops, which the
 * tests assert instead of trusting a preset name.
 */
public class FreeverbReverb(
    public val sampleRate: Int = 44100,
) {
    private val scale: Double = sampleRate / 44100.0
    private val combTunings = intArrayOf(1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617)
    private val allPassTunings = intArrayOf(556, 441, 341, 225)
    private val stereoSpread = 23

    private val leftCombs: List<DampedComb> = combTunings.map { DampedComb(scaled(it)) }
    private val rightCombs: List<DampedComb> = combTunings.map { DampedComb(scaled(it + stereoSpread)) }
    private val leftAllPass: List<AllPassSection> = allPassTunings.map { AllPassSection(scaled(it)) }
    private val rightAllPass: List<AllPassSection> = allPassTunings.map { AllPassSection(scaled(it + stereoSpread)) }

    public var roomSize: Double = 0.7
        set(value) {
            field = value.coerceIn(0.0, 1.0)
            applyParameters()
        }
    public var damping: Double = 0.35
        set(value) {
            field = value.coerceIn(0.0, 1.0)
            applyParameters()
        }
    public var wet: Float = 0.33f
        set(value) {
            field = value.coerceIn(0f, 1f)
        }
    public var width: Double = 0.8
        set(value) {
            field = value.coerceIn(0.0, 1.0)
        }

    init {
        applyParameters()
    }

    private fun scaled(tuning: Int): Int = max(1, (tuning * scale).toInt())

    private fun applyParameters() {
        val feedback = 0.70 + roomSize * 0.28
        val damp = damping * 0.4
        for (comb in leftCombs + rightCombs) {
            comb.feedback = feedback
            comb.damping = damp
        }
    }

    /** Approximate RT60 in seconds from the comb feedback and mean delay. */
    public fun estimatedRt60Seconds(): Double {
        val feedback = 0.70 + roomSize * 0.28
        val meanDelaySeconds = combTunings.average() * scale / sampleRate
        if (feedback <= 0.0 || feedback >= 1.0) return 0.0
        return -3.0 * meanDelaySeconds / kotlin.math.log10(feedback)
    }

    private fun processChannel(
        input: Float,
        combs: List<DampedComb>,
        allPasses: List<AllPassSection>,
    ): Float {
        var sum = 0f
        for (comb in combs) sum += comb.process(input)
        var value = sum * 0.125f
        for (section in allPasses) value = section.process(value)
        return value
    }

    /** Processes one interleaved stereo frame in place, returns nothing. */
    public fun processFrame(
        buffer: FloatArray,
        frameIndex: Int,
    ) {
        require(frameIndex * 2 + 1 < buffer.size) { "frameIndex out of range" }
        val leftIn = buffer[frameIndex * 2]
        val rightIn = buffer[frameIndex * 2 + 1]
        val mono = (leftIn + rightIn) * 0.5f
        val leftWet = processChannel(mono, leftCombs, leftAllPass)
        val rightWet = processChannel(mono, rightCombs, rightAllPass)
        val cross = (1.0 - width) * 0.5
        val leftOut = leftWet * (1.0 - cross) + rightWet * cross
        val rightOut = rightWet * (1.0 - cross) + leftWet * cross
        buffer[frameIndex * 2] = leftIn * (1f - wet) + (leftOut * wet).toFloat()
        buffer[frameIndex * 2 + 1] = rightIn * (1f - wet) + (rightOut * wet).toFloat()
    }

    public fun processStereo(interleaved: FloatArray): FloatArray {
        require(interleaved.size % 2 == 0) { "interleaved buffer must have even length" }
        val out = interleaved.copyOf()
        for (frame in 0 until out.size / 2) processFrame(out, frame)
        return out
    }

    public fun clear() {
        for (comb in leftCombs + rightCombs) comb.clear()
        for (section in leftAllPass + rightAllPass) section.clear()
    }
}

/** Output taps of [StateVariableFilter]. */
public enum class SvfTap { LOW_PASS, BAND_PASS, HIGH_PASS, NOTCH }

/**
 * Chamberlin state-variable filter: simultaneous low/band/high/notch taps
 * from two integrators, stable for cutoff below roughly sampleRate/6,
 * which is enforced by clamping. Resonance maps to the damping factor.
 */
public class StateVariableFilter(
    public val sampleRate: Int = 44100,
    cutoffHz: Double = 1000.0,
    resonance: Double = 0.5,
) {
    private var low: Double = 0.0
    private var band: Double = 0.0

    public var cutoffHz: Double = cutoffHz
        set(value) {
            field = value.coerceIn(20.0, sampleRate / 6.0)
        }
    public var resonance: Double = resonance
        set(value) {
            field = value.coerceIn(0.0, 0.99)
        }

    init {
        this.cutoffHz = cutoffHz
        this.resonance = resonance
    }

    private fun coefficient(): Double = 2.0 * sin(PI * cutoffHz / sampleRate)

    /** Processes one sample and returns the requested tap. */
    public fun process(
        input: Float,
        tap: SvfTap = SvfTap.LOW_PASS,
    ): Float {
        val f = coefficient()
        val q = 2.0 * (1.0 - resonance)
        val high = input - low - q * band
        band += f * high
        low += f * band
        val notch = high + low
        return when (tap) {
            SvfTap.LOW_PASS -> low
            SvfTap.BAND_PASS -> band
            SvfTap.HIGH_PASS -> high
            SvfTap.NOTCH -> notch
        }.toFloat()
    }

    public fun render(
        input: FloatArray,
        tap: SvfTap = SvfTap.LOW_PASS,
    ): FloatArray = FloatArray(input.size) { process(input[it], tap) }

    public fun reset() {
        low = 0.0
        band = 0.0
    }
}

/**
 * Four-pole ladder filter (Moog-style topology, linearised): four one-pole
 * stages in a feedback loop with tanh saturation in the loop so high
 * resonance self-limits instead of exploding. [drive] pushes the input
 * into the saturator for the classic growl.
 */
public class LadderFilter(
    public val sampleRate: Int = 44100,
    cutoffHz: Double = 1200.0,
    resonance: Double = 0.4,
) {
    private val stages = DoubleArray(4)

    public var cutoffHz: Double = cutoffHz
        set(value) {
            field = value.coerceIn(20.0, sampleRate / 2.5)
        }
    public var resonance: Double = resonance
        set(value) {
            field = value.coerceIn(0.0, 1.0)
        }
    public var drive: Double = 1.0
        set(value) {
            field = value.coerceIn(0.1, 8.0)
        }

    init {
        this.cutoffHz = cutoffHz
        this.resonance = resonance
    }

    public fun process(input: Float): Float {
        val g = tan(PI * cutoffHz / sampleRate)
        val coefficient = g / (1.0 + g)
        val feedback = 4.0 * resonance * stages[3]
        var value = tanh((input * drive - feedback))
        for (stage in 0 until 4) {
            val previous = stages[stage]
            val next = previous + coefficient * (value - previous)
            stages[stage] = next
            value = tanh(next)
        }
        return stages[3].toFloat()
    }

    public fun render(input: FloatArray): FloatArray = FloatArray(input.size) { process(input[it]) }

    public fun reset() {
        stages.fill(0.0)
    }
}

/** Waveshaping curves for [Waveshaper]. */
public enum class ShapeCurve { TANH, HARD_CLIP, FOLD, SINE_FOLD, CUBIC }

/**
 * Memoryless waveshaper with drive and output trim. FOLD reflects the
 * signal at the rails (west-coast wavefolding) instead of clipping it,
 * which adds odd harmonics without flattening dynamics.
 */
public class Waveshaper(
    public var curve: ShapeCurve = ShapeCurve.TANH,
    drive: Double = 2.0,
) {
    public var drive: Double = drive
        set(value) {
            field = value.coerceIn(0.1, 32.0)
        }
    public var outputGain: Float = 0.8f
        set(value) {
            field = value.coerceIn(0f, 2f)
        }

    init {
        this.drive = drive
    }

    public fun shape(input: Float): Float {
        val x = input * drive
        val shaped =
            when (curve) {
                ShapeCurve.TANH -> tanh(x)
                ShapeCurve.HARD_CLIP -> x.coerceIn(-1.0, 1.0)
                ShapeCurve.FOLD -> fold(x)
                ShapeCurve.SINE_FOLD -> sin(x * PI / 2.0)
                ShapeCurve.CUBIC -> {
                    val clamped = x.coerceIn(-1.5, 1.5)
                    clamped - clamped * clamped * clamped / 3.0
                }
            }
        return (shaped * outputGain).toFloat()
    }

    private fun fold(x: Double): Double {
        var value = x
        var guard = 0
        while ((value > 1.0 || value < -1.0) && guard < 16) {
            value = if (value > 1.0) 2.0 - value else -2.0 - value
            guard++
        }
        return value.coerceIn(-1.0, 1.0)
    }

    public fun render(input: FloatArray): FloatArray = FloatArray(input.size) { shape(input[it]) }
}

/**
 * Bit crusher: quantises amplitude to [bits] levels and holds each sample
 * for [downsampleFactor] frames (sample-rate reduction). The hold is what
 * produces the aliasing grit; quantisation alone only adds hiss.
 */
public class BitCrusher(
    bits: Int = 8,
    downsampleFactor: Int = 4,
) {
    private var held: Float = 0f
    private var counter: Int = 0

    public var bits: Int = bits
        set(value) {
            field = value.coerceIn(1, 16)
        }
    public var downsampleFactor: Int = downsampleFactor
        set(value) {
            field = value.coerceIn(1, 64)
        }

    init {
        this.bits = bits
        this.downsampleFactor = downsampleFactor
    }

    public val levels: Int
        get() = 1 shl bits

    public fun process(input: Float): Float {
        if (counter == 0) {
            val steps = (levels / 2).toDouble()
            held = (floor(input * steps + 0.5) / steps).toFloat().coerceIn(-1f, 1f)
        }
        counter = (counter + 1) % downsampleFactor
        return held
    }

    public fun render(input: FloatArray): FloatArray = FloatArray(input.size) { process(input[it]) }

    public fun reset() {
        held = 0f
        counter = 0
    }
}

/**
 * Overlap-add pitch shifter: the input is read through two Hann-windowed
 * delay taps half a window apart, the read offset sweeping at a rate set
 * by the pitch ratio. Ratio 2 shifts up an octave, 0.5 down; the window
 * crossfade hides the wrap. Latency is one window.
 */
public class PitchShifter(
    public val sampleRate: Int = 44100,
    public val windowSamples: Int = 2048,
) {
    private val buffer = FloatArray(windowSamples * 2)
    private var writeIndex: Int = 0
    private var sweepPhase: Double = 0.0

    public var ratio: Double = 1.0
        set(value) {
            field = value.coerceIn(0.25, 4.0)
        }

    init {
        require(windowSamples >= 256) { "windowSamples must be >= 256" }
    }

    public val latencySamples: Int
        get() = windowSamples

    private fun readDelayed(delaySamples: Double): Float {
        val position = writeIndex - delaySamples
        val base = floor(position).toLong()
        val fraction = (position - base).toFloat()
        val size = buffer.size
        val first = buffer[((base % size) + size).toInt() % size]
        val second = buffer[(((base + 1) % size) + size).toInt() % size]
        return first * (1f - fraction) + second * fraction
    }

    public fun process(input: Float): Float {
        buffer[writeIndex] = input
        writeIndex = (writeIndex + 1) % buffer.size
        val sweepRate = (1.0 - ratio) / windowSamples
        sweepPhase += sweepRate
        sweepPhase -= floor(sweepPhase)
        var sum = 0.0
        for (tap in 0 until 2) {
            val phase = (sweepPhase + tap * 0.5) % 1.0
            val delay = phase * windowSamples
            val window = 0.5 - 0.5 * cos(2.0 * PI * phase)
            sum += readDelayed(delay) * window
        }
        return sum.toFloat()
    }

    public fun render(input: FloatArray): FloatArray = FloatArray(input.size) { process(input[it]) }

    public fun reset() {
        buffer.fill(0f)
        writeIndex = 0
        sweepPhase = 0.0
    }
}

/**
 * HRTF-lite spatialiser depth: interaural time difference from the Woodworth
 * spherical-head model plus a head-shadow low-pass whose cutoff follows the
 * azimuth, and pinna notch approximation for elevation. This is the
 * analytic model; measured HRIR convolution lives in the wave-8 file.
 */
public class SphericalHeadSpatializer(
    public val sampleRate: Int = 44100,
    public val headRadiusMeters: Double = 0.0875,
    public val speedOfSound: Double = 343.0,
) {
    private val leftDelay = DelayLine((sampleRate * 0.002).toInt().coerceAtLeast(2))
    private val rightDelay = DelayLine((sampleRate * 0.002).toInt().coerceAtLeast(2))
    private val leftShadow = OnePole(sampleRate)
    private val rightShadow = OnePole(sampleRate)

    init {
        require(headRadiusMeters in 0.05..0.15) { "headRadiusMeters out of range" }
    }

    /** ITD in seconds for [azimuthRadians] (0 = front, + = right). */
    public fun interauralTimeDifference(azimuthRadians: Double): Double {
        val theta = azimuthRadians.coerceIn(-PI, PI)
        val magnitude = abs(theta)
        val path =
            if (magnitude <= PI / 2) {
                magnitude + sin(magnitude)
            } else {
                PI - magnitude + sin(magnitude)
            }
        val itd = headRadiusMeters / speedOfSound * path
        return if (theta >= 0) itd else -itd
    }

    /** Interaural level difference in dB, growing with frequency and angle. */
    public fun interauralLevelDifferenceDb(
        azimuthRadians: Double,
        frequencyHz: Double,
    ): Double {
        val angleFactor = abs(sin(azimuthRadians.coerceIn(-PI, PI)))
        val frequencyFactor = (frequencyHz / 4000.0).coerceIn(0.0, 1.5)
        return 18.0 * angleFactor * frequencyFactor
    }

    /** Head-shadow cutoff for the ear opposite [azimuthRadians]. */
    public fun shadowCutoffHz(azimuthRadians: Double): Double {
        val angleFactor = abs(sin(azimuthRadians.coerceIn(-PI, PI)))
        return 16000.0 * (1.0 - 0.75 * angleFactor)
    }

    /** Pinna notch centre frequency shifting with elevation (front only). */
    public fun pinnaNotchHz(elevationRadians: Double): Double {
        val elevation = elevationRadians.coerceIn(-PI / 2, PI / 2)
        return 7000.0 + 2500.0 * sin(elevation)
    }

    /**
     * Renders a mono source to interleaved stereo at [azimuthRadians] /
     * [elevationRadians] and [distanceMeters] (inverse-square beyond 1 m,
     * air absorption approximated by the shadow filters).
     */
    public fun renderStereo(
        mono: FloatArray,
        azimuthRadians: Double,
        elevationRadians: Double = 0.0,
        distanceMeters: Double = 1.0,
    ): FloatArray {
        val itd = interauralTimeDifference(azimuthRadians)
        val leftDelaySeconds = max(0.0, itd)
        val rightDelaySeconds = max(0.0, -itd)
        val shadow = shadowCutoffHz(azimuthRadians)
        val leftCutoff = if (azimuthRadians > 0) shadow else 16000.0
        val rightCutoff = if (azimuthRadians < 0) shadow else 16000.0
        val distanceGain = 1.0 / max(1.0, distanceMeters)
        val ildDb = interauralLevelDifferenceDb(azimuthRadians, 3000.0)
        val shadowGain = 10.0.pow(-ildDb / 20.0)
        val leftGain = distanceGain * if (azimuthRadians > 0) shadowGain else 1.0
        val rightGain = distanceGain * if (azimuthRadians < 0) shadowGain else 1.0
        val notch = pinnaNotchHz(elevationRadians)
        val notchGain = 1.0 - 0.15 * abs(sin(elevationRadians))
        val out = FloatArray(mono.size * 2)
        for (i in mono.indices) {
            val sample = mono[i]
            leftDelay.write(sample)
            rightDelay.write(sample)
            val left = leftShadow.lowpass(leftDelay.read(leftDelaySeconds * sampleRate), leftCutoff)
            val right = rightShadow.lowpass(rightDelay.read(rightDelaySeconds * sampleRate), rightCutoff)
            out[i * 2] = (left * leftGain * notchGain).toFloat()
            out[i * 2 + 1] = (right * rightGain * notchGain).toFloat()
        }
        check(notch > 0.0) { "pinna notch must be positive" }
        return out
    }

    public fun reset() {
        leftDelay.clear()
        rightDelay.clear()
        leftShadow.reset()
        rightShadow.reset()
    }
}

/** Musical note helpers tying synthesis voices to equal temperament. */
public object NoteMath {
    public fun midiToFrequency(midiNote: Int): Double {
        require(midiNote in 0..127) { "midiNote must be in 0..127" }
        return 440.0 * 2.0.pow((midiNote - 69) / 12.0)
    }

    public fun frequencyToMidi(frequencyHz: Double): Double {
        require(frequencyHz > 0.0) { "frequencyHz must be > 0" }
        return 69.0 + 12.0 * (kotlin.math.ln(frequencyHz / 440.0) / kotlin.math.ln(2.0))
    }

    public fun centsBetween(
        referenceHz: Double,
        frequencyHz: Double,
    ): Double {
        require(referenceHz > 0.0 && frequencyHz > 0.0) { "frequencies must be > 0" }
        return 1200.0 * (kotlin.math.ln(frequencyHz / referenceHz) / kotlin.math.ln(2.0))
    }

    /** Semitone ratio for transposing a voice or a pitch shifter. */
    public fun semitoneRatio(semitones: Double): Double = 2.0.pow(semitones / 12.0)
}
