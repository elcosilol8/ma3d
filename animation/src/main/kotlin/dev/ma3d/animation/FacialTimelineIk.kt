package dev.ma3d.animation

import dev.ma3d.math.Quat
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Facial blendshapes with lip-sync and procedural eyes, cinematic timelines,
 * and multi-effector IK (hands/feet/head solved together by priority).
 */

/** Standard facial blendshape channels (ARKit-style subset). */
public enum class Blendshape {
    BROW_DOWN_LEFT,
    BROW_DOWN_RIGHT,
    BROW_INNER_UP,
    BROW_OUTER_UP_LEFT,
    BROW_OUTER_UP_RIGHT,
    EYE_BLINK_LEFT,
    EYE_BLINK_RIGHT,
    EYE_LOOK_DOWN,
    EYE_LOOK_UP,
    JAW_OPEN,
    JAW_FORWARD,
    MOUTH_SMILE_LEFT,
    MOUTH_SMILE_RIGHT,
    MOUTH_FROWN_LEFT,
    MOUTH_FROWN_RIGHT,
    MOUTH_PUCKER,
    MOUTH_FUNNEL,
    MOUTH_CLOSE,
    CHEEK_PUFF,
    NOSE_SNEER_LEFT,
    NOSE_SNEER_RIGHT,
}

/** A set of blendshape weights in [0, 1]. */
public class FacialPose(
    weights: Map<Blendshape, Float> = emptyMap(),
) {
    private val weights: MutableMap<Blendshape, Float> =
        weights.mapValues { it.value.coerceIn(0f, 1f) }.toMutableMap()

    public operator fun get(shape: Blendshape): Float = weights[shape] ?: 0f

    public operator fun set(
        shape: Blendshape,
        value: Float,
    ) {
        weights[shape] = value.coerceIn(0f, 1f)
    }

    public fun weights(): Map<Blendshape, Float> = weights.toMap()

    public fun blend(
        other: FacialPose,
        weight: Float,
    ): FacialPose {
        val w = weight.coerceIn(0f, 1f)
        val result = FacialPose()
        for (shape in Blendshape.entries) {
            val value = this[shape] + (other[shape] - this[shape]) * w
            if (value > 0.0001f) result[shape] = value
        }
        return result
    }

    /** Additive layering (expression + blink + lip-sync), clamped. */
    public fun add(other: FacialPose): FacialPose {
        val result = FacialPose(weights)
        for ((shape, value) in other.weights) {
            result[shape] = result[shape] + value
        }
        return result
    }

    public fun scaled(factor: Float): FacialPose {
        val result = FacialPose()
        for ((shape, value) in weights) result[shape] = value * factor
        return result
    }

    public companion object {
        public fun neutral(): FacialPose = FacialPose()

        public fun happy(intensity: Float = 1f): FacialPose =
            FacialPose(
                mapOf(
                    Blendshape.MOUTH_SMILE_LEFT to intensity,
                    Blendshape.MOUTH_SMILE_RIGHT to intensity,
                    Blendshape.BROW_OUTER_UP_LEFT to intensity * 0.4f,
                    Blendshape.BROW_OUTER_UP_RIGHT to intensity * 0.4f,
                    Blendshape.CHEEK_PUFF to intensity * 0.2f,
                ),
            )

        public fun angry(intensity: Float = 1f): FacialPose =
            FacialPose(
                mapOf(
                    Blendshape.BROW_DOWN_LEFT to intensity,
                    Blendshape.BROW_DOWN_RIGHT to intensity,
                    Blendshape.MOUTH_FROWN_LEFT to intensity * 0.7f,
                    Blendshape.MOUTH_FROWN_RIGHT to intensity * 0.7f,
                    Blendshape.NOSE_SNEER_LEFT to intensity * 0.5f,
                    Blendshape.NOSE_SNEER_RIGHT to intensity * 0.5f,
                    Blendshape.JAW_FORWARD to intensity * 0.3f,
                ),
            )

        public fun sad(intensity: Float = 1f): FacialPose =
            FacialPose(
                mapOf(
                    Blendshape.BROW_INNER_UP to intensity,
                    Blendshape.MOUTH_FROWN_LEFT to intensity,
                    Blendshape.MOUTH_FROWN_RIGHT to intensity,
                    Blendshape.EYE_LOOK_DOWN to intensity * 0.5f,
                ),
            )

        public fun surprised(intensity: Float = 1f): FacialPose =
            FacialPose(
                mapOf(
                    Blendshape.BROW_OUTER_UP_LEFT to intensity,
                    Blendshape.BROW_OUTER_UP_RIGHT to intensity,
                    Blendshape.BROW_INNER_UP to intensity * 0.6f,
                    Blendshape.JAW_OPEN to intensity * 0.6f,
                    Blendshape.EYE_LOOK_UP to intensity * 0.3f,
                ),
            )

        public fun blink(amount: Float = 1f): FacialPose =
            FacialPose(
                mapOf(
                    Blendshape.EYE_BLINK_LEFT to amount,
                    Blendshape.EYE_BLINK_RIGHT to amount,
                ),
            )
    }
}

