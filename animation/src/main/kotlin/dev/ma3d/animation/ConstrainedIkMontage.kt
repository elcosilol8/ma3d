package dev.ma3d.animation

import dev.ma3d.math.Quat
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sin

/**
 * Constrained full-chain IK and montage playback.
 *
 * [Ik.fabrik]/[Ik.ccd] solve unconstrained chains. Real limbs have hinge
 * knees, cone-limited shoulders, stiffness (spine bends less than neck),
 * pole targets (which way the elbow points) and a little stretch. The
 * solver here runs FABRIK iterations and projects every joint back inside
 * its limit after each pass, which converges well for game chains and is
 * fully deterministic: fixed iteration count, no randomness.
 *
 * [MontagePlayer] plays one-shot clips (attacks, hits, emotes) over a base
 * pose with blend in/out, named sections that can loop or jump, play-rate
 * control and notify windows (hitbox active, invulnerable, ...) that report
 * begin/end exactly once even when playback jumps or is interrupted.
 */

public enum class JointLimitKind { NONE, CONE, HINGE }

/**
 * Limit for one joint. CONE: the child segment may deviate at most
 * [maxAngleRadians] from the parent segment direction. HINGE: deviation is
 * a signed bend around [hingeAxis] (in chain space) within
 * [minAngleRadians]..[maxAngleRadians]; knees/elbows bend one way only.
 */
public data class JointLimit(
    public val kind: JointLimitKind = JointLimitKind.NONE,
    public val maxAngleRadians: Float = 3.1415927f,
    public val minAngleRadians: Float = 0f,
    public val hingeAxis: Vec3 = Vec3(1f, 0f, 0f),
    public val stiffness: Float = 0f,
) {
    init {
        require(maxAngleRadians >= 0f) { "maxAngle must be >= 0" }
        require(minAngleRadians <= maxAngleRadians) { "minAngle > maxAngle" }
        require(stiffness in 0f..1f) { "stiffness must be in [0,1], got $stiffness" }
        if (kind == JointLimitKind.HINGE) {
            require(hingeAxis.lengthSquared() > 1e-9f) { "hinge axis must be non-zero" }
        }
    }

    public companion object {
        public fun cone(
            maxDegrees: Float,
            stiffness: Float = 0f,
        ): JointLimit =
            JointLimit(
                kind = JointLimitKind.CONE,
                maxAngleRadians = maxDegrees * DEG,
                stiffness = stiffness,
            )

        public fun hinge(
            axis: Vec3,
            minDegrees: Float,
            maxDegrees: Float,
            stiffness: Float = 0f,
        ): JointLimit =
            JointLimit(
                kind = JointLimitKind.HINGE,
                maxAngleRadians = maxDegrees * DEG,
                minAngleRadians = minDegrees * DEG,
                hingeAxis = axis,
                stiffness = stiffness,
            )

        public const val DEG: Float = 0.017453292f
    }
}

public data class ConstrainedIkResult(
    public val positions: List<Vec3>,
    public val reached: Boolean,
    public val iterationsUsed: Int,
    public val endError: Float,
    public val limitViolations: Int,
)

