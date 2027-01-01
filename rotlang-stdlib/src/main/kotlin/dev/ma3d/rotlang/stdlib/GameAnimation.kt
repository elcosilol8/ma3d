package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.RotError
import dev.ma3d.rotlang.RotOutcome
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues
import dev.ma3d.rotlang.rotErr
import dev.ma3d.rotlang.rotOk
import kotlin.math.abs
import kotlin.math.floor

/*
 * Animation for Rotlang games (wave 5): clips with typed tracks, blend
 * trees, state machines, layers and animation events — declared and
 * driven from Rotlang, sampled deterministically by the host.
 *
 * A clip animates named properties ("sprite", "offsetX", "scale",
 * "tint", "visible", ...) through keyframed tracks. Sampling a clip at a
 * time yields a pose: a plain map of property -> RotValue the script (or
 * the renderer) applies. Animators bind clips to entities, crossfade
 * between them, blend by a parameter (speed -> idle/walk/run), layer an
 * upper-body clip over a locomotion clip with a property mask, and emit
 * events at keyframed moments ("footstep", "hitFrame") into a queue the
 * script drains each tick. State machines declare states and
 * condition-guarded transitions so gameplay code sets parameters
 * ("speed", "grounded") instead of micromanaging clip switches.
 *
 * Everything is a pure function of accumulated time: no wall clock, so
 * headless tests and replays sample identical poses.
 */

/** How a clip behaves past its duration. */
public enum class AnimLoopMode {
    ONCE,
    LOOP,
    PING_PONG,
    ;

    public companion object {
        /** Parses "once"/"loop"/"pingPong"; null if unknown. */
        public fun parse(name: String): AnimLoopMode? =
            when (name.lowercase().replace("_", "").replace("-", "")) {
                "once", "clamp" -> ONCE
                "loop", "repeat" -> LOOP
                "pingpong", "yoyo" -> PING_PONG
                else -> null
            }
    }
}

/** Interpolation between two keyframes of a numeric track. */
public enum class AnimInterpolation {
    /** Hold the previous keyframe (sprite frames, visibility). */
    STEP,

    LINEAR,

    /** Smoothstep easing between keyframes. */
    SMOOTH,

    /** Cubic ease-in-out between keyframes. */
    EASE_IN_OUT,
    ;

    /** Shapes a 0..1 segment fraction. */
    public fun shape(fraction: Double): Double {
        val t = fraction.coerceIn(0.0, 1.0)
        return when (this) {
            STEP -> 0.0
            LINEAR -> t
            SMOOTH -> t * t * (3.0 - 2.0 * t)
            EASE_IN_OUT -> if (t < 0.5) 4.0 * t * t * t else 1.0 - ((-2.0 * t + 2.0).let { it * it * it }) / 2.0
        }
    }

    public companion object {
        /** Parses "step"/"linear"/"smooth"/"easeInOut"; null if unknown. */
        public fun parse(name: String): AnimInterpolation? =
            when (name.lowercase().replace("_", "").replace("-", "")) {
                "step", "hold" -> STEP
                "linear" -> LINEAR
                "smooth", "smoothstep" -> SMOOTH
                "easeinout", "cubic" -> EASE_IN_OUT
                else -> null
            }
    }
}

/** One keyframe: a value at a time (seconds from clip start). */
public data class AnimKeyframe(
    public val time: Double,
    public val value: RotValue,
)

/**
 * One animated property of a clip. Numeric tracks interpolate; string,
 * bool and other tracks step (the latest keyframe at or before the time
 * wins), which is how sprite-frame tracks work.
 */
public data class AnimTrack(
    public val property: String,
    public val keyframes: List<AnimKeyframe>,
    public val interpolation: AnimInterpolation = AnimInterpolation.LINEAR,
) {
    /** Sorted, de-duplicated (last wins at equal times) keyframes. */
    public val sortedKeyframes: List<AnimKeyframe>
        get() {
            val byTime = LinkedHashMap<Double, AnimKeyframe>()
            for (frame in keyframes) byTime[frame.time] = frame
            return byTime.values.sortedBy { it.time }
        }

    /** Samples the track at [time] seconds; null when it has no keys. */
    public fun sample(time: Double): RotValue? {
        val frames = sortedKeyframes
        if (frames.isEmpty()) return null
        if (time <= frames.first().time) return RotValues.deepCopy(frames.first().value)
        if (time >= frames.last().time) return RotValues.deepCopy(frames.last().value)
        var index = 1
        while (frames[index].time < time) index++
        val before = frames[index - 1]
        val after = frames[index]
        val span = after.time - before.time
        if (span <= 0.0) return RotValues.deepCopy(after.value)
        val fraction = interpolation.shape((time - before.time) / span)
        val a = RotValues.asDouble(before.value)
        val b = RotValues.asDouble(after.value)
        if (a == null || b == null || interpolation == AnimInterpolation.STEP) {
            return RotValues.deepCopy(before.value)
        }
        return RotValue.FloatValue(a + (b - a) * fraction)
    }
}

