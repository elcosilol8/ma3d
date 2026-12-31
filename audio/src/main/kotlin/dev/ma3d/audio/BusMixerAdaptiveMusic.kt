package dev.ma3d.audio

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Bus mixing with sidechain ducking, sends, snapshots and adaptive music.
 *
 * [Mixer] sums voices directly. Real games route voices into buses
 * (music, sfx, dialogue, ui) that feed a master, duck the music bus while
 * dialogue speaks, send a share of sfx to a reverb bus, and crossfade whole
 * mixer states ("underwater", "menu", "combat") as snapshots. This file
 * implements that graph over plain FloatArray blocks, sample-accurate and
 * deterministic, plus a layered adaptive-music director that adds/removes
 * stems by intensity with bar-quantised transitions.
 */

public fun decibelsToGain(decibels: Float): Float {
    require(decibels.isFinite()) { "decibels must be finite" }
    if (decibels <= -80f) return 0f
    return 10f.pow(decibels / 20f)
}

public fun gainToDecibels(gain: Float): Float {
    require(gain.isFinite() && gain >= 0f) { "gain must be >= 0" }
    if (gain <= 0.0001f) return -80f
    return 20f * kotlin.math.log10(gain)
}

/** One-pole gain smoother: attack/release times in seconds. */
public class GainEnvelope(
    public val sampleRate: Int = 48000,
    attackSeconds: Float = 0.01f,
    releaseSeconds: Float = 0.25f,
) {
    public var attackSeconds: Float = attackSeconds
        set(value) {
            require(value >= 0f) { "attack must be >= 0" }
            field = value
        }
    public var releaseSeconds: Float = releaseSeconds
        set(value) {
            require(value >= 0f) { "release must be >= 0" }
            field = value
        }

    public var current: Float = 1f
        private set

    init {
        require(sampleRate > 0) { "sampleRate must be > 0" }
        require(attackSeconds >= 0f && releaseSeconds >= 0f) { "times must be >= 0" }
    }

    private fun coefficient(seconds: Float): Float = if (seconds <= 0f) 1f else 1f - exp(-1f / (seconds * sampleRate))

    /** Moves [current] one sample toward [target]; faster when falling if attack < release. */
    public fun process(target: Float): Float {
        val coefficient =
            if (target < current) coefficient(attackSeconds) else coefficient(releaseSeconds)
        current += (target - current) * coefficient
        return current
    }

    public fun processBlock(
        target: Float,
        samples: Int,
    ): FloatArray {
        require(samples >= 0) { "samples must be >= 0" }
        return FloatArray(samples) { process(target) }
    }

    public fun snapTo(value: Float) {
        current = value
    }

    public fun reset() {
        current = 1f
    }
}

/** Sidechain ducker: when the key signal exceeds threshold, gain drops. */
public class SidechainDucker(
    public val sampleRate: Int = 48000,
    thresholdDecibels: Float = -24f,
    duckDecibels: Float = -12f,
    attackSeconds: Float = 0.01f,
    releaseSeconds: Float = 0.3f,
    holdSeconds: Float = 0.05f,
) {
    public var thresholdDecibels: Float = thresholdDecibels
    public var duckDecibels: Float = duckDecibels
    public var holdSeconds: Float = holdSeconds
        set(value) {
            require(value >= 0f) { "hold must be >= 0" }
            field = value
        }

    private val envelope = GainEnvelope(sampleRate, attackSeconds, releaseSeconds)
    private var holdSamplesRemaining: Int = 0
    private var keyPeak: Float = 0f

    public val currentGain: Float get() = envelope.current
    public val isDucking: Boolean get() = envelope.current < 0.99f

    init {
        require(sampleRate > 0) { "sampleRate must be > 0" }
        require(duckDecibels <= 0f) { "duck amount must be <= 0 dB" }
        require(holdSeconds >= 0f) { "hold must be >= 0" }
    }

    /**
     * Feeds one key sample, returns the gain to apply to the ducked signal.
     * The key peak decays slowly so speech syllables hold the duck open.
     */
    public fun processKeySample(keySample: Float): Float {
        keyPeak = max(abs(keySample), keyPeak * KEY_DECAY)
        val threshold = decibelsToGain(thresholdDecibels)
        if (keyPeak > threshold) {
            holdSamplesRemaining = (holdSeconds * sampleRate).toInt()
        }
        val target =
            if (holdSamplesRemaining > 0) {
                holdSamplesRemaining--
                decibelsToGain(duckDecibels)
            } else {
                1f
            }
        return envelope.process(target)
    }

    /** Ducks [signal] in place using [key] (same length) as sidechain. */
    public fun processBlock(
        signal: FloatArray,
        key: FloatArray,
    ) {
        require(signal.size == key.size) { "signal/key length mismatch" }
        for (index in signal.indices) {
            signal[index] *= processKeySample(key[index])
        }
    }

    public fun reset() {
        envelope.reset()
        holdSamplesRemaining = 0
        keyPeak = 0f
    }

    private companion object {
        const val KEY_DECAY: Float = 0.9995f
    }
}

