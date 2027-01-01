package dev.ma3d.audio

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

// Engine audio graph: voice management, node processing, parameter
// automation, measured-style HRTF interpolation, portal occlusion, adaptive
// music stingers and chunked streaming.
//
// The existing mixer renders voices into buses; this layer is what a game
// actually drives per frame: a bounded voice pool with deterministic
// stealing, a small DSP graph whose parameters follow sample-accurate
// automation curves, spatialisation from an azimuth/elevation HRTF grid
// (bilinearly interpolated, crossfaded when the source moves), occlusion
// propagated through a room/portal graph instead of a single raycast, and
// music events quantised to the beat grid. All rendering is pure block
// processing over FloatArrays: same graph, same samples, every run.

/** Stereo interleaved block helpers shared by graph nodes. */
public object StereoBlock {
    public fun silence(frames: Int): FloatArray = FloatArray(frames * 2)

    public fun peak(block: FloatArray): Float = block.maxOfOrNull { abs(it) } ?: 0f

    public fun rms(block: FloatArray): Float {
        if (block.isEmpty()) return 0f
        var sum = 0.0
        for (sample in block) sum += sample.toDouble() * sample.toDouble()
        return sqrt(sum / block.size).toFloat()
    }

    public fun addInto(
        target: FloatArray,
        source: FloatArray,
        gain: Float = 1f,
    ) {
        require(target.size == source.size) { "block size mismatch" }
        for (i in target.indices) target[i] += source[i] * gain
    }

    public fun scale(
        block: FloatArray,
        gain: Float,
    ) {
        for (i in block.indices) block[i] *= gain
    }

    /** Mono clip to stereo block with constant-power pan in [-1, 1]. */
    public fun fromMono(
        samples: FloatArray,
        offset: Int,
        frames: Int,
        gain: Float,
        pan: Float,
    ): FloatArray {
        val out = FloatArray(frames * 2)
        val angle = (pan.coerceIn(-1f, 1f) + 1f) * (kotlin.math.PI.toFloat() / 4f)
        val leftGain = gain * cos(angle)
        val rightGain = gain * sin(angle)
        for (frame in 0 until frames) {
            val index = offset + frame
            val sample = if (index in samples.indices) samples[index] else 0f
            out[frame * 2] = sample * leftGain
            out[frame * 2 + 1] = sample * rightGain
        }
        return out
    }
}

public enum class VoiceStealPolicy {
    /** Steal the quietest voice (by current audibility). */
    QUIETEST,

    /** Steal the oldest voice. */
    OLDEST,

    /** Steal the lowest-priority voice; ties break by quietest. */
    LOWEST_PRIORITY,

    /** Never steal: new sounds are rejected when the pool is full. */
    REJECT,
}

public data class VoiceHandle(
    public val voiceId: Int,
    public val generation: Int,
)

/**
 * Bounded pool of simultaneous voices. Games fire far more sounds than can
 * play; the pool decides deterministically which survive. Audibility is
 * supplied by the caller (distance attenuation x gain x priority weight), so
 * stealing decisions match what the player would actually hear.
 */