/** Visemes (mouth shapes) for lip-sync. */
public enum class Viseme {
    SILENCE,
    PP,
    FF,
    TH,
    DD,
    KK,
    CH,
    SS,
    NN,
    RR,
    AA,
    EE,
    IH,
    OH,
    OU,
}

/** One timed viseme in a lip-sync track. */
public data class VisemeKey(
    public val timeSeconds: Float,
    public val viseme: Viseme,
    public val weight: Float = 1f,
) {
    init {
        require(timeSeconds >= 0f && weight in 0f..1f) { "viseme key invalid" }
    }
}

/**
 * Lip-sync: converts viseme timelines (from TTS/phoneme alignment) into
 * blendshape poses with coarticulation smoothing, plus procedural blinking
 * and micro eye movement so faces never look frozen.
 */
public class LipSync(
    keys: List<VisemeKey>,
    /** How far ahead/behind a viseme influences the mouth (seconds). */
    public val coarticulationWindow: Float = 0.12f,
) {
    init {
        require(coarticulationWindow > 0f) { "coarticulationWindow must be > 0" }
        require(keys.zipWithNext().all { (a, b) -> a.timeSeconds <= b.timeSeconds }) {
            "viseme keys must be sorted by time"
        }
    }

    private val keys: List<VisemeKey> = keys.toList()

    public val durationSeconds: Float get() = keys.lastOrNull()?.timeSeconds ?: 0f

    /** Mouth pose at [timeSeconds], blending neighbouring visemes. */
    public fun poseAt(timeSeconds: Float): FacialPose {
        var result = FacialPose.neutral()
        var totalWeight = 0f
        for (key in keys) {
            val distance = abs(key.timeSeconds - timeSeconds)
            if (distance > coarticulationWindow) continue
            val influence = (1f - distance / coarticulationWindow) * key.weight
            if (influence <= 0f) continue
            result = result.add(visemePose(key.viseme).scaled(influence))
            totalWeight += influence
        }
        return if (totalWeight > 1f) result.scaled(1f / totalWeight) else result
    }

    public companion object {
        /** Blendshape recipe per viseme. */
        public fun visemePose(viseme: Viseme): FacialPose =
            when (viseme) {
                Viseme.SILENCE -> FacialPose.neutral()
                Viseme.PP -> FacialPose(mapOf(Blendshape.MOUTH_CLOSE to 1f))
                Viseme.FF ->
                    FacialPose(
                        mapOf(
                            Blendshape.MOUTH_FUNNEL to 0.4f,
                            Blendshape.JAW_OPEN to 0.15f,
                        ),
                    )
                Viseme.TH -> FacialPose(mapOf(Blendshape.JAW_OPEN to 0.3f))
                Viseme.DD -> FacialPose(mapOf(Blendshape.JAW_OPEN to 0.35f))
                Viseme.KK -> FacialPose(mapOf(Blendshape.JAW_OPEN to 0.45f))
                Viseme.CH ->
                    FacialPose(
                        mapOf(
                            Blendshape.MOUTH_PUCKER to 0.6f,
                            Blendshape.JAW_OPEN to 0.2f,
                        ),
                    )
                Viseme.SS ->
                    FacialPose(
                        mapOf(
                            Blendshape.MOUTH_SMILE_LEFT to 0.3f,
                            Blendshape.MOUTH_SMILE_RIGHT to 0.3f,
                            Blendshape.JAW_OPEN to 0.1f,
                        ),
                    )
                Viseme.NN -> FacialPose(mapOf(Blendshape.JAW_OPEN to 0.25f))
                Viseme.RR ->
                    FacialPose(
                        mapOf(
                            Blendshape.MOUTH_PUCKER to 0.4f,
                            Blendshape.JAW_OPEN to 0.3f,
                        ),
                    )
                Viseme.AA -> FacialPose(mapOf(Blendshape.JAW_OPEN to 0.9f))
                Viseme.EE ->
                    FacialPose(
                        mapOf(
                            Blendshape.MOUTH_SMILE_LEFT to 0.7f,
                            Blendshape.MOUTH_SMILE_RIGHT to 0.7f,
                            Blendshape.JAW_OPEN to 0.25f,
                        ),
                    )
                Viseme.IH ->
                    FacialPose(
                        mapOf(
                            Blendshape.MOUTH_SMILE_LEFT to 0.4f,
                            Blendshape.MOUTH_SMILE_RIGHT to 0.4f,
                            Blendshape.JAW_OPEN to 0.3f,
                        ),
                    )
                Viseme.OH ->
                    FacialPose(
                        mapOf(
                            Blendshape.MOUTH_FUNNEL to 0.8f,
                            Blendshape.JAW_OPEN to 0.5f,
                        ),
                    )
                Viseme.OU ->
                    FacialPose(
                        mapOf(
                            Blendshape.MOUTH_PUCKER to 0.9f,
                            Blendshape.JAW_OPEN to 0.2f,
                        ),
                    )
            }

        /** Rough phoneme-to-viseme mapping for simple TTS pipelines. */
        public fun visemeForPhoneme(phoneme: String): Viseme =
            when (phoneme.lowercase()) {
                "p", "b", "m" -> Viseme.PP
                "f", "v" -> Viseme.FF
                "th", "dh" -> Viseme.TH
                "t", "d" -> Viseme.DD
                "k", "g" -> Viseme.KK
                "ch", "jh", "sh", "zh" -> Viseme.CH
                "s", "z" -> Viseme.SS
                "n", "ng", "l" -> Viseme.NN
                "r" -> Viseme.RR
                "aa", "ae", "ah", "ao", "aw", "ay" -> Viseme.AA
                "eh", "ey", "iy" -> Viseme.EE
                "ih" -> Viseme.IH
                "ow", "oy" -> Viseme.OH
                "uh", "uw", "w" -> Viseme.OU
                else -> Viseme.SILENCE
            }
    }
}