/** A named moment inside a clip ("footstep" at 0.32s with a payload). */
public data class AnimEventKey(
    public val time: Double,
    public val name: String,
    public val payload: RotValue = RotValue.NullValue,
)

/**
 * An animation clip: duration, tracks, event keys and root motion.
 * [rootMotionX]/[rootMotionY] are total displacement over one play; the
 * animator reports the per-tick delta so movement can be animation-led
 * while physics stays authoritative.
 */
public data class AnimClip(
    public val name: String,
    public val duration: Double,
    public val tracks: List<AnimTrack> = emptyList(),
    public val events: List<AnimEventKey> = emptyList(),
    public val loopMode: AnimLoopMode = AnimLoopMode.LOOP,
    public val rootMotionX: Double = 0.0,
    public val rootMotionY: Double = 0.0,
) {
    /** Maps an accumulated play time to clip-local time per [loopMode]. */
    public fun localTime(time: Double): Double {
        if (duration <= 0.0) return 0.0
        return when (loopMode) {
            AnimLoopMode.ONCE -> time.coerceIn(0.0, duration)
            AnimLoopMode.LOOP -> {
                val wrapped = time % duration
                if (wrapped < 0.0) wrapped + duration else wrapped
            }
            AnimLoopMode.PING_PONG -> {
                val cycle = duration * 2.0
                val wrapped = ((time % cycle) + cycle) % cycle
                if (wrapped <= duration) wrapped else cycle - wrapped
            }
        }
    }

    /** True when a ONCE clip has reached its end. */
    public fun isFinished(time: Double): Boolean = loopMode == AnimLoopMode.ONCE && time >= duration

    /** Pose at accumulated [time]: property -> sampled value. */
    public fun sample(time: Double): Map<String, RotValue> {
        val local = localTime(time)
        val pose = LinkedHashMap<String, RotValue>()
        for (track in tracks) {
            track.sample(local)?.let { pose[track.property] = it }
        }
        return pose
    }

    /**
     * Event keys crossed when advancing from [fromTime] to [toTime]
     * (accumulated times), in firing order, loop wraps included. A
     * zero/negative step fires nothing; events exactly at [fromTime] do
     * not refire, events exactly at [toTime] do.
     */
    public fun eventsBetween(
        fromTime: Double,
        toTime: Double,
    ): List<AnimEventKey> {
        if (toTime <= fromTime || events.isEmpty() || duration <= 0.0) return emptyList()
        val fired = mutableListOf<AnimEventKey>()
        when (loopMode) {
            AnimLoopMode.ONCE -> {
                for (event in events.sortedBy { it.time }) {
                    if (event.time > fromTime && event.time <= toTime) fired += event
                }
            }
            AnimLoopMode.LOOP -> {
                var cycleStart = floor(fromTime / duration) * duration
                while (cycleStart <= toTime) {
                    for (event in events.sortedBy { it.time }) {
                        val at = cycleStart + event.time
                        if (at > fromTime && at <= toTime) fired += event
                    }
                    cycleStart += duration
                }
            }
            AnimLoopMode.PING_PONG -> {
                // Sample local time at fine resolution is wasteful; walk
                // half-cycles and mirror event times on the way back.
                var halfStart = floor(fromTime / duration) * duration
                while (halfStart <= toTime) {
                    val forward = (floor(halfStart / duration).toLong() % 2L) == 0L
                    val ordered = if (forward) events.sortedBy { it.time } else events.sortedByDescending { it.time }
                    for (event in ordered) {
                        val offset = if (forward) event.time else duration - event.time
                        val at = halfStart + offset
                        if (at > fromTime && at <= toTime) fired += event
                    }
                    halfStart += duration
                }
            }
        }
        return fired
    }
}

/** One node of a 1D blend tree: a clip at a parameter position. */
public data class AnimBlendNode(
    public val clipName: String,
    public val position: Double,
)

/**
 * A 1D blend tree (idle at speed 0, walk at 2, run at 6): sampling at a
 * parameter value cross-blends the two neighbouring clips' poses.
 * Numeric properties lerp; others take the nearer clip's value.
 */