public class VoicePool(
    public val maxVoices: Int = 64,
    public val policy: VoiceStealPolicy = VoiceStealPolicy.LOWEST_PRIORITY,
) {
    init {
        require(maxVoices > 0) { "maxVoices must be positive" }
    }

    public class Voice internal constructor(
        public val handle: VoiceHandle,
        public val soundId: String,
        public val priority: Int,
        public val startedAtFrame: Long,
        public var audibility: Float,
        public var looping: Boolean,
    )

    private val voices: LinkedHashMap<Int, Voice> = LinkedHashMap()
    private var nextVoiceId: Int = 1
    private var generation: Int = 0

    public var stolenCount: Long = 0L
        private set

    public var rejectedCount: Long = 0L
        private set

    public val activeCount: Int get() = voices.size

    public fun isFull(): Boolean = voices.size >= maxVoices

    /**
     * Acquires a voice for [soundId]. Returns the handle, or null when the
     * policy rejects (pool full under REJECT, or every voice outranks the
     * newcomer under LOWEST_PRIORITY and the newcomer is quieter).
     */
    public fun acquire(
        soundId: String,
        priority: Int = 0,
        audibility: Float = 1f,
        looping: Boolean = false,
        nowFrame: Long = 0L,
    ): VoiceHandle? {
        require(soundId.isNotBlank()) { "soundId must not be blank" }
        if (isFull()) {
            val victim = selectVictim(priority, audibility)
            if (victim == null) {
                rejectedCount++
                return null
            }
            voices.remove(victim.handle.voiceId)
            stolenCount++
        }
        val handle = VoiceHandle(nextVoiceId++, ++generation)
        voices[handle.voiceId] = Voice(handle, soundId, priority, nowFrame, audibility, looping)
        return handle
    }

    private fun selectVictim(
        newcomerPriority: Int,
        newcomerAudibility: Float,
    ): Voice? =
        when (policy) {
            VoiceStealPolicy.REJECT -> null
            VoiceStealPolicy.QUIETEST ->
                voices.values.minWithOrNull(
                    compareBy<Voice>({ it.audibility }, { it.startedAtFrame }, { it.handle.voiceId }),
                )
            VoiceStealPolicy.OLDEST ->
                voices.values.minWithOrNull(
                    compareBy<Voice>({ it.startedAtFrame }, { it.handle.voiceId }),
                )
            VoiceStealPolicy.LOWEST_PRIORITY -> {
                val victim =
                    voices.values.minWithOrNull(
                        compareBy<Voice>({ it.priority }, { it.audibility }, { it.startedAtFrame }),
                    )
                when {
                    victim == null -> null
                    victim.priority < newcomerPriority -> victim
                    victim.priority == newcomerPriority &&
                        victim.audibility < newcomerAudibility -> victim
                    else -> null
                }
            }
        }

    public fun release(handle: VoiceHandle): Boolean {
        val voice = voices[handle.voiceId] ?: return false
        if (voice.handle.generation != handle.generation) return false
        voices.remove(handle.voiceId)
        return true
    }

    public fun updateAudibility(
        handle: VoiceHandle,
        audibility: Float,
    ): Boolean {
        val voice = voices[handle.voiceId] ?: return false
        if (voice.handle.generation != handle.generation) return false
        voice.audibility = audibility
        return true
    }

    public fun voice(handle: VoiceHandle): Voice? = voices[handle.voiceId]?.takeIf { it.handle.generation == handle.generation }

    public fun activeVoices(): List<Voice> = voices.values.toList()

    public fun countOf(soundId: String): Int = voices.values.count { it.soundId == soundId }

    /** Per-sound instance cap check games run before acquiring. */
    public fun wouldExceedInstanceLimit(
        soundId: String,
        limit: Int,
    ): Boolean = countOf(soundId) >= limit

    public fun releaseAll() {
        voices.clear()
    }
}

/** Interpolation shape between automation breakpoints. */
public enum class AutomationCurve { LINEAR, SMOOTHSTEP, EXPONENTIAL, HOLD }

public data class AutomationPoint(
    public val frame: Long,
    public val value: Float,
    public val curveToNext: AutomationCurve = AutomationCurve.LINEAR,
)

/**
 * Sample-accurate parameter automation: breakpoints on a frame timeline,
 * evaluated per sample so gain/filter sweeps do not zipper. Curves apply
 * between a point and the next; outside the range the end values hold.
 */
