package dev.ma3d.animation

/**
 * Animation state machine: states playing clips (or blend nodes),
 * transitions gated by parameters (float/bool/trigger), exit-time
 * conditions and crossfade durations, plus independent layers.
 *
 * Parameters are set by gameplay each frame; triggers auto-reset when a
 * transition consumes them (or at frame end when unconsumed, configurable).
 * Evaluation is deterministic: transitions checked in declaration order,
 * at most one per update per layer.
 */

public class AnimParameters {
    private val floats: MutableMap<String, Float> = mutableMapOf()
    private val booleans: MutableMap<String, Boolean> = mutableMapOf()
    private val triggers: MutableSet<String> = mutableSetOf()

    public fun setFloat(
        name: String,
        value: Float,
    ) {
        require(value.isFinite()) { "parameter value must be finite" }
        floats[name] = value
    }

    public fun getFloat(
        name: String,
        default: Float = 0f,
    ): Float = floats[name] ?: default

    public fun setBoolean(
        name: String,
        value: Boolean,
    ) {
        booleans[name] = value
    }

    public fun getBoolean(
        name: String,
        default: Boolean = false,
    ): Boolean = booleans[name] ?: default

    public fun setTrigger(name: String) {
        triggers.add(name)
    }

    public fun resetTrigger(name: String) {
        triggers.remove(name)
    }

    public fun isTriggerSet(name: String): Boolean = name in triggers

    public fun consumeTrigger(name: String): Boolean = triggers.remove(name)

    public fun clearTriggers() {
        triggers.clear()
    }

    public fun floatParameters(): Map<String, Float> = floats.toMap()
}

public sealed interface AnimCondition {
    public fun evaluate(parameters: AnimParameters): Boolean

    /** Trigger conditions consume the trigger when the transition fires. */
    public val triggerName: String? get() = null

    public data class FloatGreater(
        public val parameter: String,
        public val threshold: Float,
    ) : AnimCondition {
        public override fun evaluate(parameters: AnimParameters): Boolean = parameters.getFloat(parameter) > threshold
    }

    public data class FloatLess(
        public val parameter: String,
        public val threshold: Float,
    ) : AnimCondition {
        public override fun evaluate(parameters: AnimParameters): Boolean = parameters.getFloat(parameter) < threshold
    }

    public data class FloatInRange(
        public val parameter: String,
        public val min: Float,
        public val max: Float,
    ) : AnimCondition {
        public override fun evaluate(parameters: AnimParameters): Boolean = parameters.getFloat(parameter) in min..max
    }

    public data class BoolIs(
        public val parameter: String,
        public val value: Boolean,
    ) : AnimCondition {
        public override fun evaluate(parameters: AnimParameters): Boolean = parameters.getBoolean(parameter) == value
    }

    public data class Trigger(
        public val parameter: String,
    ) : AnimCondition {
        public override val triggerName: String get() = parameter

        public override fun evaluate(parameters: AnimParameters): Boolean = parameters.isTriggerSet(parameter)
    }

    public data class All(
        public val conditions: List<AnimCondition>,
    ) : AnimCondition {
        public override fun evaluate(parameters: AnimParameters): Boolean = conditions.all { it.evaluate(parameters) }
    }

    public data class Any(
        public val conditions: List<AnimCondition>,
    ) : AnimCondition {
        public override fun evaluate(parameters: AnimParameters): Boolean = conditions.any { it.evaluate(parameters) }
    }
}

public class AnimState(
    public val name: String,
    public val node: BlendNode,
    public val speed: Float = 1f,
    /** Clip duration used for exit-time/normalised time; from clip when known. */
    public val durationSeconds: Float,
) {
    init {
        require(name.isNotBlank()) { "state name must not be blank" }
        require(durationSeconds > 0f) { "duration must be > 0" }
        require(speed.isFinite()) { "speed must be finite" }
    }

    public companion object {
        public fun ofClip(
            name: String,
            clip: AnimationClip,
            speed: Float = 1f,
        ): AnimState = AnimState(name, BlendNode.ClipNode(clip), speed, clip.durationSeconds)
    }
}