public data class AnimBlendTree(
    public val name: String,
    public val parameter: String,
    public val nodes: List<AnimBlendNode>,
) {
    /** Neighbouring nodes and blend weight for [value]. */
    public fun weights(value: Double): List<Pair<String, Double>> {
        val sorted = nodes.sortedBy { it.position }
        if (sorted.isEmpty()) return emptyList()
        if (value <= sorted.first().position) return listOf(sorted.first().clipName to 1.0)
        if (value >= sorted.last().position) return listOf(sorted.last().clipName to 1.0)
        for (index in 1 until sorted.size) {
            val after = sorted[index]
            if (value <= after.position) {
                val before = sorted[index - 1]
                val span = after.position - before.position
                val weight = if (span <= 0.0) 1.0 else (value - before.position) / span
                return listOf(before.clipName to (1.0 - weight), after.clipName to weight)
            }
        }
        return listOf(sorted.last().clipName to 1.0)
    }
}

/** Comparison used by state-machine transition conditions. */
public enum class AnimConditionOp {
    GREATER,
    GREATER_OR_EQUAL,
    LESS,
    LESS_OR_EQUAL,
    EQUAL,
    NOT_EQUAL,
    IS_TRUE,
    IS_FALSE,
    ;

    public fun test(
        actual: RotValue?,
        expected: RotValue,
    ): Boolean {
        if (this == IS_TRUE) return (actual as? RotValue.BoolValue)?.value == true
        if (this == IS_FALSE) return (actual as? RotValue.BoolValue)?.value != true
        if (actual == null) return false
        if (this == EQUAL) return RotValues.deepEquals(actual, expected)
        if (this == NOT_EQUAL) return !RotValues.deepEquals(actual, expected)
        val a = RotValues.asDouble(actual) ?: return false
        val b = RotValues.asDouble(expected) ?: return false
        return when (this) {
            GREATER -> a > b
            GREATER_OR_EQUAL -> a >= b
            LESS -> a < b
            LESS_OR_EQUAL -> a <= b
            else -> false
        }
    }

    public companion object {
        /** Parses ">", ">=", "<", "<=", "==", "!=", "true", "false". */
        public fun parse(symbol: String): AnimConditionOp? =
            when (symbol.trim()) {
                ">" -> GREATER
                ">=" -> GREATER_OR_EQUAL
                "<" -> LESS
                "<=" -> LESS_OR_EQUAL
                "==", "=" -> EQUAL
                "!=" -> NOT_EQUAL
                "true", "isTrue" -> IS_TRUE
                "false", "isFalse" -> IS_FALSE
                else -> null
            }
    }
}

/** One guard on a transition: parameter [op] value. */
public data class AnimCondition(
    public val parameter: String,
    public val op: AnimConditionOp,
    public val value: RotValue = RotValue.NullValue,
)

/** A state-machine transition with crossfade and optional exit time. */
public data class AnimTransition(
    public val fromState: String,
    public val toState: String,
    public val conditions: List<AnimCondition> = emptyList(),
    /** Crossfade seconds when this transition fires. */
    public val fadeSeconds: Double = 0.15,
    /** Normalized clip time (0..1) that must pass first; 0 = anytime. */
    public val exitTime: Double = 0.0,
    /** Higher wins when several transitions are eligible. */
    public val priority: Int = 0,
)

/** A state: plays a clip or a blend tree. */
public data class AnimState(
    public val name: String,
    public val clipName: String = "",
    public val blendTreeName: String = "",
    public val speed: Double = 1.0,
)

/** A declared state machine (states + transitions + entry state). */
public data class AnimStateMachine(
    public val name: String,
    public val states: List<AnimState>,
    public val transitions: List<AnimTransition>,
    public val entryState: String,
) {
    public fun state(name: String): AnimState? = states.firstOrNull { it.name == name }

    /** Eligible transitions out of [from] given parameters and progress. */
    public fun eligible(
        from: String,
        parameters: Map<String, RotValue>,
        normalizedTime: Double,
    ): List<AnimTransition> =
        transitions
            .filter { transition ->
                (transition.fromState == from || transition.fromState == "*") &&
                    transition.toState != from &&
                    normalizedTime >= transition.exitTime &&
                    transition.conditions.all { it.op.test(parameters[it.parameter], it.value) }
            }.sortedByDescending { it.priority }
}

/** An animation event that fired, queued for the script. */
public data class AnimFiredEvent(
    public val entityId: Long,
    public val clipName: String,
    public val name: String,
    public val payload: RotValue,
    public val tick: Long,
)

/** Snapshot of one animator, for rendering/tests/script reads. */
public data class AnimatorSnapshot(
    public val entityId: Long,
    public val clipName: String,
    public val stateName: String,
    public val time: Double,
    public val normalizedTime: Double,
    public val speed: Double,
    public val playing: Boolean,
    public val finished: Boolean,
    public val pose: Map<String, RotValue>,
    public val rootDeltaX: Double,
    public val rootDeltaY: Double,
)