public class ParameterAutomation(
    points: List<AutomationPoint>,
) {
    private val points: List<AutomationPoint> = points.sortedBy { it.frame }

    init {
        require(points.isNotEmpty()) { "automation needs at least one point" }
        require(
            this.points
                .map { it.frame }
                .distinct()
                .size == this.points.size,
        ) {
            "automation frames must be distinct"
        }
    }

    public val pointCount: Int get() = points.size

    public val startFrame: Long get() = points.first().frame

    public val endFrame: Long get() = points.last().frame

    public fun valueAt(frame: Long): Float {
        if (frame <= points.first().frame) return points.first().value
        if (frame >= points.last().frame) return points.last().value
        var index = 0
        while (index < points.size - 1 && points[index + 1].frame <= frame) index++
        val from = points[index]
        val to = points[index + 1]
        val span = (to.frame - from.frame).toFloat()
        val t = (frame - from.frame).toFloat() / span
        return interpolate(from.value, to.value, t, from.curveToNext)
    }

    /** Fills [out] with values for frames [startFrame, startFrame + out.size). */
    public fun fill(
        startFrame: Long,
        out: FloatArray,
    ) {
        for (i in out.indices) out[i] = valueAt(startFrame + i)
    }

    private fun interpolate(
        from: Float,
        to: Float,
        t: Float,
        curve: AutomationCurve,
    ): Float =
        when (curve) {
            AutomationCurve.HOLD -> from
            AutomationCurve.LINEAR -> from + (to - from) * t
            AutomationCurve.SMOOTHSTEP -> {
                val smooth = t * t * (3f - 2f * t)
                from + (to - from) * smooth
            }
            AutomationCurve.EXPONENTIAL -> {
                // Exponential approach: fast start, asymptotic arrival.
                val shaped = 1f - kotlin.math.exp(-4f * t)
                val normalizer = 1f - kotlin.math.exp(-4f)
                from + (to - from) * (shaped / normalizer)
            }
        }

    public companion object {
        /** Fade from [from] to [to] over [frames] starting at [startFrame]. */
        public fun fade(
            startFrame: Long,
            frames: Long,
            from: Float,
            to: Float,
            curve: AutomationCurve = AutomationCurve.SMOOTHSTEP,
        ): ParameterAutomation =
            ParameterAutomation(
                listOf(
                    AutomationPoint(startFrame, from, curve),
                    AutomationPoint(startFrame + frames, to),
                ),
            )

        public fun constant(value: Float): ParameterAutomation = ParameterAutomation(listOf(AutomationPoint(0L, value)))
    }
}

/** One node in an [AudioGraph]: transforms a stereo block in place. */
public interface AudioNode {
    public val id: String

    public fun process(
        block: FloatArray,
        startFrame: Long,
        sampleRate: Int,
    )

    public fun reset() {}
}

public class GainNode(
    override val id: String,
    public var gain: Float = 1f,
    public var automation: ParameterAutomation? = null,
) : AudioNode {
    public override fun process(
        block: FloatArray,
        startFrame: Long,
        sampleRate: Int,
    ) {
        val curve = automation
        if (curve == null) {
            StereoBlock.scale(block, gain)
            return
        }
        val frames = block.size / 2
        for (frame in 0 until frames) {
            val value = gain * curve.valueAt(startFrame + frame)
            block[frame * 2] *= value
            block[frame * 2 + 1] *= value
        }
    }
}

/** One-pole lowpass per channel; cutoff may follow automation (occlusion). */
public class LowPassNode(
    override val id: String,
    public var cutoffHz: Float = 18000f,
    public var automation: ParameterAutomation? = null,
) : AudioNode {
    private var stateLeft: Float = 0f
    private var stateRight: Float = 0f

    public override fun process(
        block: FloatArray,
        startFrame: Long,
        sampleRate: Int,
    ) {
        val frames = block.size / 2
        for (frame in 0 until frames) {
            val cutoff = automation?.valueAt(startFrame + frame) ?: cutoffHz
            val coefficient = coefficientFor(cutoff, sampleRate)
            stateLeft += coefficient * (block[frame * 2] - stateLeft)
            stateRight += coefficient * (block[frame * 2 + 1] - stateRight)
            block[frame * 2] = stateLeft
            block[frame * 2 + 1] = stateRight
        }
    }

    public override fun reset() {
        stateLeft = 0f
        stateRight = 0f
    }

    public companion object {
        public fun coefficientFor(
            cutoffHz: Float,
            sampleRate: Int,
        ): Float {
            val clamped = cutoffHz.coerceIn(10f, sampleRate / 2f)
            val x = -2.0 * kotlin.math.PI * clamped / sampleRate
            return (1.0 - kotlin.math.exp(x)).toFloat().coerceIn(0f, 1f)
        }
    }
}