public object ConstrainedIk {
    /**
     * Solves a chain with per-joint limits. [limits] aligns with joints
     * (index 0 = root, usually NONE). [poleTarget], when given, biases
     * intermediate joints toward the pole plane each iteration.
     * [maxStretch] allows segment lengths to grow by that fraction when the
     * target is out of reach (cartoon arms), 0 = rigid.
     */
    public fun solve(
        joints: List<Vec3>,
        target: Vec3,
        limits: List<JointLimit> = List(joints.size) { JointLimit() },
        poleTarget: Vec3? = null,
        poleWeight: Float = 0.5f,
        maxStretch: Float = 0f,
        maxIterations: Int = 32,
        tolerance: Float = 0.001f,
    ): ConstrainedIkResult {
        require(joints.size >= 2) { "IK chain needs at least 2 joints" }
        require(limits.size == joints.size) { "limits must align with joints" }
        require(maxStretch in 0f..1f) { "maxStretch must be in [0,1]" }
        require(poleWeight in 0f..1f) { "poleWeight must be in [0,1]" }
        require(maxIterations > 0) { "maxIterations must be > 0" }
        val baseLengths =
            (1 until joints.size).map { joints[it - 1].distanceTo(joints[it]) }
        require(baseLengths.all { it > 0f }) { "chain segments must have positive length" }
        val totalLength = baseLengths.sum()
        val root = joints.first()
        val distance = root.distanceTo(target)

        // Out of reach: stretch toward target, respecting stretch budget.
        if (distance > totalLength * (1f + maxStretch)) {
            val stretch = minOf(maxStretch, distance / totalLength - 1f).coerceAtLeast(0f)
            val direction = (target - root).normalized()
            val positions = mutableListOf(root)
            var cursor = root
            for (length in baseLengths) {
                cursor += direction * (length * (1f + stretch))
                positions += cursor
            }
            return ConstrainedIkResult(
                positions = positions,
                reached = false,
                iterationsUsed = 0,
                endError = positions.last().distanceTo(target),
                limitViolations = countViolations(positions, limits),
            )
        }

        val lengths =
            if (distance > totalLength) {
                val stretch = distance / totalLength - 1f
                baseLengths.map { it * (1f + stretch) }
            } else {
                baseLengths
            }
        val positions = joints.toMutableList()
        var iterations = 0
        for (iteration in 1..maxIterations) {
            iterations = iteration
            if (positions.last().distanceTo(target) <= tolerance &&
                countViolations(positions, limits) == 0
            ) {
                break
            }
            // Backward pass: end at target, walk to root.
            positions[positions.lastIndex] = target
            for (i in positions.lastIndex - 1 downTo 0) {
                val direction = safeDirection(positions[i] - positions[i + 1], Vec3.FORWARD)
                positions[i] = positions[i + 1] + direction * lengths[i]
            }
            // Forward pass: root fixed, walk to end, projecting limits.
            positions[0] = root
            for (i in 1 until positions.size) {
                var direction = safeDirection(positions[i] - positions[i - 1], Vec3.FORWARD)
                if (i >= 2 || (i == 1 && limits[0].kind != JointLimitKind.NONE)) {
                    val parentDirection =
                        if (i >= 2) {
                            safeDirection(positions[i - 1] - positions[i - 2], Vec3.FORWARD)
                        } else {
                            direction
                        }
                    direction = projectDirection(parentDirection, direction, limits[i - 1])
                }
                // Stiffness: blend toward the rest direction of this segment.
                val stiffness = limits[i - 1].stiffness
                if (stiffness > 0f) {
                    val rest = safeDirection(joints[i] - joints[i - 1], direction)
                    direction = safeDirection(direction.lerp(rest, stiffness * 0.5f), direction)
                }
                positions[i] = positions[i - 1] + direction * lengths[i - 1]
            }
            if (poleTarget != null && positions.size > 2) {
                applyPole(positions, lengths, target, poleTarget, poleWeight)
            }
        }
        val error = positions.last().distanceTo(target)
        return ConstrainedIkResult(
            positions = positions.toList(),
            reached = error <= maxOf(tolerance, 0.01f),
            iterationsUsed = iterations,
            endError = error,
            limitViolations = countViolations(positions, limits),
        )
    }

    private fun safeDirection(
        vector: Vec3,
        fallback: Vec3,
    ): Vec3 = if (vector.lengthSquared() > 1e-12f) vector.normalized() else fallback