/** One layer inside an [AnimatorStateSnapshot]. */
public data class AnimLayerSnapshot(
    public val name: String,
    public val clipName: String,
    public val time: Double,
    public val weight: Double,
    public val mask: Set<String>,
    public val additive: Boolean,
)

/** Restorable state of one entity animator. */
public data class AnimatorStateSnapshot(
    public val entityId: Long,
    public val clipName: String,
    public val blendTreeName: String,
    public val machineName: String,
    public val stateName: String,
    public val time: Double,
    public val speed: Double,
    public val playing: Boolean,
    public val parameters: Map<String, RotValue>,
    public val layers: List<AnimLayerSnapshot>,
)

/** Restorable copy of [GameAnimation]. */
public data class GameAnimationSnapshot(
    public val clips: List<AnimClip>,
    public val blendTrees: List<AnimBlendTree>,
    public val machines: List<AnimStateMachine>,
    public val animators: List<AnimatorStateSnapshot> = emptyList(),
)

/**
 * Clip library plus per-entity animators. The script declares clips
 * (usually at scene enter), plays/blends them per entity, sets state
 * machine parameters, advances once per tick (the host does this in
 * `beginTick`) and reads poses/events.
 */
public class GameAnimation {
    private val clips: LinkedHashMap<String, AnimClip> = LinkedHashMap()
    private val blendTrees: LinkedHashMap<String, AnimBlendTree> = LinkedHashMap()
    private val machines: LinkedHashMap<String, AnimStateMachine> = LinkedHashMap()
    private val animators: LinkedHashMap<Long, Animator> = LinkedHashMap()
    private val firedEvents: MutableList<AnimFiredEvent> = mutableListOf()
    private var currentTick: Long = 0L

    private class Layer(
        var clipName: String,
        var time: Double = 0.0,
        var weight: Double = 1.0,
        var mask: Set<String> = emptySet(),
        var additive: Boolean = false,
    )

    private class Animator(
        val entityId: Long,
    ) {
        var clipName: String = ""
        var blendTreeName: String = ""
        var machineName: String = ""
        var stateName: String = ""
        var time: Double = 0.0
        var speed: Double = 1.0
        var playing: Boolean = false
        var fadeFromClip: String = ""
        var fadeFromTime: Double = 0.0
        var fadeElapsed: Double = 0.0
        var fadeDuration: Double = 0.0
        var rootDeltaX: Double = 0.0
        var rootDeltaY: Double = 0.0
        val parameters: LinkedHashMap<String, RotValue> = LinkedHashMap()
        val layers: LinkedHashMap<String, Layer> = LinkedHashMap()
    }

    /** Declares a clip; identical re-declaration is a no-op. */
    public fun declareClip(clip: AnimClip): RotOutcome<AnimClip> {
        if (clip.name.isBlank()) return rotErr(RotError.invalidArgument("clip name", "must not be blank"))
        if (clip.duration <= 0.0) return rotErr(RotError.invalidArgument("clip duration", "must be positive"))
        val duplicateTracks =
            clip.tracks
                .groupBy { it.property }
                .filterValues { it.size > 1 }
                .keys
        if (duplicateTracks.isNotEmpty()) {
            return rotErr(RotError.duplicate("anim track", duplicateTracks.first()))
        }
        for (track in clip.tracks) {
            for (frame in track.keyframes) {
                if (frame.time < 0.0 || frame.time > clip.duration) {
                    return rotErr(
                        RotError.invalidArgument(
                            "keyframe time",
                            "${frame.time} outside clip '${clip.name}' duration ${clip.duration}",
                        ),
                    )
                }
            }
        }
        val existing = clips[clip.name]
        if (existing != null && existing != clip) return rotErr(RotError.duplicate("clip", clip.name))
        clips[clip.name] = clip
        return rotOk(clip)
    }

    public fun clip(name: String): AnimClip? = clips[name]

    public fun clipNames(): List<String> = clips.keys.toList()

    /** Declares a blend tree over already-declared clips. */
    public fun declareBlendTree(tree: AnimBlendTree): RotOutcome<AnimBlendTree> {
        if (tree.name.isBlank()) return rotErr(RotError.invalidArgument("blend tree name", "must not be blank"))
        if (tree.nodes.isEmpty()) return rotErr(RotError.invalidArgument("blend tree nodes", "must not be empty"))
        for (node in tree.nodes) {
            if (node.clipName !in clips) return rotErr(RotError.notFound("clip", node.clipName))
        }
        val existing = blendTrees[tree.name]
        if (existing != null && existing != tree) return rotErr(RotError.duplicate("blend tree", tree.name))
        blendTrees[tree.name] = tree
        return rotOk(tree)
    }