/** Stereo feedback delay (echo) with wet/dry mix, frame-exact. */
public class StereoDelayNode(
    override val id: String,
    public val delayFrames: Int,
    public var feedback: Float = 0.35f,
    public var wetMix: Float = 0.25f,
) : AudioNode {
    init {
        require(delayFrames > 0) { "delayFrames must be positive" }
        require(feedback in 0f..0.95f) { "feedback must be in [0, 0.95]" }
    }

    private val bufferLeft: FloatArray = FloatArray(delayFrames)
    private val bufferRight: FloatArray = FloatArray(delayFrames)
    private var position: Int = 0

    public override fun process(
        block: FloatArray,
        startFrame: Long,
        sampleRate: Int,
    ) {
        val frames = block.size / 2
        for (frame in 0 until frames) {
            val dryLeft = block[frame * 2]
            val dryRight = block[frame * 2 + 1]
            val wetLeft = bufferLeft[position]
            val wetRight = bufferRight[position]
            bufferLeft[position] = dryLeft + wetLeft * feedback
            bufferRight[position] = dryRight + wetRight * feedback
            block[frame * 2] = dryLeft + wetLeft * wetMix
            block[frame * 2 + 1] = dryRight + wetRight * wetMix
            position = (position + 1) % delayFrames
        }
    }

    public override fun reset() {
        bufferLeft.fill(0f)
        bufferRight.fill(0f)
        position = 0
    }
}

/** Soft-clipping limiter ceiling for the master chain. */
public class LimiterNode(
    override val id: String,
    public var ceiling: Float = 0.98f,
) : AudioNode {
    public var clippedSamples: Long = 0L
        private set

    public override fun process(
        block: FloatArray,
        startFrame: Long,
        sampleRate: Int,
    ) {
        for (i in block.indices) {
            val sample = block[i]
            val limited = ceiling * sample / sqrt(ceiling * ceiling + sample * sample)
            if (abs(sample) > ceiling) clippedSamples++
            block[i] = limited
        }
    }

    public override fun reset() {
        clippedSamples = 0L
    }
}

/**
 * Ordered chain of nodes with bypass switches and per-node metering. The
 * graph is a chain (not a general DAG) by design: buses already provide the
 * branching, and a chain keeps render order obvious and deterministic.
 */
public class AudioGraph(
    public val sampleRate: Int = 48000,
) {
    private val nodes: MutableList<AudioNode> = mutableListOf()
    private val bypassed: MutableSet<String> = mutableSetOf()
    private val nodePeaks: MutableMap<String, Float> = mutableMapOf()

    public var framesRendered: Long = 0L
        private set

    public fun addNode(node: AudioNode): AudioNode {
        require(nodes.none { it.id == node.id }) { "duplicate audio node: ${node.id}" }
        nodes.add(node)
        return node
    }

    public fun removeNode(id: String): Boolean {
        bypassed.remove(id)
        nodePeaks.remove(id)
        return nodes.removeAll { it.id == id }
    }

    public fun node(id: String): AudioNode? = nodes.firstOrNull { it.id == id }

    public fun nodeIds(): List<String> = nodes.map { it.id }

    public fun setBypassed(
        id: String,
        bypass: Boolean,
    ) {
        if (bypass) bypassed.add(id) else bypassed.remove(id)
    }

    public fun isBypassed(id: String): Boolean = id in bypassed

    public fun peakOf(id: String): Float = nodePeaks[id] ?: 0f

    /** Processes [block] through every non-bypassed node, in chain order. */
    public fun process(block: FloatArray): FloatArray {
        require(block.size % 2 == 0) { "stereo block must have even length" }
        for (node in nodes) {
            if (node.id in bypassed) continue
            node.process(block, framesRendered, sampleRate)
            nodePeaks[node.id] = max(nodePeaks[node.id] ?: 0f, StereoBlock.peak(block))
        }
        framesRendered += block.size / 2
        return block
    }

    public fun reset() {
        for (node in nodes) node.reset()
        nodePeaks.clear()
        framesRendered = 0L
    }
}

/**
 * HRTF dataset on an azimuth/elevation grid: per direction, ear gains and
 * interaural delays. Bilinear interpolation (azimuth wraps) gives smooth
 * movement; a synthetic dataset is generated from a spherical-head model so
 * the engine ships spatialisation without measured data, and games can load
 * measured grids into the same structure.
 */