/** Procedural blinking and eye micro-movement. */
public class EyeAnimator(
    public val blinkIntervalSeconds: Float = 3.5f,
    public val blinkDurationSeconds: Float = 0.18f,
) {
    init {
        require(blinkIntervalSeconds > 0f && blinkDurationSeconds > 0f) { "eye timings must be > 0" }
    }

    private var timeSinceBlink: Float = 0f
    private var blinkProgress: Float = -1f
    private var nextBlinkIn: Float = blinkIntervalSeconds
    private var saccadeTimer: Float = 0f
    public var lookOffset: Vec3 = Vec3.ZERO
        private set

    /** Advances; returns the eye layer to add over expression/lip-sync. */
    public fun update(
        dt: Float,
        random01: () -> Float,
    ): FacialPose {
        require(dt > 0f) { "dt must be > 0" }
        timeSinceBlink += dt
        if (blinkProgress < 0f && timeSinceBlink >= nextBlinkIn) {
            blinkProgress = 0f
            timeSinceBlink = 0f
            nextBlinkIn = blinkIntervalSeconds * (0.6f + random01() * 0.9f)
        }
        var blinkAmount = 0f
        if (blinkProgress >= 0f) {
            blinkProgress += dt / blinkDurationSeconds
            blinkAmount = sin(min(1f, blinkProgress) * ProceduralLocomotion.PI_F)
            if (blinkProgress >= 1f) blinkProgress = -1f
        }
        saccadeTimer -= dt
        if (saccadeTimer <= 0f) {
            saccadeTimer = 0.4f + random01() * 1.6f
            lookOffset =
                Vec3(
                    (random01() - 0.5f) * 0.2f,
                    (random01() - 0.5f) * 0.12f,
                    0f,
                )
        }
        val pose = FacialPose.blink(blinkAmount)
        if (lookOffset.y > 0.01f) pose[Blendshape.EYE_LOOK_UP] = lookOffset.y * 3f
        if (lookOffset.y < -0.01f) pose[Blendshape.EYE_LOOK_DOWN] = -lookOffset.y * 3f
        return pose
    }

    public fun forceBlink() {
        if (blinkProgress < 0f) blinkProgress = 0f
    }
}