    /** Declares a state machine; states must reference known clips/trees. */
    public fun declareStateMachine(machine: AnimStateMachine): RotOutcome<AnimStateMachine> {
        if (machine.name.isBlank()) return rotErr(RotError.invalidArgument("state machine name", "must not be blank"))
        if (machine.state(machine.entryState) == null) {
            return rotErr(RotError.notFound("anim state", machine.entryState))
        }
        for (state in machine.states) {
            if (state.clipName.isNotEmpty() && state.clipName !in clips) {
                return rotErr(RotError.notFound("clip", state.clipName))
            }
            if (state.blendTreeName.isNotEmpty() && state.blendTreeName !in blendTrees) {
                return rotErr(RotError.notFound("blend tree", state.blendTreeName))
            }
            if (state.clipName.isEmpty() && state.blendTreeName.isEmpty()) {
                return rotErr(RotError.invalidArgument("anim state '${state.name}'", "needs a clip or blend tree"))
            }
        }
        for (transition in machine.transitions) {
            if (transition.fromState != "*" && machine.state(transition.fromState) == null) {
                return rotErr(RotError.notFound("anim state", transition.fromState))
            }
            if (machine.state(transition.toState) == null) {
                return rotErr(RotError.notFound("anim state", transition.toState))
            }
        }
        val existing = machines[machine.name]
        if (existing != null && existing != machine) {
            return rotErr(RotError.duplicate("state machine", machine.name))
        }
        machines[machine.name] = machine
        return rotOk(machine)
    }

    /**
     * Plays [clipName] on [entityId], crossfading over [fadeSeconds]
     * from whatever was playing. Restarting the same clip is a no-op
     * unless [restart] is set (so calling play every tick is safe).
     */
    public fun play(
        entityId: Long,
        clipName: String,
        fadeSeconds: Double = 0.0,
        speed: Double = 1.0,
        restart: Boolean = false,
    ): RotOutcome<Unit> {
        if (clipName !in clips) return rotErr(RotError.notFound("clip", clipName))
        val animator = animators.getOrPut(entityId) { Animator(entityId) }
        if (animator.clipName == clipName && animator.playing && !restart && animator.machineName.isEmpty()) {
            animator.speed = speed
            return rotOk(Unit)
        }
        startClip(animator, clipName, fadeSeconds)
        animator.speed = speed
        animator.machineName = ""
        animator.stateName = ""
        animator.blendTreeName = ""
        return rotOk(Unit)
    }

    /** Plays a blend tree; its parameter is read from animator parameters. */
    public fun playBlendTree(
        entityId: Long,
        treeName: String,
        speed: Double = 1.0,
    ): RotOutcome<Unit> {
        val tree = blendTrees[treeName] ?: return rotErr(RotError.notFound("blend tree", treeName))
        val animator = animators.getOrPut(entityId) { Animator(entityId) }
        animator.blendTreeName = treeName
        animator.clipName = tree.nodes.minByOrNull { it.position }?.clipName ?: ""
        animator.machineName = ""
        animator.stateName = ""
        animator.time = 0.0
        animator.speed = speed
        animator.playing = true
        animator.fadeDuration = 0.0
        return rotOk(Unit)
    }

    /** Attaches a state machine, entering its entry state immediately. */
    public fun attachStateMachine(
        entityId: Long,
        machineName: String,
    ): RotOutcome<Unit> {
        val machine = machines[machineName] ?: return rotErr(RotError.notFound("state machine", machineName))
        val animator = animators.getOrPut(entityId) { Animator(entityId) }
        animator.machineName = machineName
        enterState(animator, machine, machine.entryState, fadeSeconds = 0.0)
        return rotOk(Unit)
    }

    /** Sets a state-machine / blend parameter on an entity's animator. */
    public fun setParameter(
        entityId: Long,
        name: String,
        value: RotValue,
    ) {
        val animator = animators.getOrPut(entityId) { Animator(entityId) }
        animator.parameters[name] = RotValues.deepCopy(value)
    }

    public fun parameter(
        entityId: Long,
        name: String,
    ): RotValue? = animators[entityId]?.parameters?.get(name)?.let { RotValues.deepCopy(it) }

    /** Pauses/resumes an animator; false when the entity has none. */
    public fun setPlaying(
        entityId: Long,
        playing: Boolean,
    ): Boolean {
        val animator = animators[entityId] ?: return false
        animator.playing = playing
        return true
    }