public class HrtfDataset(
    public val azimuthSteps: Int,
    public val elevationSteps: Int,
    private val leftGains: FloatArray,
    private val rightGains: FloatArray,
    private val leftDelays: FloatArray,
    private val rightDelays: FloatArray,
) {
    init {
        require(azimuthSteps >= 4) { "azimuthSteps must be >= 4" }
        require(elevationSteps >= 2) { "elevationSteps must be >= 2" }
        val expected = azimuthSteps * elevationSteps
        require(
            leftGains.size == expected &&
                rightGains.size == expected &&
                leftDelays.size == expected &&
                rightDelays.size == expected,
        ) { "HRTF grid arrays must hold azimuthSteps * elevationSteps entries" }
    }

    public data class Sample(
        public val leftGain: Float,
        public val rightGain: Float,
        public val leftDelaySamples: Float,
        public val rightDelaySamples: Float,
    )

    private fun index(
        azimuthIndex: Int,
        elevationIndex: Int,
    ): Int = elevationIndex * azimuthSteps + ((azimuthIndex % azimuthSteps) + azimuthSteps) % azimuthSteps

    /**
     * Interpolated sample for [azimuthDegrees] in [-180, 180) (0 = front,
     * positive = right) and [elevationDegrees] in [-90, 90].
     */
    public fun sample(
        azimuthDegrees: Float,
        elevationDegrees: Float,
    ): Sample {
        val azimuthPosition = (azimuthDegrees + 180f) / 360f * azimuthSteps
        val elevationPosition =
            (elevationDegrees.coerceIn(-90f, 90f) + 90f) / 180f * (elevationSteps - 1)
        val azimuthBase = kotlin.math.floor(azimuthPosition).toInt()
        val elevationBase =
            kotlin.math
                .floor(elevationPosition)
                .toInt()
                .coerceIn(0, elevationSteps - 2)
        val azimuthFraction = azimuthPosition - azimuthBase
        val elevationFraction = (elevationPosition - elevationBase).coerceIn(0f, 1f)

        fun bilinear(values: FloatArray): Float {
            val a00 = values[index(azimuthBase, elevationBase)]
            val a10 = values[index(azimuthBase + 1, elevationBase)]
            val a01 = values[index(azimuthBase, elevationBase + 1)]
            val a11 = values[index(azimuthBase + 1, elevationBase + 1)]
            val top = a00 + (a10 - a00) * azimuthFraction
            val bottom = a01 + (a11 - a01) * azimuthFraction
            return top + (bottom - top) * elevationFraction
        }
        return Sample(
            leftGain = bilinear(leftGains),
            rightGain = bilinear(rightGains),
            leftDelaySamples = bilinear(leftDelays),
            rightDelaySamples = bilinear(rightDelays),
        )
    }

    /** Direction of [source] relative to a listener pose, as azimuth/elevation. */
    public fun sampleFor(
        source: Vec3,
        listener: ListenerPose,
    ): Sample {
        val delta = source - listener.position
        val distance = delta.length()
        if (distance < 1e-4f) return sample(0f, 0f)
        val direction = delta * (1f / distance)
        val forward = listener.forward
        val right = listener.right()
        val up = listener.up
        val azimuth = kotlin.math.atan2(direction.dot(right), direction.dot(forward))
        val elevation = kotlin.math.asin(direction.dot(up).coerceIn(-1f, 1f))
        return sample(
            azimuth * 180f / kotlin.math.PI.toFloat(),
            elevation * 180f / kotlin.math.PI.toFloat(),
        )
    }

    public companion object {
        /**
         * Spherical-head synthetic dataset: Woodworth ITD plus a simple
         * head-shadow gain model with elevation brightness tilt.
         */
        public fun synthetic(
            azimuthSteps: Int = 36,
            elevationSteps: Int = 9,
            sampleRate: Int = 48000,
            headRadiusMeters: Float = 0.0875f,
            speedOfSound: Float = 343f,
        ): HrtfDataset {
            val count = azimuthSteps * elevationSteps
            val leftGains = FloatArray(count)
            val rightGains = FloatArray(count)
            val leftDelays = FloatArray(count)
            val rightDelays = FloatArray(count)
            for (elevationIndex in 0 until elevationSteps) {
                val elevationDegrees = -90f + 180f * elevationIndex / (elevationSteps - 1)
                val elevationRadians = elevationDegrees * kotlin.math.PI.toFloat() / 180f
                for (azimuthIndex in 0 until azimuthSteps) {
                    val azimuthDegrees = -180f + 360f * azimuthIndex / azimuthSteps
                    val azimuthRadians = azimuthDegrees * kotlin.math.PI.toFloat() / 180f
                    val lateral = sin(azimuthRadians) * cos(elevationRadians)
                    val itdSeconds =
                        headRadiusMeters / speedOfSound *
                            (lateral + kotlin.math.asin(lateral.coerceIn(-1f, 1f)))
                    val itdSamples = itdSeconds * sampleRate
                    val shadow = 0.55f
                    val index = elevationIndex * azimuthSteps + azimuthIndex
                    rightGains[index] = (1f - shadow * max(0f, -lateral)) * (0.9f + 0.1f * sin(elevationRadians))
                    leftGains[index] = (1f - shadow * max(0f, lateral)) * (0.9f + 0.1f * sin(elevationRadians))
                    rightDelays[index] = max(0f, -itdSamples)
                    leftDelays[index] = max(0f, itdSamples)
                }
            }
            return HrtfDataset(azimuthSteps, elevationSteps, leftGains, rightGains, leftDelays, rightDelays)
        }
    }
}