public data class AnimTransition(
    public val fromState: String,
    public val toState: String,
    public val conditions: List<AnimCondition> = emptyList(),
    public val crossfadeSeconds: Float = 0.2f,
    /** Normalised time [0,1] in the source state required before firing. */
    public val exitTimeNormalized: Float? = null,
    /** Cannot be interrupted by another transition while fading. */
    public val interruptible: Boolean = true,
) {
    init {
        require(crossfadeSeconds >= 0f) { "crossfadeSeconds must be >= 0" }
        require(exitTimeNormalized == null || exitTimeNormalized in 0f..1f) {
            "exitTimeNormalized must be in [0, 1]"
        }
    }

    public fun conditionsMet(parameters: AnimParameters): Boolean = conditions.all { it.evaluate(parameters) }

    public fun triggerNames(): List<String> = conditions.mapNotNull { it.triggerName }
}

/**
 * One animation layer: a state machine producing a pose, optionally masked
 * and weighted for compositing over lower layers.
 */
public class AnimLayer(
    public val name: String,
    states: List<AnimState>,
    transitions: List<AnimTransition>,
    public val initialState: String,
    public var weight: Float = 1f,
    public val boneMask: List<Float>? = null,
    public val additive: Boolean = false,
    public val additiveReference: Pose? = null,
) {
    private val stateMap: Map<String, AnimState>
    private val transitionList: List<AnimTransition> = transitions.toList()
    private val anyTransitions: MutableList<AnimTransition> = mutableListOf()

    public var currentStateName: String = initialState
        private set

    private var stateTime: Float = 0f
    private var previousStateName: String? = null
    private var previousStateTime: Float = 0f
    private var fadeDuration: Float = 0f
    private var fadeElapsed: Float = 0f
    private var activeTransition: AnimTransition? = null

    public var transitionCount: Int = 0
        private set

    init {
        require(states.isNotEmpty()) { "layer '$name' needs states" }
        require(states.map { it.name }.distinct().size == states.size) {
            "duplicate state names in layer '$name'"
        }
        stateMap = states.associateBy { it.name }
        require(initialState in stateMap) { "unknown initial state: $initialState" }
        for (transition in transitionList) {
            require(transition.fromState in stateMap) {
                "transition from unknown state: ${transition.fromState}"
            }
            require(transition.toState in stateMap) {
                "transition to unknown state: ${transition.toState}"
            }
        }
        require(weight in 0f..1f) { "layer weight must be in [0, 1]" }
        if (additive) {
            require(additiveReference != null) {
                "additive layer '$name' needs a reference pose"
            }
        }
    }

    public fun currentState(): AnimState = stateMap.getValue(currentStateName)

    public fun stateTime(): Float = stateTime

    /** Normalised time in the current state (wraps for looping clips). */
    public fun normalizedTime(): Float {
        val duration = currentState().durationSeconds
        val t = stateTime / duration
        return t - kotlin.math.floor(t)
    }

    public val isFading: Boolean get() = previousStateName != null

    public fun fadeProgress(): Float =
        if (previousStateName == null || fadeDuration <= 0f) {
            1f
        } else {
            (fadeElapsed / fadeDuration).coerceIn(0f, 1f)
        }

    public fun addAnyTransition(transition: AnimTransition) {
        require(transition.toState in stateMap) {
            "transition to unknown state: ${transition.toState}"
        }
        anyTransitions.add(transition)
    }

    /** Forces a state change with the given crossfade. */
    public fun play(
        stateName: String,
        crossfadeSeconds: Float = 0.2f,
    ) {
        require(stateName in stateMap) { "unknown state: $stateName" }
        require(crossfadeSeconds >= 0f) { "crossfadeSeconds must be >= 0" }
        startTransition(stateName, crossfadeSeconds, null)
    }

    private fun startTransition(
        toState: String,
        crossfadeSeconds: Float,
        transition: AnimTransition?,
    ) {
        if (crossfadeSeconds > 0f && toState != currentStateName) {
            previousStateName = currentStateName
            previousStateTime = stateTime
            fadeDuration = crossfadeSeconds
            fadeElapsed = 0f
        } else {
            previousStateName = null
        }
        currentStateName = toState
        stateTime = 0f
        activeTransition = transition
        transitionCount++
    }

    /**
     * Advances the layer and returns its pose. [parameters] supplies blend
     * parameters and transition conditions.
     */
    public fun update(
        dt: Float,
        parameters: AnimParameters,
    ): Pose {
        require(dt >= 0f) { "dt must be >= 0" }
        // Transition check (skipped while a non-interruptible fade runs).
        val locked = isFading && activeTransition?.interruptible == false
        if (!locked) {
            val candidates =
                anyTransitions +
                    transitionList.filter {
                        it.fromState == currentStateName
                    }
            for (transition in candidates) {
                if (transition.toState == currentStateName) continue
                val exitTime = transition.exitTimeNormalized
                if (exitTime != null &&
                    normalizedTime() < exitTime &&
                    stateTime < currentState().durationSeconds
                ) {
                    continue
                }
                if (transition.conditionsMet(parameters)) {
                    for (trigger in transition.triggerNames()) {
                        parameters.consumeTrigger(trigger)
                    }
                    startTransition(
                        transition.toState,
                        transition.crossfadeSeconds,
                        transition,
                    )
                    break
                }
            }
        }
        stateTime += dt * currentState().speed
        val currentPose =
            currentState().node.evaluate(
                parameters.floatParameters(),
                stateTime,
            )
        val previousName = previousStateName ?: return currentPose
        val previousState = stateMap.getValue(previousName)
        previousStateTime += dt * previousState.speed
        fadeElapsed += dt
        val weight = fadeProgress()
        val previousPose =
            previousState.node.evaluate(
                parameters.floatParameters(),
                previousStateTime,
            )
        val blended = previousPose.blend(currentPose, weight)
        if (weight >= 1f) {
            previousStateName = null
            activeTransition = null
        }
        return blended
    }

    public fun stateNames(): List<String> = stateMap.keys.sorted()
}