    /** Sets playback speed multiplier; false when no animator. */
    public fun setSpeed(
        entityId: Long,
        speed: Double,
    ): Boolean {
        val animator = animators[entityId] ?: return false
        animator.speed = speed
        return true
    }

    /** Seeks the current clip to [time] seconds; false when no animator. */
    public fun seek(
        entityId: Long,
        time: Double,
    ): Boolean {
        val animator = animators[entityId] ?: return false
        animator.time = time.coerceAtLeast(0.0)
        return true
    }

    /**
     * Adds/replaces a masked layer clip (e.g. "aim" over locomotion).
     * [mask] lists the properties the layer may override; empty means
     * all. Additive layers add numeric values instead of replacing.
     */
    public fun setLayer(
        entityId: Long,
        layerName: String,
        clipName: String,
        weight: Double = 1.0,
        mask: Set<String> = emptySet(),
        additive: Boolean = false,
    ): RotOutcome<Unit> {
        if (clipName !in clips) return rotErr(RotError.notFound("clip", clipName))
        val animator = animators.getOrPut(entityId) { Animator(entityId) }
        animator.layers[layerName] =
            Layer(clipName, weight = weight.coerceIn(0.0, 1.0), mask = mask, additive = additive)
        return rotOk(Unit)
    }

    public fun removeLayer(
        entityId: Long,
        layerName: String,
    ): Boolean = animators[entityId]?.layers?.remove(layerName) != null

    public fun layerNames(entityId: Long): List<String> = animators[entityId]?.layers?.keys?.toList() ?: emptyList()

    /** Removes an entity's animator entirely (despawn cleanup). */
    public fun removeAnimator(entityId: Long): Boolean = animators.remove(entityId) != null

    public fun animatorEntityIds(): List<Long> = animators.keys.toList()

    /**
     * Advances every animator by [dt] seconds at host [tick]: clip time,
     * crossfades, layers, state-machine transitions and event firing.
     * Returns the events fired this advance (also queued for draining).
     */
    public fun advance(
        dt: Double,
        tick: Long,
    ): List<AnimFiredEvent> {
        currentTick = tick
        if (dt <= 0.0) return emptyList()
        val fired = mutableListOf<AnimFiredEvent>()
        for (animator in animators.values.toList()) {
            if (!animator.playing) continue
            advanceAnimator(animator, dt, fired)
        }
        firedEvents += fired
        return fired
    }

    /** Current blended pose for [entityId]; empty when no animator. */
    public fun pose(entityId: Long): Map<String, RotValue> {
        val animator = animators[entityId] ?: return emptyMap()
        return sampleAnimator(animator)
    }

    /** One pose property, or null when absent/no animator. */
    public fun poseValue(
        entityId: Long,
        property: String,
    ): RotValue? = pose(entityId)[property]

    /** Full animator snapshot for scripts/rendering/tests. */
    public fun animator(entityId: Long): AnimatorSnapshot? {
        val animator = animators[entityId] ?: return null
        val clip = clips[animator.clipName]
        val duration = clip?.duration ?: 0.0
        return AnimatorSnapshot(
            entityId = entityId,
            clipName = animator.clipName,
            stateName = animator.stateName,
            time = animator.time,
            normalizedTime = if (duration > 0.0) clip?.localTime(animator.time)?.div(duration) ?: 0.0 else 0.0,
            speed = animator.speed,
            playing = animator.playing,
            finished = clip?.isFinished(animator.time) ?: false,
            pose = sampleAnimator(animator),
            rootDeltaX = animator.rootDeltaX,
            rootDeltaY = animator.rootDeltaY,
        )
    }

    /** Events fired since the last drain, oldest first. */
    public fun drainEvents(): List<AnimFiredEvent> {
        val drained = firedEvents.toList()
        firedEvents.clear()
        return drained
    }

    public fun pendingEventCount(): Int = firedEvents.size

    /** Samples a clip directly (preview/tooling), by accumulated time. */
    public fun sampleClip(
        clipName: String,
        time: Double,
    ): RotOutcome<Map<String, RotValue>> {
        val clip = clips[clipName] ?: return rotErr(RotError.notFound("clip", clipName))
        return rotOk(clip.sample(time))
    }