    /** Rotates [direction] back inside [limit] relative to [parentDirection]. */
    public fun projectDirection(
        parentDirection: Vec3,
        direction: Vec3,
        limit: JointLimit,
    ): Vec3 {
        return when (limit.kind) {
            JointLimitKind.NONE -> direction
            JointLimitKind.CONE -> {
                val angle = Ik.angleBetween(parentDirection, direction)
                if (angle <= limit.maxAngleRadians) {
                    direction
                } else {
                    rotateToward(parentDirection, direction, limit.maxAngleRadians)
                }
            }
            JointLimitKind.HINGE -> {
                val axis = limit.hingeAxis.normalized()
                // Project both directions onto the plane normal to the axis.
                val parentProjected = projectOnPlane(parentDirection, axis)
                val directionProjected = projectOnPlane(direction, axis)
                if (parentProjected.lengthSquared() < 1e-9f ||
                    directionProjected.lengthSquared() < 1e-9f
                ) {
                    return direction
                }
                val parentUnit = parentProjected.normalized()
                val directionUnit = directionProjected.normalized()
                val signed =
                    signedAngle(parentUnit, directionUnit, axis)
                val clamped = signed.coerceIn(limit.minAngleRadians, limit.maxAngleRadians)
                if (abs(clamped - signed) < 1e-6f) {
                    direction
                } else {
                    Quat.axisAngle(axis, clamped - signed).rotate(direction).normalized()
                }
            }
        }
    }

    private fun projectOnPlane(
        vector: Vec3,
        normal: Vec3,
    ): Vec3 = vector - normal * vector.dot(normal)

    private fun signedAngle(
        from: Vec3,
        to: Vec3,
        axis: Vec3,
    ): Float {
        val angle = acos(from.dot(to).coerceIn(-1f, 1f))
        val sign = if (from.cross(to).dot(axis) < 0f) -1f else 1f
        return angle * sign
    }

    /** Slerp-like rotation of unit [from] toward unit [to] by [angle] radians. */
    public fun rotateToward(
        from: Vec3,
        to: Vec3,
        angle: Float,
    ): Vec3 {
        val total = Ik.angleBetween(from, to)
        if (total < 1e-6f) return from
        val fraction = (angle / total).coerceIn(0f, 1f)
        val sinTotal = sin(total)
        if (abs(sinTotal) < 1e-6f) return from.lerp(to, fraction).normalized()
        val a = sin((1f - fraction) * total) / sinTotal
        val b = sin(fraction * total) / sinTotal
        return (from * a + to * b).normalized()
    }

    /** Counts joints whose bend currently exceeds their limit (by > 1 degree). */
    public fun countViolations(
        positions: List<Vec3>,
        limits: List<JointLimit>,
    ): Int {
        var violations = 0
        for (i in 1 until positions.size - 1) {
            val limit = limits[i]
            if (limit.kind == JointLimitKind.NONE) continue
            val parent = safeDirection(positions[i] - positions[i - 1], Vec3.FORWARD)
            val child = safeDirection(positions[i + 1] - positions[i], Vec3.FORWARD)
            val projected = projectDirection(parent, child, limit)
            if (Ik.angleBetween(child, projected) > 0.017f) violations++
        }
        return violations
    }

    /**
     * Pulls intermediate joints toward the pole side of the root->end axis,
     * preserving segment lengths approximately (renormalised next pass).
     */
    private fun applyPole(
        positions: MutableList<Vec3>,
        lengths: List<Float>,
        target: Vec3,
        poleTarget: Vec3,
        weight: Float,
    ) {
        val root = positions.first()
        // Axis to the target, not the current end: mid-iteration the end
        // overshoots and a straight chain would look fully extended.
        val axis = target - root
        if (axis.lengthSquared() < 1e-9f) return
        val axisUnit = axis.normalized()
        val poleOffset = poleTarget - root
        val polePerp = poleOffset - axisUnit * poleOffset.dot(axisUnit)
        if (polePerp.lengthSquared() < 1e-9f) return
        val poleDirection = polePerp.normalized()
        val axisLength = axis.length()
        for (i in 1 until positions.lastIndex) {
            val toJoint = positions[i] - root
            val alongDistance = toJoint.dot(axisUnit)
            val along = axisUnit * alongDistance
            val perp = toJoint - along
            var perpLength = perp.length()
            if (perpLength < 1e-6f) {
                // Joint sits on the axis (straight chain): derive how far
                // off-axis it must be from the segment lengths either side.
                val before = lengths.take(i).sum()
                val after = lengths.drop(i).sum()
                val projected =
                    (before * before - after * after + axisLength * axisLength) /
                        (2f * axisLength)
                val heightSquared = before * before - projected * projected
                if (heightSquared <= 0f) continue
                perpLength = kotlin.math.sqrt(heightSquared)
            }
            val desired = along + poleDirection * perpLength
            val blended = toJoint.lerp(desired, weight)
            // Keep the joint at the right distance from its parent.
            val fromParent = blended + root - positions[i - 1]
            positions[i] =
                positions[i - 1] + safeDirection(fromParent, Vec3.FORWARD) * lengths[i - 1]
        }
    }