/**
 * Full animator: ordered layers composited bottom-up. Layer 0 is the base;
 * higher layers blend over it with their mask/weight, or additively.
 */
public class Animator(
    public val layers: List<AnimLayer>,
    public val parameters: AnimParameters = AnimParameters(),
) {
    init {
        require(layers.isNotEmpty()) { "animator needs at least one layer" }
        require(layers.map { it.name }.distinct().size == layers.size) {
            "duplicate layer names"
        }
    }

    public fun layer(name: String): AnimLayer =
        layers.firstOrNull { it.name == name }
            ?: throw IllegalArgumentException("unknown layer: $name")

    public fun setFloat(
        name: String,
        value: Float,
    ) {
        parameters.setFloat(name, value)
    }

    public fun setBoolean(
        name: String,
        value: Boolean,
    ) {
        parameters.setBoolean(name, value)
    }

    public fun setTrigger(name: String) {
        parameters.setTrigger(name)
    }

    /** Advances all layers and composites the final pose. */
    public fun update(dt: Float): Pose {
        var result = layers.first().update(dt, parameters)
        for (layer in layers.drop(1)) {
            if (layer.weight <= 0f) {
                layer.update(dt, parameters)
                continue
            }
            val layerPose = layer.update(dt, parameters)
            result =
                when {
                    layer.additive ->
                        PoseBlending.applyAdditive(
                            result,
                            layerPose,
                            layer.additiveReference!!,
                            layer.weight,
                        )
                    layer.boneMask != null ->
                        PoseBlending.blendMasked(
                            result,
                            layerPose,
                            layer.boneMask.map { it * layer.weight },
                        )
                    else -> result.blend(layerPose, layer.weight)
                }
        }
        return result
    }
}