public data class BusSend(
    public val targetBusId: String,
    public val gainDecibels: Float = -12f,
    public val preFader: Boolean = false,
)

/**
 * One mixer bus: gain, mute/solo, pan, sends to other buses, an optional
 * ducker keyed by another bus, and peak/RMS metering.
 */
public class MixerBus(
    public val id: String,
    gainDecibels: Float = 0f,
) {
    public var gainDecibels: Float = gainDecibels
    public var muted: Boolean = false
    public var soloed: Boolean = false
    public var pan: Float = 0f
        set(value) {
            require(value in -1f..1f) { "pan must be in [-1,1]" }
            field = value
        }

    private val sends: MutableList<BusSend> = mutableListOf()
    public var ducker: SidechainDucker? = null
    public var duckKeyBusId: String? = null

    public var peakLeft: Float = 0f
        private set
    public var peakRight: Float = 0f
        private set
    private var rmsAccumulator: Double = 0.0
    private var rmsCount: Long = 0

    init {
        require(id.isNotBlank()) { "bus id must not be blank" }
    }

    public fun sends(): List<BusSend> = sends.toList()

    public fun addSend(send: BusSend) {
        require(send.targetBusId != id) { "bus cannot send to itself" }
        sends.removeAll { it.targetBusId == send.targetBusId }
        sends += send
    }

    public fun removeSend(targetBusId: String): Boolean = sends.removeAll { it.targetBusId == targetBusId }

    public fun setDucking(
        keyBusId: String,
        ducker: SidechainDucker,
    ) {
        require(keyBusId != id) { "bus cannot duck itself" }
        duckKeyBusId = keyBusId
        this.ducker = ducker
    }

    public fun clearDucking() {
        duckKeyBusId = null
        ducker = null
    }

    public fun resetMeters() {
        peakLeft = 0f
        peakRight = 0f
        rmsAccumulator = 0.0
        rmsCount = 0
    }

    public fun rmsDecibels(): Float {
        if (rmsCount == 0L) return -80f
        val rms = kotlin.math.sqrt(rmsAccumulator / rmsCount).toFloat()
        return gainToDecibels(rms)
    }

    internal fun meter(
        left: Float,
        right: Float,
    ) {
        peakLeft = max(peakLeft, abs(left))
        peakRight = max(peakRight, abs(right))
        rmsAccumulator += (left * left + right * right) / 2.0
        rmsCount++
    }

    /** Constant-power pan gains. */
    public fun panGains(): Pair<Float, Float> {
        val angle = (pan + 1f) * 0.25f * 3.1415927f
        return kotlin.math.cos(angle) * SQRT2 to kotlin.math.sin(angle) * SQRT2
    }

    private companion object {
        const val SQRT2: Float = 1.4142135f
    }
}

