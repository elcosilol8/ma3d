package dev.ma3d.audio

import dev.ma3d.math.Vec3
import kotlin.math.max
import kotlin.math.min

/**
 * Game-audio event director: the model layer between gameplay ("the boss
 * roared at this position") and the mixer.
 *
 * Events are defined once in a bank with the rules that keep a busy scene
 * intelligible: per-event cooldowns (no machine-gun retriggering), instance
 * caps, distance culling, and a global voice budget with priority stealing.
 * Pitch variation comes from a seeded generator, and every decision is a
 * pure function of (tick, event, position, listener), so a headless run
 * produces the same voice allocation — and the same rendered checksum — as
 * the original. That is what lets audio participate in replay hashes and
 * frame budgets instead of being an untestable side effect.
 */

public enum class AudioBusKind { SFX, MUSIC, UI, AMBIENCE, VOICE }

public data class AudioEventDef(
    public val name: String,
    public val bus: AudioBusKind = AudioBusKind.SFX,
    /** Higher wins voice stealing; 0 = ambient filler, 100 = critical. */
    public val priority: Int = 50,
    public val maxInstances: Int = 4,
    public val cooldownTicks: Int = 0,
    public val durationTicks: Int = 30,
    public val baseGain: Float = 1f,
    /** Pitch multiplier range for variation; equal bounds disable it. */
    public val minPitch: Float = 1f,
    public val maxPitch: Float = 1f,
    /** Beyond this distance the event is culled before allocating a voice. */
    public val maxDistance: Float = Float.POSITIVE_INFINITY,
    /** Fundamental used when rendering the model to PCM. */
    public val toneHz: Double = 440.0,
) {
    init {
        require(name.isNotBlank()) { "audio event name must not be blank" }
        require(priority in 0..100) { "priority must be in [0, 100], got $priority" }
        require(maxInstances > 0) { "maxInstances must be positive" }
        require(cooldownTicks >= 0) { "cooldownTicks must be >= 0" }
        require(durationTicks > 0) { "durationTicks must be positive" }
        require(baseGain.isFinite() && baseGain >= 0f) { "baseGain must be >= 0" }
        require(minPitch > 0f && maxPitch >= minPitch) { "pitch range invalid: [$minPitch, $maxPitch]" }
        require(maxDistance > 0f) { "maxDistance must be > 0" }
        require(toneHz > 0.0) { "toneHz must be > 0" }
    }
}

public enum class AudioRejectReason {
    UNKNOWN_EVENT,
    COOLDOWN,
    MAX_INSTANCES,
    TOO_FAR,
    VOICE_BUDGET,
}

public sealed interface AudioPlayResult {
    public data class Played(
        public val voiceId: Int,
        public val eventName: String,
        public val gain: Float,
        public val pan: Float,
        public val pitch: Float,
        /** Voice stolen to make room, if any. */
        public val stoleVoiceId: Int?,
    ) : AudioPlayResult

    public data class Rejected(
        public val eventName: String,
        public val reason: AudioRejectReason,
    ) : AudioPlayResult
}

/** One allocated voice. [endTick] is exclusive. */
public data class AudioVoice(
    public val voiceId: Int,
    public val eventName: String,
    public val bus: AudioBusKind,
    public val priority: Int,
    public val startTick: Long,
    public val endTick: Long,
    public val position: Vec3,
    public val gain: Float,
    public val pan: Float,
    public val pitch: Float,
    public val toneHz: Double,
) {
    public fun isActiveAt(tick: Long): Boolean = tick in startTick until endTick

    public fun remainingTicks(tick: Long): Long = max(0L, endTick - tick)
}

/**
 * Adaptive music intensity: gameplay reports threat 0..1, the director
 * smooths it and derives layer gains (calm bed always on, combat layer
 * fades in, boss layer only near full intensity). Deterministic per tick.
 */