/**
 * Renders a mono source through an [HrtfDataset] with fractional-delay ear
 * lines. When the direction changes, gains crossfade over the block instead
 * of stepping, so moving sources do not click.
 */
public class HrtfRenderer(
    public val dataset: HrtfDataset,
    public val sampleRate: Int = 48000,
) {
    private val leftDelay = FractionalDelay(2048)
    private val rightDelay = FractionalDelay(2048)
    private var previous: HrtfDataset.Sample? = null

    public fun render(
        mono: FloatArray,
        azimuthDegrees: Float,
        elevationDegrees: Float,
        gain: Float = 1f,
    ): FloatArray {
        val target = dataset.sample(azimuthDegrees, elevationDegrees)
        val from = previous ?: target
        val out = FloatArray(mono.size * 2)
        for (frame in mono.indices) {
            val t = if (mono.isEmpty()) 1f else (frame + 1).toFloat() / mono.size
            val leftGain = from.leftGain + (target.leftGain - from.leftGain) * t
            val rightGain = from.rightGain + (target.rightGain - from.rightGain) * t
            val leftDelaySamples = from.leftDelaySamples + (target.leftDelaySamples - from.leftDelaySamples) * t
            val rightDelaySamples = from.rightDelaySamples + (target.rightDelaySamples - from.rightDelaySamples) * t
            leftDelay.write(mono[frame])
            rightDelay.write(mono[frame])
            out[frame * 2] = leftDelay.read(leftDelaySamples) * leftGain * gain
            out[frame * 2 + 1] = rightDelay.read(rightDelaySamples) * rightGain * gain
        }
        previous = target
        return out
    }

    public fun reset() {
        leftDelay.clear()
        rightDelay.clear()
        previous = null
    }
}

/**
 * Room/portal occlusion graph: sound travels listener room -> portals ->
 * source room; each portal adds attenuation and lowpass. The cheapest path
 * (Dijkstra over attenuation) determines how muffled a source is, which
 * handles "through the doorway" correctly where a single raycast cannot.
 */
public class PortalOcclusionGraph {
    public data class Portal(
        public val fromRoom: String,
        public val toRoom: String,
        public val attenuation: Float,
        public val lowPassHz: Float,
        public val openFraction: Float = 1f,
    ) {
        init {
            require(attenuation in 0f..1f) { "portal attenuation must be in [0, 1]" }
            require(openFraction in 0f..1f) { "openFraction must be in [0, 1]" }
        }

        /** Effective gain through this portal given how open it is. */
        public fun effectiveGain(): Float = attenuation + (1f - attenuation) * openFraction
    }

    public data class OcclusionResult(
        public val gain: Float,
        public val lowPassHz: Float,
        public val path: List<String>,
        public val occluded: Boolean,
    )

    private val rooms: MutableSet<String> = mutableSetOf()
    private val portals: MutableList<Portal> = mutableListOf()

    public fun addRoom(room: String) {
        require(room.isNotBlank()) { "room must not be blank" }
        rooms.add(room)
    }

    public fun addPortal(portal: Portal) {
        addRoom(portal.fromRoom)
        addRoom(portal.toRoom)
        portals.add(portal)
    }

    public fun setPortalOpen(
        fromRoom: String,
        toRoom: String,
        openFraction: Float,
    ): Boolean {
        val index =
            portals.indexOfFirst {
                (it.fromRoom == fromRoom && it.toRoom == toRoom) ||
                    (it.fromRoom == toRoom && it.toRoom == fromRoom)
            }
        if (index < 0) return false
        portals[index] = portals[index].copy(openFraction = openFraction.coerceIn(0f, 1f))
        return true
    }