    /** Bend angle at each interior joint, radians (0 = straight). */
    public fun bendAngles(positions: List<Vec3>): List<Float> =
        (1 until positions.size - 1).map { i ->
            val parent = safeDirection(positions[i] - positions[i - 1], Vec3.FORWARD)
            val child = safeDirection(positions[i + 1] - positions[i], Vec3.FORWARD)
            Ik.angleBetween(parent, child)
        }
}

/** A named span of a montage that can loop or jump to another section. */
public data class MontageSection(
    public val name: String,
    public val startSeconds: Float,
    public val endSeconds: Float,
    public val loopCount: Int = 1,
    public val nextSection: String? = null,
) {
    init {
        require(name.isNotBlank()) { "section name must not be blank" }
        require(endSeconds > startSeconds) { "section $name end must be after start" }
        require(loopCount >= 1) { "loopCount must be >= 1" }
    }

    public val duration: Float get() = endSeconds - startSeconds
}

/** A notify window: active between start/end; gameplay polls begin/end. */
public data class MontageNotify(
    public val name: String,
    public val startSeconds: Float,
    public val endSeconds: Float,
    public val payload: String = "",
) {
    init {
        require(name.isNotBlank()) { "notify name must not be blank" }
        require(endSeconds >= startSeconds) { "notify $name end before start" }
    }

    public fun isActiveAt(timeSeconds: Float): Boolean = timeSeconds >= startSeconds && timeSeconds < endSeconds
}

public data class MontageDef(
    public val name: String,
    public val clip: AnimationClip,
    public val sections: List<MontageSection> = emptyList(),
    public val notifies: List<MontageNotify> = emptyList(),
    public val blendInSeconds: Float = 0.1f,
    public val blendOutSeconds: Float = 0.15f,
) {
    init {
        require(name.isNotBlank()) { "montage name must not be blank" }
        require(blendInSeconds >= 0f && blendOutSeconds >= 0f) { "blend times must be >= 0" }
        require(sections.map { it.name }.distinct().size == sections.size) {
            "duplicate section names in $name"
        }
        for (section in sections) {
            require(section.endSeconds <= clip.durationSeconds + 1e-4f) {
                "section ${section.name} exceeds clip duration"
            }
            if (section.nextSection != null) {
                require(sections.any { it.name == section.nextSection }) {
                    "section ${section.name} jumps to unknown ${section.nextSection}"
                }
            }
        }
        for (notify in notifies) {
            require(notify.endSeconds <= clip.durationSeconds + 1e-4f) {
                "notify ${notify.name} exceeds clip duration"
            }
        }
    }

    public fun section(name: String): MontageSection? = sections.firstOrNull { it.name == name }
}

public enum class MontageState { IDLE, BLENDING_IN, PLAYING, BLENDING_OUT, FINISHED }

public data class MontageTickResult(
    public val state: MontageState,
    public val weight: Float,
    public val timeSeconds: Float,
    public val sectionName: String?,
    public val notifiesBegan: List<MontageNotify>,
    public val notifiesEnded: List<MontageNotify>,
    public val finishedThisTick: Boolean,
)