/** A named mixer state: per-bus gain/mute overrides, crossfaded as a whole. */
public data class MixerSnapshot(
    public val name: String,
    public val busGainsDecibels: Map<String, Float> = emptyMap(),
    public val mutedBuses: Set<String> = emptySet(),
    public val transitionSeconds: Float = 0.5f,
) {
    init {
        require(name.isNotBlank()) { "snapshot name must not be blank" }
        require(transitionSeconds >= 0f) { "transition must be >= 0" }
    }
}

/**
 * The bus graph. Voices render into buses by id; buses sum into master
 * (plus sends into their target buses, evaluated in registration order so
 * reverb returns land the same block). Solo overrides mute. Snapshots
 * crossfade gains over time. Output is interleaved stereo.
 */
public class BusMixer(
    public val sampleRate: Int = 48000,
) {
    private val buses: MutableMap<String, MixerBus> = linkedMapOf()
    private var snapshotFrom: Map<String, Float> = emptyMap()
    private var snapshotTo: Map<String, Float> = emptyMap()
    private var snapshotProgress: Float = 1f
    private var snapshotDurationSamples: Int = 1
    public var activeSnapshotName: String? = null
        private set

    init {
        require(sampleRate > 0) { "sampleRate must be > 0" }
        registerBus(MixerBus(MASTER_ID))
    }

    public fun registerBus(bus: MixerBus): MixerBus {
        require(bus.id !in buses) { "duplicate bus id: ${bus.id}" }
        buses[bus.id] = bus
        return bus
    }

    public fun bus(id: String): MixerBus = buses[id] ?: throw IllegalArgumentException("unknown bus: $id")

    public fun findBus(id: String): MixerBus? = buses[id]

    public fun busIds(): List<String> = buses.keys.toList()

    public fun master(): MixerBus = bus(MASTER_ID)

    /** Standard game layout: music/sfx/dialogue/ui -> master, dialogue ducks music. */
    public fun installStandardLayout(): BusMixer {
        for (id in listOf("music", "sfx", "dialogue", "ui", "reverb")) {
            if (findBus(id) == null) registerBus(MixerBus(id))
        }
        bus("sfx").addSend(BusSend("reverb", gainDecibels = -18f))
        bus("music").setDucking(
            "dialogue",
            SidechainDucker(sampleRate = sampleRate, thresholdDecibels = -30f, duckDecibels = -10f),
        )
        return this
    }

    public fun applySnapshot(snapshot: MixerSnapshot) {
        snapshotFrom = buses.mapValues { effectiveGainDecibels(it.value) }
        snapshotTo =
            buses.mapValues { (_, bus) ->
                when {
                    bus.id in snapshot.mutedBuses -> -80f
                    snapshot.busGainsDecibels.containsKey(bus.id) ->
                        snapshot.busGainsDecibels.getValue(bus.id)
                    else -> bus.gainDecibels
                }
            }
        snapshotDurationSamples = max(1, (snapshot.transitionSeconds * sampleRate).toInt())
        snapshotProgress = if (snapshot.transitionSeconds <= 0f) 1f else 0f
        activeSnapshotName = snapshot.name
        if (snapshotProgress >= 1f) commitSnapshot()
    }

    private fun commitSnapshot() {
        for ((id, gain) in snapshotTo) {
            val bus = buses[id] ?: continue
            if (gain <= -79f) {
                bus.muted = true
            } else {
                bus.muted = false
                bus.gainDecibels = gain
            }
        }
    }

    private fun effectiveGainDecibels(bus: MixerBus): Float = if (bus.muted) -80f else bus.gainDecibels

    private fun snapshotGainFor(
        bus: MixerBus,
        sampleOffset: Int,
    ): Float {
        if (snapshotProgress >= 1f) return decibelsToGain(effectiveGainDecibels(bus))
        val from = snapshotFrom[bus.id] ?: effectiveGainDecibels(bus)
        val to = snapshotTo[bus.id] ?: effectiveGainDecibels(bus)
        val fraction =
            (snapshotProgress + sampleOffset.toFloat() / snapshotDurationSamples).coerceIn(0f, 1f)
        // Equal-power crossfade in gain space.
        val fromGain = decibelsToGain(from) * kotlin.math.cos(fraction * HALF_PI)
        val toGain = decibelsToGain(to) * kotlin.math.sin(fraction * HALF_PI)
        return fromGain + toGain
    }

    /**
     * Renders one block. [inputs] maps bus id -> mono samples; missing buses
     * are silent. Returns interleaved stereo master output.
     */
    public fun renderBlock(
        inputs: Map<String, FloatArray>,
        frames: Int,
    ): FloatArray {
        require(frames >= 0) { "frames must be >= 0" }
        for ((id, samples) in inputs) {
            require(id in buses) { "input for unknown bus: $id" }
            require(samples.size >= frames) { "bus $id input shorter than block" }
        }
        val accumulators = accumulateBuses(inputs, frames)
        applyDucking(accumulators, frames)
        val output = mixToStereo(accumulators, frames)
        advanceSnapshot(frames)
        return output
    }

    /** Per-bus mono accumulation including sends (registration order). */
    private fun accumulateBuses(
        inputs: Map<String, FloatArray>,
        frames: Int,
    ): Map<String, FloatArray> {
        val anySolo = buses.values.any { it.soloed && it.id != MASTER_ID }
        val accumulators = mutableMapOf<String, FloatArray>()
        val inaudibleBuses = mutableListOf<String>()
        for (id in buses.keys) accumulators[id] = FloatArray(frames)
        for ((id, bus) in buses) {
            if (id == MASTER_ID) continue
            val accumulator = accumulators.getValue(id)
            inputs[id]?.let { input ->
                for (frame in 0 until frames) accumulator[frame] += input[frame]
            }
            applySends(bus, accumulator, accumulators, frames, anySolo)
            if (bus.muted || (anySolo && !bus.soloed)) {
                // Zeroed after the send pass: sends from later buses may
                // still land in this accumulator during this loop.
                inaudibleBuses += id
            }
        }
        for (id in inaudibleBuses) {
            accumulators.getValue(id).fill(0f)
        }
        return accumulators
    }

    private fun applySends(
        bus: MixerBus,
        accumulator: FloatArray,
        accumulators: Map<String, FloatArray>,
        frames: Int,
        anySolo: Boolean,
    ) {
        // Sends tap pre- or post-fader. A bus excluded by solo sends
        // nothing; a merely muted bus still feeds pre-fader sends.
        if (anySolo && !bus.soloed) return
        for (send in bus.sends()) {
            if (bus.muted && !send.preFader) continue
            val target = accumulators[send.targetBusId] ?: continue
            val sendGain = decibelsToGain(send.gainDecibels)
            for (frame in 0 until frames) {
                val tapped =
                    if (send.preFader) {
                        accumulator[frame]
                    } else {
                        accumulator[frame] * snapshotGainFor(bus, frame)
                    }
                target[frame] += tapped * sendGain
            }
        }
    }

    /** Sidechain ducking: key bus accumulator drives the ducked bus gain. */
    private fun applyDucking(
        accumulators: Map<String, FloatArray>,
        frames: Int,
    ) {
        for ((id, bus) in buses) {
            val ducker = bus.ducker ?: continue
            val key = bus.duckKeyBusId?.let { accumulators[it] } ?: continue
            val accumulator = accumulators.getValue(id)
            for (frame in 0 until frames) {
                accumulator[frame] *= ducker.processKeySample(key[frame])
            }
        }
    }

    private fun mixToStereo(
        accumulators: Map<String, FloatArray>,
        frames: Int,
    ): FloatArray {
        val output = FloatArray(frames * 2)
        val masterBus = master()
        for (frame in 0 until frames) {
            var left = 0f
            var right = 0f
            for ((id, bus) in buses) {
                if (id == MASTER_ID) continue
                val sample = accumulators.getValue(id)[frame]
                if (sample == 0f) continue
                val gain = snapshotGainFor(bus, frame)
                val (panLeft, panRight) = bus.panGains()
                val leftSample = sample * gain * panLeft
                val rightSample = sample * gain * panRight
                bus.meter(leftSample, rightSample)
                left += leftSample
                right += rightSample
            }
            val masterGain = snapshotGainFor(masterBus, frame)
            left *= masterGain
            right *= masterGain
            masterBus.meter(left, right)
            output[frame * 2] = left
            output[frame * 2 + 1] = right
        }
        return output
    }

    private fun advanceSnapshot(frames: Int) {
        if (snapshotProgress >= 1f) return
        snapshotProgress += frames.toFloat() / snapshotDurationSamples
        if (snapshotProgress >= 1f) {
            snapshotProgress = 1f
            commitSnapshot()
        }
    }

    /** Peak of the last rendered master output since meters were reset. */
    public fun masterPeakDecibels(): Float = gainToDecibels(max(master().peakLeft, master().peakRight))

    public companion object {
        public const val MASTER_ID: String = "master"
        private const val HALF_PI: Float = 1.5707964f
    }
}