    public fun roomCount(): Int = rooms.size

    public fun portalCount(): Int = portals.size

    /**
     * Best (least attenuated) path from [listenerRoom] to [sourceRoom].
     * Same room is unoccluded; unreachable rooms are fully occluded.
     */
    public fun occlusion(
        listenerRoom: String,
        sourceRoom: String,
    ): OcclusionResult {
        if (listenerRoom == sourceRoom) {
            return OcclusionResult(1f, 20000f, listOf(listenerRoom), occluded = false)
        }
        // Dijkstra maximising gain (equivalently minimising -ln gain).
        val bestGain = mutableMapOf(listenerRoom to 1f)
        val bestLowPass = mutableMapOf(listenerRoom to 20000f)
        val cameFrom = mutableMapOf<String, String>()
        val visited = mutableSetOf<String>()
        while (true) {
            val current =
                bestGain.entries
                    .filter { it.key !in visited }
                    .maxByOrNull { it.value }
                    ?.key
                    ?: break
            if (current == sourceRoom) break
            visited.add(current)
            for (portal in portals) {
                val next =
                    when (current) {
                        portal.fromRoom -> portal.toRoom
                        portal.toRoom -> portal.fromRoom
                        else -> continue
                    }
                val gain = bestGain.getValue(current) * portal.effectiveGain()
                if (gain > (bestGain[next] ?: 0f)) {
                    bestGain[next] = gain
                    bestLowPass[next] = min(bestLowPass.getValue(current), portal.lowPassHz)
                    cameFrom[next] = current
                }
            }
        }
        val gain =
            bestGain[sourceRoom]
                ?: return OcclusionResult(0f, 200f, emptyList(), occluded = true)
        val path = mutableListOf(sourceRoom)
        var cursor = sourceRoom
        while (cursor != listenerRoom) {
            cursor = cameFrom[cursor] ?: break
            path.add(cursor)
        }
        return OcclusionResult(
            gain = gain,
            lowPassHz = bestLowPass[sourceRoom] ?: 20000f,
            path = path.reversed(),
            occluded = gain < 0.999f,
        )
    }
}

/**
 * Adaptive-music stingers: short musical hits (combat start, puzzle solved)
 * quantised to the next beat or bar so they land musically instead of
 * immediately. Requests queue deterministically; [advance] reports which
 * stingers fire at each beat.
 */
public class StingerScheduler(
    public val beatsPerBar: Int = 4,
) {
    init {
        require(beatsPerBar > 0) { "beatsPerBar must be positive" }
    }

    public enum class Quantize { IMMEDIATE, NEXT_BEAT, NEXT_BAR }

    public data class ScheduledStinger(
        public val id: String,
        public val fireAtBeat: Long,
        public val priority: Int,
    )

    private val pending: MutableList<ScheduledStinger> = mutableListOf()

    public var currentBeat: Long = 0L
        private set

    public val pendingCount: Int get() = pending.size

    public fun request(
        id: String,
        quantize: Quantize = Quantize.NEXT_BAR,
        priority: Int = 0,
    ): Long {
        require(id.isNotBlank()) { "stinger id must not be blank" }
        val fireAt =
            when (quantize) {
                Quantize.IMMEDIATE -> currentBeat
                Quantize.NEXT_BEAT -> currentBeat + 1L
                Quantize.NEXT_BAR -> (currentBeat / beatsPerBar + 1L) * beatsPerBar
            }
        pending.removeAll { it.id == id }
        pending.add(ScheduledStinger(id, fireAt, priority))
        return fireAt
    }

    public fun cancel(id: String): Boolean = pending.removeAll { it.id == id }

    /** Advances the beat clock; returns stingers firing, priority first. */
    public fun advanceToBeat(beat: Long): List<ScheduledStinger> {
        require(beat >= currentBeat) { "beat clock cannot go backwards" }
        currentBeat = beat
        val firing =
            pending
                .filter { it.fireAtBeat <= beat }
                .sortedWith(
                    compareBy<ScheduledStinger>({ it.fireAtBeat }, { -it.priority }, { it.id }),
                )
        pending.removeAll(firing.toSet())
        return firing
    }

    public fun advanceBeats(count: Long): List<ScheduledStinger> = advanceToBeat(currentBeat + count)

    public fun pending(): List<ScheduledStinger> = pending.sortedWith(compareBy<ScheduledStinger>({ it.fireAtBeat }, { it.id }))
}