/**
 * Plays one montage at a time over a base pose. Interrupting (playing a new
 * montage or stopping) closes open notify windows so hitboxes never leak.
 * Section loops/jumps are resolved inside [update] with sub-stepping, so a
 * large dt cannot skip a notify window.
 */
public class MontagePlayer {
    private var montage: MontageDef? = null
    private var time: Float = 0f
    private var blendElapsed: Float = 0f
    private var stopping: Boolean = false
    private var currentSection: MontageSection? = null
    private var sectionLoopsDone: Int = 0
    private val activeNotifies: MutableSet<String> = mutableSetOf()

    public var playRate: Float = 1f
        set(value) {
            require(value.isFinite() && value > 0f) { "playRate must be > 0" }
            field = value
        }

    public val currentMontage: MontageDef? get() = montage
    public val currentTime: Float get() = time
    public val currentSectionName: String? get() = currentSection?.name
    public val isPlaying: Boolean get() = montage != null && !stopping

    public fun state(): MontageState {
        val current = montage ?: return MontageState.IDLE
        if (stopping) return MontageState.BLENDING_OUT
        if (blendElapsed < current.blendInSeconds) return MontageState.BLENDING_IN
        return MontageState.PLAYING
    }

    /** Blend weight 0..1 to mix the montage pose over the base pose. */
    public fun weight(): Float {
        val current = montage ?: return 0f
        if (stopping) {
            if (current.blendOutSeconds <= 0f) return 0f
            return (1f - blendElapsed / current.blendOutSeconds).coerceIn(0f, 1f)
        }
        if (current.blendInSeconds <= 0f) return 1f
        return (blendElapsed / current.blendInSeconds).coerceIn(0f, 1f)
    }

    /**
     * Starts [def] (optionally at a section). Returns notifies of the
     * interrupted montage that were forced closed.
     */
    public fun play(
        def: MontageDef,
        startSection: String? = null,
    ): List<MontageNotify> {
        val closed = closeAllNotifies()
        montage = def
        stopping = false
        blendElapsed = 0f
        sectionLoopsDone = 0
        if (startSection != null) {
            val section =
                def.section(startSection)
                    ?: throw IllegalArgumentException("unknown section $startSection in ${def.name}")
            currentSection = section
            time = section.startSeconds
        } else {
            currentSection = def.sections.firstOrNull()
            time = currentSection?.startSeconds ?: 0f
        }
        return closed
    }

    /** Begins blend-out; notifies close immediately. */
    public fun stop(): List<MontageNotify> {
        if (montage == null) return emptyList()
        val closed = closeAllNotifies()
        stopping = true
        blendElapsed = 0f
        return closed
    }

    /** Jumps to a section now (combo cancel windows); closes open notifies. */
    public fun jumpToSection(name: String): List<MontageNotify> {
        val current = montage ?: throw IllegalStateException("no montage playing")
        val section =
            current.section(name)
                ?: throw IllegalArgumentException("unknown section $name in ${current.name}")
        val closed = closeAllNotifies()
        currentSection = section
        sectionLoopsDone = 0
        time = section.startSeconds
        return closed
    }

    public fun isNotifyActive(name: String): Boolean = name in activeNotifies

    public fun activeNotifyNames(): List<String> = activeNotifies.sorted()

    private fun closeAllNotifies(): List<MontageNotify> {
        val current = montage ?: return emptyList()
        val closed = current.notifies.filter { it.name in activeNotifies }
        activeNotifies.clear()
        return closed
    }