/** Track kinds on a cinematic timeline. */
public enum class TimelineTrackKind {
    ANIMATION,
    CAMERA,
    EVENT,
    FADE,
    AUDIO,
}

/** One clip/event placed on a timeline track. */
public data class TimelineClip(
    public val id: String,
    public val track: TimelineTrackKind,
    public val startSeconds: Float,
    public val durationSeconds: Float,
    /** Animation clip name, camera shot id, event name, audio id... */
    public val assetId: String,
    /** Blend-in duration for animation/camera clips. */
    public val blendInSeconds: Float = 0f,
    public val payload: Map<String, String> = emptyMap(),
) {
    init {
        require(id.isNotBlank() && assetId.isNotBlank()) { "timeline clip ids must not be blank" }
        require(startSeconds >= 0f && durationSeconds > 0f) { "timeline clip timing invalid" }
        require(blendInSeconds >= 0f) { "blendInSeconds must be >= 0" }
    }

    public val endSeconds: Float get() = startSeconds + durationSeconds

    public fun isActiveAt(timeSeconds: Float): Boolean = timeSeconds >= startSeconds && timeSeconds < endSeconds

    /** Blend weight at a time (ramps in over blendInSeconds). */
    public fun weightAt(timeSeconds: Float): Float {
        if (!isActiveAt(timeSeconds)) return 0f
        if (blendInSeconds <= 0f) return 1f
        return min(1f, (timeSeconds - startSeconds) / blendInSeconds)
    }
}

/** Events fired while playing a timeline. */
public sealed interface TimelineEvent {
    public data class ClipStarted(
        public val clip: TimelineClip,
    ) : TimelineEvent

    public data class ClipEnded(
        public val clip: TimelineClip,
    ) : TimelineEvent

    public data class MarkerReached(
        public val name: String,
        public val timeSeconds: Float,
    ) : TimelineEvent

    public data class Finished(
        public val skipped: Boolean,
    ) : TimelineEvent
}

/**
 * Cinematic timeline: parallel tracks of clips, markers, scrubbing,
 * skipping and event emission. Playback is deterministic given dt steps;
 * seeking re-derives active clips without firing stale events.
 */
public class CinematicTimeline(
    clips: List<TimelineClip>,
    markers: Map<String, Float> = emptyMap(),
) {
    init {
        require(clips.isNotEmpty()) { "timeline needs clips" }
    }

    public val clips: List<TimelineClip> = clips.sortedBy { it.startSeconds }
    public val markers: Map<String, Float> = markers.toMap()
    public val durationSeconds: Float = clips.maxOf { it.endSeconds }

    public var timeSeconds: Float = 0f
        private set
    public var playing: Boolean = false
        private set
    public var playbackSpeed: Float = 1f
        set(value) {
            require(value > 0f) { "playbackSpeed must be > 0" }
            field = value
        }

    private val firedMarkers = HashSet<String>()
    private var activeClipIds: Set<String> = emptySet()

    public val isFinished: Boolean get() = timeSeconds >= durationSeconds

    public fun play() {
        if (!isFinished) playing = true
    }

    public fun pause() {
        playing = false
    }

    /** Seeks without firing events; active set is recomputed. */
    public fun seek(timeSeconds: Float) {
        this.timeSeconds = timeSeconds.coerceIn(0f, durationSeconds)
        activeClipIds = activeClips().map { it.id }.toSet()
        firedMarkers.clear()
        for ((name, markerTime) in markers) {
            if (markerTime <= this.timeSeconds) firedMarkers += name
        }
    }

    /** Skips to the end, firing only Finished (cutscene skip button). */
    public fun skip(): List<TimelineEvent> {
        timeSeconds = durationSeconds
        playing = false
        activeClipIds = emptySet()
        return listOf(TimelineEvent.Finished(skipped = true))
    }

    public fun activeClips(track: TimelineTrackKind? = null): List<TimelineClip> =
        clips.filter { it.isActiveAt(timeSeconds) && (track == null || it.track == track) }

    /** Dominant animation clip and weight at the playhead. */
    public fun animationState(): Pair<TimelineClip, Float>? {
        val active = activeClips(TimelineTrackKind.ANIMATION)
        val clip = active.maxByOrNull { it.weightAt(timeSeconds) } ?: return null
        return clip to clip.weightAt(timeSeconds)
    }

    /** Fade-to-black amount from FADE clips (0 clear, 1 black). */
    public fun fadeAmount(): Float {
        val fade = activeClips(TimelineTrackKind.FADE).firstOrNull() ?: return 0f
        val progress = (timeSeconds - fade.startSeconds) / fade.durationSeconds
        val direction = fade.payload["direction"] ?: "out"
        return if (direction == "in") 1f - progress else progress
    }

    /** Advances playback; returns events fired this step. */
    public fun update(dt: Float): List<TimelineEvent> {
        require(dt.isFinite() && dt > 0f) { "dt must be positive and finite" }
        if (!playing || isFinished) return emptyList()
        val previousTime = timeSeconds
        timeSeconds = min(durationSeconds, timeSeconds + dt * playbackSpeed)
        val events = mutableListOf<TimelineEvent>()
        val nowActive = activeClips().map { it.id }.toSet()
        for (clip in clips) {
            if (clip.id in nowActive && clip.id !in activeClipIds) {
                events += TimelineEvent.ClipStarted(clip)
            }
            if (clip.id in activeClipIds && clip.id !in nowActive) {
                events += TimelineEvent.ClipEnded(clip)
            }
            // Event clips fire when the playhead crosses their start.
            if (clip.track == TimelineTrackKind.EVENT &&
                previousTime < clip.startSeconds &&
                timeSeconds >= clip.startSeconds
            ) {
                events += TimelineEvent.MarkerReached(clip.assetId, clip.startSeconds)
            }
        }
        activeClipIds = nowActive
        for ((name, markerTime) in markers) {
            if (name !in firedMarkers && previousTime < markerTime && timeSeconds >= markerTime) {
                firedMarkers += name
                events += TimelineEvent.MarkerReached(name, markerTime)
            }
        }
        if (isFinished) {
            playing = false
            events += TimelineEvent.Finished(skipped = false)
        }
        return events
    }

    public fun reset() {
        seek(0f)
        playing = false
        firedMarkers.clear()
        activeClipIds = emptySet()
    }
}