public class MusicIntensity(
    public val attackPerTick: Float = 0.02f,
    public val releasePerTick: Float = 0.005f,
) {
    init {
        require(attackPerTick > 0f && releasePerTick > 0f) { "intensity rates must be > 0" }
    }

    public var target: Float = 0f
        private set

    public var current: Float = 0f
        private set

    public fun setTarget(intensity: Float) {
        require(intensity.isFinite()) { "intensity must be finite" }
        target = intensity.coerceIn(0f, 1f)
    }

    public fun update(): Float {
        current =
            if (target > current) {
                min(target, current + attackPerTick)
            } else {
                max(target, current - releasePerTick)
            }
        return current
    }

    public fun layerGain(layer: String): Float =
        when (layer) {
            "calm" -> 1f - 0.5f * current
            "combat" -> ((current - 0.25f) / 0.5f).coerceIn(0f, 1f)
            "boss" -> ((current - 0.75f) / 0.25f).coerceIn(0f, 1f)
            else -> 0f
        }

    public fun layerGains(): Map<String, Float> =
        mapOf(
            "calm" to layerGain("calm"),
            "combat" to layerGain("combat"),
            "boss" to layerGain("boss"),
        )

    public fun reset() {
        target = 0f
        current = 0f
    }
}

public class AudioEventDirector(
    public val maxVoices: Int = 32,
    seed: Long = 42L,
    public val sampleRate: Int = 22050,
) {
    init {
        require(maxVoices > 0) { "maxVoices must be positive" }
        require(sampleRate > 0) { "sampleRate must be positive" }
    }

    private val bank: MutableMap<String, AudioEventDef> = mutableMapOf()
    private val voices: MutableList<AudioVoice> = mutableListOf()
    private val lastPlayedTick: MutableMap<String, Long> = mutableMapOf()
    private val playCounts: MutableMap<String, Long> = mutableMapOf()
    private val rejectCounts: MutableMap<AudioRejectReason, Long> = mutableMapOf()
    private var nextVoiceId: Int = 0
    private var rngState: Long = seed

    public val music: MusicIntensity = MusicIntensity()

    public var stolenCount: Long = 0L
        private set

    public var expiredCount: Long = 0L
        private set

    public fun define(definition: AudioEventDef): AudioEventDef {
        require(definition.name !in bank) { "duplicate audio event: ${definition.name}" }
        bank[definition.name] = definition
        return definition
    }

    public fun defineAll(definitions: List<AudioEventDef>) {
        for (definition in definitions) define(definition)
    }

    public fun definition(name: String): AudioEventDef? = bank[name]

    public fun eventNames(): List<String> = bank.keys.sorted()

    public fun activeVoices(): List<AudioVoice> = voices.toList()

    public fun activeVoiceCount(): Int = voices.size

    public fun activeCount(eventName: String): Int = voices.count { it.eventName == eventName }

    public fun playCount(eventName: String): Long = playCounts[eventName] ?: 0L

    public fun rejectCount(reason: AudioRejectReason): Long = rejectCounts[reason] ?: 0L

    public fun totalRejected(): Long = rejectCounts.values.sum()

    private fun reject(
        eventName: String,
        reason: AudioRejectReason,
    ): AudioPlayResult.Rejected {
        rejectCounts[reason] = (rejectCounts[reason] ?: 0L) + 1L
        return AudioPlayResult.Rejected(eventName, reason)
    }

    private fun nextRandomFloat(): Float {
        rngState += -7046029254386353131L
        var z = rngState
        z = (z xor (z ushr 30)) * -4658895280553007687L
        z = (z xor (z ushr 27)) * -7723592293110705685L
        val value = z xor (z ushr 31)
        return (value ushr 40).toFloat() / (1 shl 24).toFloat()
    }

    /**
     * Requests playback of [eventName] at [position] for a listener at
     * [listenerPosition] facing with right vector [listenerRight].
     * Non-spatial events (UI/music) pass the listener position and get
     * gain = baseGain, pan = 0.
     */
    public fun play(
        eventName: String,
        tick: Long,
        position: Vec3,
        listenerPosition: Vec3,
        listenerRight: Vec3 = Vec3.UNIT_X,
    ): AudioPlayResult {
        require(tick >= 0L) { "tick must be >= 0" }
        expire(tick)
        val definition = bank[eventName] ?: return reject(eventName, AudioRejectReason.UNKNOWN_EVENT)
        val distance = position.distanceTo(listenerPosition)
        if (distance > definition.maxDistance) {
            return reject(eventName, AudioRejectReason.TOO_FAR)
        }
        val lastPlayed = lastPlayedTick[eventName]
        if (lastPlayed != null && tick - lastPlayed < definition.cooldownTicks) {
            return reject(eventName, AudioRejectReason.COOLDOWN)
        }
        if (activeCount(eventName) >= definition.maxInstances) {
            return reject(eventName, AudioRejectReason.MAX_INSTANCES)
        }
        var stoleVoiceId: Int? = null
        if (voices.size >= maxVoices) {
            // Steal the lowest-priority, then oldest, voice — but only for a
            // strictly more important event; equal priority keeps incumbents
            // so a flood of same-priority hits cannot churn the pool.
            val victim =
                voices.minWithOrNull(
                    compareBy<AudioVoice> { it.priority }.thenBy { it.startTick }.thenBy { it.voiceId },
                )
            if (victim == null || definition.priority <= victim.priority) {
                return reject(eventName, AudioRejectReason.VOICE_BUDGET)
            }
            voices.remove(victim)
            stoleVoiceId = victim.voiceId
            stolenCount++
        }
        val spatial = Spatializer.gainFor(position, listenerPosition, listenerRight)
        val isAtListener = distance <= 0.001f
        val gain = definition.baseGain * if (isAtListener) 1f else spatial.gain
        val pan = if (isAtListener) 0f else spatial.pan
        val pitch =
            if (definition.maxPitch > definition.minPitch) {
                definition.minPitch + nextRandomFloat() * (definition.maxPitch - definition.minPitch)
            } else {
                definition.minPitch
            }
        val voice =
            AudioVoice(
                voiceId = nextVoiceId++,
                eventName = eventName,
                bus = definition.bus,
                priority = definition.priority,
                startTick = tick,
                endTick = tick + definition.durationTicks,
                position = position,
                gain = gain,
                pan = pan,
                pitch = pitch,
                toneHz = definition.toneHz * pitch,
            )
        voices.add(voice)
        lastPlayedTick[eventName] = tick
        playCounts[eventName] = (playCounts[eventName] ?: 0L) + 1L
        return AudioPlayResult.Played(voice.voiceId, eventName, gain, pan, pitch, stoleVoiceId)
    }

    /** Expires voices ending at or before [tick]; returns how many ended. */
    public fun expire(tick: Long): Int {
        val before = voices.size
        voices.removeAll { it.endTick <= tick }
        val expired = before - voices.size
        expiredCount += expired
        return expired
    }

    /** Stops every voice of [eventName] (looping ambience, boss roar). */
    public fun stopAll(eventName: String): Int {
        val before = voices.size
        voices.removeAll { it.eventName == eventName }
        return before - voices.size
    }

    public fun stopBus(bus: AudioBusKind): Int {
        val before = voices.size
        voices.removeAll { it.bus == bus }
        return before - voices.size
    }

    /**
     * Renders the currently active voices to interleaved stereo PCM through
     * [Mixer]: each voice is a sine at its (pitch-shifted) tone with its
     * spatial gain/pan. Deterministic; [renderChecksum] folds the samples
     * for replay comparison without storing audio.
     */
    public fun render(frames: Int): FloatArray {
        require(frames > 0) { "frames must be positive" }
        val mixer = Mixer(sampleRate)
        val seconds = frames.toDouble() / sampleRate
        for (voice in voices.sortedBy { it.voiceId }) {
            val clip = AudioClip.sine(voice.toneHz, seconds, sampleRate)
            mixer.add(clip, gain = voice.gain, pan = voice.pan)
        }
        return mixer.render(frames)
    }

    public fun renderChecksum(frames: Int = 512): Long {
        val samples = render(frames)
        var hash = -3750763034362895579L
        for (sample in samples) {
            hash = hash xor (sample.toRawBits().toLong() and 0xFFFFFFFFL)
            hash *= 1099511628211L
        }
        return hash
    }

    /** Peak absolute sample of a render; 0 when silent. Budget/diagnostic. */
    public fun renderPeak(frames: Int = 512): Float = render(frames).maxOfOrNull { kotlin.math.abs(it) } ?: 0f

    public fun report(): String {
        val lines = mutableListOf<String>()
        lines.add(
            "audio voices=${voices.size}/$maxVoices stolen=$stolenCount expired=$expiredCount " +
                "rejected=${totalRejected()} musicIntensity=" +
                String.format(java.util.Locale.ROOT, "%.2f", music.current),
        )
        for (name in eventNames()) {
            lines.add("  $name plays=${playCount(name)} active=${activeCount(name)}")
        }
        for ((reason, count) in rejectCounts.toSortedMap()) {
            lines.add("  rejected $reason=$count")
        }
        return lines.joinToString("\n")
    }

    public fun reset(seed: Long = 42L) {
        voices.clear()
        lastPlayedTick.clear()
        playCounts.clear()
        rejectCounts.clear()
        nextVoiceId = 0
        stolenCount = 0L
        expiredCount = 0L
        rngState = seed
        music.reset()
    }
}