    public fun update(dtSeconds: Float): MontageTickResult {
        require(dtSeconds.isFinite() && dtSeconds >= 0f) { "dt must be >= 0" }
        val current =
            montage
                ?: return MontageTickResult(
                    MontageState.IDLE,
                    0f,
                    0f,
                    null,
                    emptyList(),
                    emptyList(),
                    false,
                )
        blendElapsed += dtSeconds
        if (stopping) {
            val finished = blendElapsed >= current.blendOutSeconds
            if (finished) montage = null
            return MontageTickResult(
                state = if (finished) MontageState.FINISHED else MontageState.BLENDING_OUT,
                weight = if (finished) 0f else weight(),
                timeSeconds = time,
                sectionName = currentSection?.name,
                notifiesBegan = emptyList(),
                notifiesEnded = emptyList(),
                finishedThisTick = finished,
            )
        }
        val began = mutableListOf<MontageNotify>()
        val ended = mutableListOf<MontageNotify>()
        var remaining = dtSeconds * playRate
        var finished = false
        // Sub-step at section boundaries and notify edges so nothing is skipped.
        var guard = 0
        while (remaining > 0f && !finished && guard < MAX_SUBSTEPS) {
            guard++
            val sectionEnd = currentSection?.endSeconds ?: current.clip.durationSeconds
            val step = minOf(remaining, (sectionEnd - time).coerceAtLeast(0f))
            val previousTime = time
            time += step
            remaining -= step
            collectNotifyTransitions(current, previousTime, time, began, ended)
            if (time >= sectionEnd - 1e-6f) {
                finished = advanceSection(current, began, ended)
                if (step <= 0f && !finished) break
            }
        }
        if (finished) {
            ended += closeAllNotifies()
            montage = null
            currentSection = null
        }
        return MontageTickResult(
            state = if (finished) MontageState.FINISHED else state(),
            weight = if (finished) 0f else weight(),
            timeSeconds = time,
            sectionName = currentSection?.name,
            notifiesBegan = began,
            notifiesEnded = ended,
            finishedThisTick = finished,
        )
    }

    /** Returns true when the montage is done after this section. */
    private fun advanceSection(
        current: MontageDef,
        began: MutableList<MontageNotify>,
        ended: MutableList<MontageNotify>,
    ): Boolean {
        val section = currentSection
        if (section == null) return true
        sectionLoopsDone++
        if (sectionLoopsDone < section.loopCount) {
            ended += closeAllNotifies()
            time = section.startSeconds
            collectNotifyTransitions(current, time - 1e-4f, time, began, ended)
            return false
        }
        val nextName = section.nextSection
        if (nextName != null) {
            val next = current.section(nextName) ?: return true
            ended += closeAllNotifies()
            currentSection = next
            sectionLoopsDone = 0
            time = next.startSeconds
            return false
        }
        // No explicit next: fall through to the following section, if any,
        // only when sections were declared as a sequence from the start.
        val index = current.sections.indexOf(section)
        val following = current.sections.getOrNull(index + 1)
        if (following != null && abs(following.startSeconds - section.endSeconds) < 1e-4f) {
            ended += closeAllNotifies()
            currentSection = following
            sectionLoopsDone = 0
            time = following.startSeconds
            return false
        }
        return true
    }

    private fun collectNotifyTransitions(
        current: MontageDef,
        fromTime: Float,
        toTime: Float,
        began: MutableList<MontageNotify>,
        ended: MutableList<MontageNotify>,
    ) {
        for (notify in current.notifies) {
            var active = notify.name in activeNotifies
            if (!active && notify.startSeconds > fromTime && notify.startSeconds <= toTime) {
                activeNotifies += notify.name
                began += notify
                active = true
            } else if (!active && notify.isActiveAt(toTime)) {
                activeNotifies += notify.name
                began += notify
                active = true
            }
            if (active && toTime >= notify.endSeconds && notify.endSeconds > notify.startSeconds) {
                activeNotifies -= notify.name
                ended += notify
            }
        }
    }

    /** Current pose blended over [basePose] by [weight]. */
    public fun samplePose(basePose: Pose): Pose {
        val current = montage ?: return basePose
        val montagePose = current.clip.sample(time)
        val w = weight()
        if (w <= 0f) return basePose
        if (w >= 1f) return montagePose
        return basePose.blend(montagePose, w)
    }

    public companion object {
        private const val MAX_SUBSTEPS: Int = 64
    }
}