/** One adaptive-music stem, active above an intensity threshold. */
public data class MusicLayer(
    public val id: String,
    public val minIntensity: Float,
    public val fadeSeconds: Float = 1f,
) {
    init {
        require(id.isNotBlank()) { "layer id must not be blank" }
        require(minIntensity in 0f..1f) { "minIntensity must be in [0,1]" }
        require(fadeSeconds >= 0f) { "fadeSeconds must be >= 0" }
    }
}

public data class MusicTransition(
    public val layerId: String,
    public val fadingIn: Boolean,
    public val atBeat: Long,
)

/**
 * Adaptive music director: game intensity (0 calm .. 1 boss) selects which
 * stems play; changes quantise to bar boundaries so layers never enter
 * mid-bar, then crossfade. Horizontal re-sequencing: [requestSection]
 * switches the whole layer set at the next bar.
 */
public class AdaptiveMusicDirector(
    public val beatsPerBar: Int = 4,
    public val tempoBpm: Float = 120f,
) {
    private val layers: MutableMap<String, MusicLayer> = linkedMapOf()
    private val gains: MutableMap<String, Float> = mutableMapOf()
    private val targets: MutableMap<String, Float> = mutableMapOf()
    private var pendingIntensity: Float? = null
    private var pendingSection: String? = null
    private val sectionLayers: MutableMap<String, List<MusicLayer>> = mutableMapOf()

    public var intensity: Float = 0f
        private set
    public var currentSection: String? = null
        private set
    public var beatCount: Long = 0
        private set
    private var beatPhase: Float = 0f

    init {
        require(beatsPerBar > 0) { "beatsPerBar must be > 0" }
        require(tempoBpm > 0f) { "tempoBpm must be > 0" }
    }

    public val secondsPerBeat: Float get() = 60f / tempoBpm
    public val secondsPerBar: Float get() = secondsPerBeat * beatsPerBar
    public val barCount: Long get() = beatCount / beatsPerBar

    public fun registerLayer(layer: MusicLayer) {
        require(layer.id !in layers) { "duplicate music layer: ${layer.id}" }
        layers[layer.id] = layer
        gains[layer.id] = 0f
        targets[layer.id] = if (intensity >= layer.minIntensity) 1f else 0f
    }

    public fun registerSection(
        name: String,
        sectionLayerList: List<MusicLayer>,
    ) {
        require(name.isNotBlank()) { "section name must not be blank" }
        sectionLayers[name] = sectionLayerList
        for (layer in sectionLayerList) {
            if (layer.id !in layers) registerLayer(layer)
        }
    }

    public fun layerIds(): List<String> = layers.keys.toList()

    public fun gainOf(layerId: String): Float = gains[layerId] ?: throw IllegalArgumentException("unknown layer: $layerId")

    public fun activeLayerIds(): List<String> = layers.keys.filter { (targets[it] ?: 0f) > 0f }

    /** Queues an intensity change for the next bar boundary. */
    public fun setIntensity(value: Float) {
        require(value in 0f..1f) { "intensity must be in [0,1], got $value" }
        pendingIntensity = value
    }

    /** Queues a section switch for the next bar boundary. */
    public fun requestSection(name: String) {
        require(name in sectionLayers) { "unknown music section: $name" }
        pendingSection = name
    }

    /**
     * Advances musical time. Returns layer transitions that started at bar
     * boundaries crossed during this update. Gains move toward targets at
     * each layer's fade rate.
     */
    public fun update(dtSeconds: Float): List<MusicTransition> {
        require(dtSeconds.isFinite() && dtSeconds >= 0f) { "dt must be >= 0" }
        val transitions = mutableListOf<MusicTransition>()
        beatPhase += dtSeconds / secondsPerBeat
        while (beatPhase >= 1f) {
            beatPhase -= 1f
            beatCount++
            if (beatCount % beatsPerBar == 0L) {
                transitions += applyPendingAtBar()
            }
        }
        for ((id, layer) in layers) {
            val target = targets[id] ?: 0f
            val current = gains[id] ?: 0f
            if (current == target) continue
            val step = if (layer.fadeSeconds <= 0f) 1f else dtSeconds / layer.fadeSeconds
            gains[id] =
                if (target > current) min(target, current + step) else max(target, current - step)
        }
        return transitions
    }

    private fun applyPendingAtBar(): List<MusicTransition> {
        val transitions = mutableListOf<MusicTransition>()
        pendingSection?.let { section ->
            currentSection = section
            pendingSection = null
            val wanted = sectionLayers[section].orEmpty().map { it.id }.toSet()
            for (id in layers.keys) {
                val layer = layers.getValue(id)
                val shouldPlay = id in wanted && intensity >= layer.minIntensity
                transitions += setTarget(id, shouldPlay)
            }
        }
        pendingIntensity?.let { value ->
            intensity = value
            pendingIntensity = null
            val sectionWanted =
                currentSection?.let { sectionLayers[it].orEmpty().map { layer -> layer.id }.toSet() }
            for (id in layers.keys) {
                val layer = layers.getValue(id)
                val inSection = sectionWanted == null || id in sectionWanted
                transitions += setTarget(id, inSection && intensity >= layer.minIntensity)
            }
        }
        return transitions
    }

    private fun setTarget(
        layerId: String,
        shouldPlay: Boolean,
    ): List<MusicTransition> {
        val newTarget = if (shouldPlay) 1f else 0f
        if ((targets[layerId] ?: 0f) == newTarget) return emptyList()
        targets[layerId] = newTarget
        return listOf(MusicTransition(layerId, shouldPlay, beatCount))
    }

    /** Mixes stem blocks by current layer gains into one mono block. */
    public fun mixStems(
        stems: Map<String, FloatArray>,
        frames: Int,
    ): FloatArray {
        val output = FloatArray(frames)
        for ((id, samples) in stems) {
            val gain = gains[id] ?: continue
            if (gain <= 0f) continue
            val count = min(frames, samples.size)
            for (frame in 0 until count) {
                output[frame] += samples[frame] * gain
            }
        }
        return output
    }

    /** Intensity from gameplay signals: enemies nearby, health, boss flag. */
    public companion object {
        public fun intensityFor(
            enemiesInCombat: Int,
            playerHealthFraction: Float,
            bossActive: Boolean,
        ): Float {
            require(enemiesInCombat >= 0) { "enemies must be >= 0" }
            require(playerHealthFraction in 0f..1f) { "health fraction in [0,1]" }
            var value = min(0.6f, enemiesInCombat * 0.12f)
            if (enemiesInCombat > 0 && playerHealthFraction < 0.3f) value += 0.2f
            if (bossActive) value = max(value, 0.85f)
            return value.coerceIn(0f, 1f)
        }
    }
}