/** One end-effector goal for multi-effector IK. */
public data class IkEffector(
    public val name: String,
    /** Joint chain positions root..end (world space). */
    public val chain: List<Vec3>,
    public val target: Vec3,
    /** Higher priority effectors win conflicts over shared joints. */
    public val priority: Int = 0,
    /** 0..1 how strongly to pull toward the target. */
    public val weight: Float = 1f,
) {
    init {
        require(name.isNotBlank()) { "effector name must not be blank" }
        require(chain.size >= 2) { "effector chain needs at least 2 joints" }
        require(weight in 0f..1f) { "effector weight must be in [0, 1]" }
    }
}

/** Result of a multi-effector solve. */
public data class MultiIkResult(
    /** Solved joint positions per effector name. */
    public val chains: Map<String, List<Vec3>>,
    /** Distance from each end effector to its target after solving. */
    public val errors: Map<String, Float>,
    public val iterationsUsed: Int,
)

/**
 * Multi-effector IK: solves several chains (both hands, feet, head) in
 * priority order with FABRIK, iterating so lower-priority chains adapt to
 * higher-priority ones. Includes a pelvis adjustment helper that shifts the
 * root so feet can reach the ground without leg hyperextension.
 */
public object MultiEffectorIk {
    public fun solve(
        effectors: List<IkEffector>,
        iterations: Int = 8,
        tolerance: Float = 0.005f,
    ): MultiIkResult {
        require(iterations >= 1 && tolerance > 0f) { "iterations/tolerance invalid" }
        val ordered = effectors.sortedByDescending { it.priority }
        val chains = LinkedHashMap<String, List<Vec3>>()
        for (effector in ordered) chains[effector.name] = effector.chain
        var iterationsUsed = 0
        for (iteration in 0 until iterations) {
            iterationsUsed++
            var maxError = 0f
            for (effector in ordered) {
                val current = chains.getValue(effector.name)
                val blendedTarget = current.last().lerp(effector.target, effector.weight)
                val solved = Ik.fabrik(current, blendedTarget, maxIterations = 10, tolerance = tolerance)
                chains[effector.name] = solved
                maxError = max(maxError, solved.last().distanceTo(effector.target))
            }
            if (maxError <= tolerance) break
        }
        val errors =
            ordered.associate { effector ->
                effector.name to chains.getValue(effector.name).last().distanceTo(effector.target)
            }
        return MultiIkResult(chains, errors, iterationsUsed)
    }