    public fun snapshot(): GameAnimationSnapshot =
        GameAnimationSnapshot(
            clips.values.toList(),
            blendTrees.values.toList(),
            machines.values.toList(),
            animators.values.map { animator ->
                AnimatorStateSnapshot(
                    entityId = animator.entityId,
                    clipName = animator.clipName,
                    blendTreeName = animator.blendTreeName,
                    machineName = animator.machineName,
                    stateName = animator.stateName,
                    time = animator.time,
                    speed = animator.speed,
                    playing = animator.playing,
                    parameters = animator.parameters.mapValues { RotValues.deepCopy(it.value) },
                    layers =
                        animator.layers.map { (name, layer) ->
                            AnimLayerSnapshot(
                                name,
                                layer.clipName,
                                layer.time,
                                layer.weight,
                                layer.mask,
                                layer.additive,
                            )
                        },
                )
            },
        )

    public fun restore(snapshot: GameAnimationSnapshot) {
        clips.clear()
        snapshot.clips.forEach { clips[it.name] = it }
        blendTrees.clear()
        snapshot.blendTrees.forEach { blendTrees[it.name] = it }
        machines.clear()
        snapshot.machines.forEach { machines[it.name] = it }
        animators.clear()
        for (saved in snapshot.animators) {
            val animator = Animator(saved.entityId)
            animator.clipName = saved.clipName
            animator.blendTreeName = saved.blendTreeName
            animator.machineName = saved.machineName
            animator.stateName = saved.stateName
            animator.time = saved.time
            animator.speed = saved.speed
            animator.playing = saved.playing
            saved.parameters.forEach { (key, value) ->
                animator.parameters[key] = RotValues.deepCopy(value)
            }
            for (layer in saved.layers) {
                animator.layers[layer.name] =
                    Layer(layer.clipName, layer.time, layer.weight, layer.mask, layer.additive)
            }
            animators[saved.entityId] = animator
        }
        firedEvents.clear()
    }

    public fun reset() {
        clips.clear()
        blendTrees.clear()
        machines.clear()
        animators.clear()
        firedEvents.clear()
        currentTick = 0L
    }

    /** Canonical summary folded into `RotGameHost.stateHash`. */
    public fun hashSummary(): String =
        buildString {
            append("anim:").append(clips.size)
            for (animator in animators.values.sortedBy { it.entityId }) {
                append(";a").append(animator.entityId).append(',').append(animator.clipName)
                append(',').append(animator.stateName)
                append(',').append(animator.time.toRawBits().toString(16))
                append(',').append(animator.playing)
            }
        }

    // -- Internals ------------------------------------------------------

    private fun startClip(
        animator: Animator,
        clipName: String,
        fadeSeconds: Double,
    ) {
        if (fadeSeconds > 0.0 && animator.clipName.isNotEmpty() && animator.clipName != clipName) {
            animator.fadeFromClip = animator.clipName
            animator.fadeFromTime = animator.time
            animator.fadeElapsed = 0.0
            animator.fadeDuration = fadeSeconds
        } else {
            animator.fadeDuration = 0.0
            animator.fadeFromClip = ""
        }
        animator.clipName = clipName
        animator.time = 0.0
        animator.playing = true
        animator.rootDeltaX = 0.0
        animator.rootDeltaY = 0.0
    }

    private fun enterState(
        animator: Animator,
        machine: AnimStateMachine,
        stateName: String,
        fadeSeconds: Double,
    ) {
        val state = machine.state(stateName) ?: return
        animator.stateName = stateName
        animator.speed = state.speed
        if (state.blendTreeName.isNotEmpty()) {
            animator.blendTreeName = state.blendTreeName
            val tree = blendTrees[state.blendTreeName]
            val firstClip = tree?.nodes?.minByOrNull { it.position }?.clipName ?: ""
            startClip(animator, firstClip, fadeSeconds)
            animator.blendTreeName = state.blendTreeName
        } else {
            animator.blendTreeName = ""
            startClip(animator, state.clipName, fadeSeconds)
        }
    }

    private fun advanceAnimator(
        animator: Animator,
        dt: Double,
        fired: MutableList<AnimFiredEvent>,
    ) {
        val step = dt * animator.speed
        val fromTime = animator.time
        animator.time += step
        if (animator.fadeDuration > 0.0) {
            animator.fadeElapsed += dt
            animator.fadeFromTime += step
            if (animator.fadeElapsed >= animator.fadeDuration) {
                animator.fadeDuration = 0.0
                animator.fadeFromClip = ""
            }
        }
        for (layer in animator.layers.values) layer.time += step
        val clip = clips[animator.clipName]
        if (clip != null) {
            for (event in clip.eventsBetween(fromTime, animator.time)) {
                fired +=
                    AnimFiredEvent(
                        entityId = animator.entityId,
                        clipName = clip.name,
                        name = event.name,
                        payload = RotValues.deepCopy(event.payload),
                        tick = currentTick,
                    )
            }
            updateRootMotion(animator, clip, fromTime)
        }
        advanceStateMachine(animator)
    }