/**
 * Chunked streaming source with loop points and crossfade: music and
 * ambience stream in blocks from a decoder callback instead of loading whole
 * files. The reader pulls frames; loop crossfade blends the tail into the
 * head so loops do not click. Underruns produce silence and are counted.
 */
public class ChunkedStreamSource(
    public val totalFrames: Long,
    public val chunkFrames: Int = 4096,
    private val decodeChunk: (startFrame: Long, frames: Int) -> FloatArray,
) {
    init {
        require(totalFrames > 0L) { "totalFrames must be positive" }
        require(chunkFrames > 0) { "chunkFrames must be positive" }
    }

    public var loopStartFrame: Long = 0L
        private set

    public var loopEndFrame: Long = totalFrames
        private set

    public var looping: Boolean = false

    public var crossfadeFrames: Int = 0

    public var positionFrames: Long = 0L
        private set

    public var underrunFrames: Long = 0L
        private set

    public var chunksDecoded: Long = 0L
        private set

    private var cachedChunkStart: Long = -1L
    private var cachedChunk: FloatArray = FloatArray(0)

    public fun setLoopPoints(
        startFrame: Long,
        endFrame: Long,
    ) {
        require(startFrame in 0 until totalFrames) { "loop start out of range" }
        require(endFrame in (startFrame + 1)..totalFrames) { "loop end out of range" }
        loopStartFrame = startFrame
        loopEndFrame = endFrame
    }

    public fun seek(frame: Long) {
        positionFrames = frame.coerceIn(0L, totalFrames)
        cachedChunkStart = -1L
    }

    public val isFinished: Boolean get() = !looping && positionFrames >= totalFrames

    private fun sampleAt(frame: Long): Float {
        val chunkStart = frame / chunkFrames * chunkFrames
        if (chunkStart != cachedChunkStart) {
            val frames = min(chunkFrames.toLong(), totalFrames - chunkStart).toInt()
            cachedChunk = decodeChunk(chunkStart, frames)
            cachedChunkStart = chunkStart
            chunksDecoded++
        }
        val offset = (frame - chunkStart).toInt()
        return if (offset in cachedChunk.indices) cachedChunk[offset] else 0f
    }

    /**
     * Pulls [frames] mono samples, wrapping at the loop point when looping.
     * Inside the crossfade region before the loop end, the loop head is
     * blended in with equal-power gains.
     */
    public fun pull(frames: Int): FloatArray {
        require(frames >= 0) { "frames must not be negative" }
        val out = FloatArray(frames)
        for (i in 0 until frames) {
            if (positionFrames >= loopEndFrame) {
                if (looping) {
                    positionFrames = loopStartFrame
                } else if (positionFrames >= totalFrames) {
                    underrunFrames++
                    continue
                }
            }
            var sample = sampleAt(positionFrames)
            val fade = crossfadeFrames
            if (looping && fade > 0) {
                val framesToLoopEnd = loopEndFrame - positionFrames
                if (framesToLoopEnd in 1..fade.toLong()) {
                    val t = 1f - framesToLoopEnd.toFloat() / fade
                    val headFrame = loopStartFrame + (fade - framesToLoopEnd)
                    if (headFrame < loopEndFrame) {
                        val head = sampleAt(headFrame)
                        val tailGain = cos(t * kotlin.math.PI.toFloat() / 2f)
                        val headGain = sin(t * kotlin.math.PI.toFloat() / 2f)
                        sample = sample * tailGain + head * headGain
                    }
                }
            }
            out[i] = sample
            positionFrames++
        }
        return out
    }

    /** Prefetch planner: chunk indices that should be decoded ahead. */
    public fun chunksToPrefetch(aheadFrames: Long): List<Long> {
        val first = positionFrames / chunkFrames
        val last = min(totalFrames - 1L, positionFrames + aheadFrames) / chunkFrames
        if (last < first) return emptyList()
        return (first..last).toList()
    }
}