    /**
     * Pelvis height adjustment so both feet reach their targets: if either
     * leg would hyperextend, lower the pelvis by the shortfall (clamped).
     */
    public fun pelvisAdjustment(
        pelvisPosition: Vec3,
        leftFootTarget: Vec3,
        rightFootTarget: Vec3,
        legLength: Float,
        maxDrop: Float = 0.4f,
    ): Vec3 {
        require(legLength > 0f && maxDrop >= 0f) { "legLength/maxDrop invalid" }
        val leftDistance = pelvisPosition.distanceTo(leftFootTarget)
        val rightDistance = pelvisPosition.distanceTo(rightFootTarget)
        val shortfall = max(leftDistance, rightDistance) - legLength
        if (shortfall <= 0f) return pelvisPosition
        val drop = min(maxDrop, shortfall)
        return Vec3(pelvisPosition.x, pelvisPosition.y - drop, pelvisPosition.z)
    }

    /**
     * Two-bone IK with pole vector (knees/elbows): returns joint positions
     * for root, middle (pushed toward [pole]) and end.
     */
    public fun twoBoneWithPole(
        root: Vec3,
        target: Vec3,
        upperLength: Float,
        lowerLength: Float,
        pole: Vec3,
    ): List<Vec3> {
        require(upperLength > 0f && lowerLength > 0f) { "bone lengths must be > 0" }
        val toTarget = target - root
        val distance = min(toTarget.length(), upperLength + lowerLength - 1e-4f)
        val direction =
            if (toTarget.lengthSquared() > 1e-12f) toTarget.normalized() else Vec3.FORWARD
        val end = root + direction * distance
        // Law of cosines for the middle joint along the root->end axis.
        val along =
            (upperLength * upperLength - lowerLength * lowerLength + distance * distance) /
                (2f * max(distance, 1e-6f))
        val height = sqrt(max(0f, upperLength * upperLength - along * along))
        var poleDirection = pole - (root + direction * along)
        poleDirection -= direction * poleDirection.dot(direction)
        val bendDirection =
            if (poleDirection.lengthSquared() > 1e-12f) {
                poleDirection.normalized()
            } else {
                Ik.perpendicular(direction)
            }
        val middle = root + direction * along + bendDirection * height
        return listOf(root, middle, end)
    }

    /** Head look-at with neck sharing: splits rotation between two joints. */
    public fun lookAtChain(
        headPosition: Vec3,
        target: Vec3,
        currentForward: Vec3,
        maxAngleRadians: Float = 1.2f,
        neckShare: Float = 0.4f,
    ): Pair<Quat, Quat> {
        require(maxAngleRadians > 0f && neckShare in 0f..1f) { "look-at parameters invalid" }
        val toTarget = target - headPosition
        if (toTarget.lengthSquared() < 1e-12f) return Quat.IDENTITY to Quat.IDENTITY
        val desired = toTarget.normalized()
        val forward = currentForward.normalized()
        val angle = Ik.angleBetween(forward, desired)
        val clampedAngle = min(angle, maxAngleRadians)
        val axisRaw = forward.cross(desired)
        val axis =
            if (axisRaw.lengthSquared() < 1e-12f) {
                // Antiparallel: pick any perpendicular axis to turn around.
                if (angle < 1e-6f) return Quat.IDENTITY to Quat.IDENTITY
                Ik.perpendicular(forward)
            } else {
                axisRaw.normalized()
            }
        val neck = Quat.axisAngle(axis, clampedAngle * neckShare)
        val head = Quat.axisAngle(axis, clampedAngle * (1f - neckShare))
        return neck to head
    }

    /** Yaw of a direction in degrees, for turn-in-place decisions. */
    public fun yawDegrees(direction: Vec3): Float = atan2(direction.x, -direction.z) * 180f / ProceduralLocomotion.PI_F

    /** True when the character should turn in place rather than strafe. */
    public fun needsTurnInPlace(
        currentFacing: Vec3,
        desiredFacing: Vec3,
        thresholdDegrees: Float = 60f,
    ): Boolean {
        val angle =
            Ik.angleBetween(
                Vec3(currentFacing.x, 0f, currentFacing.z),
                Vec3(desiredFacing.x, 0f, desiredFacing.z),
            )
        return angle * 180f / ProceduralLocomotion.PI_F > thresholdDegrees
    }
}