    private fun updateRootMotion(
        animator: Animator,
        clip: AnimClip,
        fromTime: Double,
    ) {
        if (clip.duration <= 0.0) return
        val elapsed = animator.time - fromTime
        val cycles = elapsed / clip.duration
        animator.rootDeltaX = clip.rootMotionX * cycles
        animator.rootDeltaY = clip.rootMotionY * cycles
    }

    private fun advanceStateMachine(animator: Animator) {
        if (animator.machineName.isEmpty()) return
        val machine = machines[animator.machineName] ?: return
        val clip = clips[animator.clipName]
        val normalized =
            if (clip != null && clip.duration > 0.0) {
                clip.localTime(animator.time) / clip.duration
            } else {
                0.0
            }
        val transition = machine.eligible(animator.stateName, animator.parameters, normalized).firstOrNull()
        if (transition != null) {
            enterState(animator, machine, transition.toState, transition.fadeSeconds)
        }
    }

    private fun sampleAnimator(animator: Animator): Map<String, RotValue> {
        var pose = sampleBase(animator)
        if (animator.fadeDuration > 0.0 && animator.fadeFromClip.isNotEmpty()) {
            val fromPose = clips[animator.fadeFromClip]?.sample(animator.fadeFromTime) ?: emptyMap()
            val weight = (animator.fadeElapsed / animator.fadeDuration).coerceIn(0.0, 1.0)
            pose = blendPoses(fromPose, pose, weight)
        }
        for (layer in animator.layers.values) {
            val layerPose = clips[layer.clipName]?.sample(layer.time) ?: continue
            pose = applyLayer(pose, layerPose, layer)
        }
        return pose
    }

    private fun sampleBase(animator: Animator): Map<String, RotValue> {
        if (animator.blendTreeName.isNotEmpty()) {
            val tree = blendTrees[animator.blendTreeName]
            if (tree != null) {
                val parameter = animator.parameters[tree.parameter]?.let { RotValues.asDouble(it) } ?: 0.0
                val weighted = tree.weights(parameter)
                var pose: Map<String, RotValue> = emptyMap()
                var accumulated = 0.0
                for ((clipName, weight) in weighted) {
                    val clipPose = clips[clipName]?.sample(animator.time) ?: continue
                    pose =
                        if (accumulated == 0.0) {
                            clipPose
                        } else {
                            blendPoses(pose, clipPose, weight / (accumulated + weight))
                        }
                    accumulated += weight
                }
                return pose
            }
        }
        return clips[animator.clipName]?.sample(animator.time) ?: emptyMap()
    }

    private fun applyLayer(
        base: Map<String, RotValue>,
        layerPose: Map<String, RotValue>,
        layer: Layer,
    ): Map<String, RotValue> {
        val out = LinkedHashMap(base)
        for ((property, value) in layerPose) {
            if (layer.mask.isNotEmpty() && property !in layer.mask) continue
            val existing = out[property]
            val existingNumber = existing?.let { RotValues.asDouble(it) }
            val layerNumber = RotValues.asDouble(value)
            out[property] =
                when {
                    layer.additive && existingNumber != null && layerNumber != null ->
                        RotValue.FloatValue(existingNumber + layerNumber * layer.weight)
                    existingNumber != null && layerNumber != null ->
                        RotValue.FloatValue(existingNumber + (layerNumber - existingNumber) * layer.weight)
                    layer.weight >= 0.5 -> RotValues.deepCopy(value)
                    existing != null -> existing
                    else -> RotValues.deepCopy(value)
                }
        }
        return out
    }

    private fun blendPoses(
        from: Map<String, RotValue>,
        to: Map<String, RotValue>,
        weight: Double,
    ): Map<String, RotValue> {
        if (weight <= 0.0) return from
        if (weight >= 1.0) return to
        val out = LinkedHashMap<String, RotValue>()
        for (property in from.keys + to.keys) {
            val a = from[property]
            val b = to[property]
            val aNumber = a?.let { RotValues.asDouble(it) }
            val bNumber = b?.let { RotValues.asDouble(it) }
            out[property] =
                when {
                    aNumber != null && bNumber != null ->
                        RotValue.FloatValue(aNumber + (bNumber - aNumber) * weight)
                    b != null && (a == null || weight >= 0.5) -> RotValues.deepCopy(b)
                    a != null -> RotValues.deepCopy(a)
                    else -> RotValue.NullValue
                }
        }
        return out
    }

    public companion object {
        /** Absolute time tolerance used by tooling/tests. */
        public fun timesNear(
            a: Double,
            b: Double,
            epsilon: Double = 1e-9,
        ): Boolean = abs(a - b) <= epsilon
    }
}
