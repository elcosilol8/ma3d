package dev.ma3d.animation

import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max

// Facial performance: FACS action units, emotion blending, viseme
// coarticulation, gaze and blink behaviour.
//
// The face is driven by action-unit weights in [0,1] (Ekman's FACS), which
// map to blendshape weights through a rig table -- the same performance
// drives any character whose rig declares the mapping. Emotions are AU
// presets blended with weights; speech drives visemes with coarticulation
// (neighbouring phonemes bleed into each other, as real mouths do); gaze
// combines target tracking with saccades and blink scheduling. Everything
// advances on the fixed animation step with seeded randomness, so a
// cinematic replays frame-identically.

/** FACS action units used by Ma3d faces (subset covering expression+speech). */
public enum class ActionUnit {
    INNER_BROW_RAISE,
    OUTER_BROW_RAISE,
    BROW_LOWER,
    UPPER_LID_RAISE,
    CHEEK_RAISE,
    LID_TIGHTEN,
    NOSE_WRINKLE,
    UPPER_LIP_RAISE,
    LIP_CORNER_PULL,
    CHEEK_PUFF,
    LIP_CORNER_DEPRESS,
    CHIN_RAISE,
    LIP_STRETCH,
    LIP_TIGHTEN,
    LIP_PRESS,
    LIPS_PART,
    JAW_DROP,
    LIP_SUCK,
    EYE_CLOSED_LEFT,
    EYE_CLOSED_RIGHT,
    WINK_LEFT,
    WINK_RIGHT,
    GAZE_LEFT,
    GAZE_RIGHT,
    GAZE_UP,
    GAZE_DOWN,
}

/** Immutable set of AU weights; missing units are 0. */
public class ActionUnitPose(
    weights: Map<ActionUnit, Float> = emptyMap(),
) {
    private val weights: Map<ActionUnit, Float> =
        weights.mapValues { (_, value) -> value.coerceIn(0f, 1f) }

    public fun weight(unit: ActionUnit): Float = weights[unit] ?: 0f

    public fun activeUnits(): Map<ActionUnit, Float> = weights.filterValues { it > 0.001f }

    public fun with(
        unit: ActionUnit,
        value: Float,
    ): ActionUnitPose = ActionUnitPose(weights + (unit to value.coerceIn(0f, 1f)))

    /** Linear blend toward [other]; the workhorse of expression transitions. */
    public fun blend(
        other: ActionUnitPose,
        t: Float,
    ): ActionUnitPose {
        val clamped = t.coerceIn(0f, 1f)
        val result = mutableMapOf<ActionUnit, Float>()
        for (unit in ActionUnit.entries) {
            val value = weight(unit) + (other.weight(unit) - weight(unit)) * clamped
            if (value > 0.0001f) result[unit] = value
        }
        return ActionUnitPose(result)
    }

    /** Adds [other] scaled by [scale], clamped per unit (layered emotions). */
    public fun addScaled(
        other: ActionUnitPose,
        scale: Float,
    ): ActionUnitPose {
        val result = mutableMapOf<ActionUnit, Float>()
        for (unit in ActionUnit.entries) {
            val value = (weight(unit) + other.weight(unit) * scale).coerceIn(0f, 1f)
            if (value > 0.0001f) result[unit] = value
        }
        return ActionUnitPose(result)
    }

    /** Maximum of two poses per unit (blink over expression, speech over idle). */
    public fun maxWith(other: ActionUnitPose): ActionUnitPose {
        val result = mutableMapOf<ActionUnit, Float>()
        for (unit in ActionUnit.entries) {
            val value = max(weight(unit), other.weight(unit))
            if (value > 0.0001f) result[unit] = value
        }
        return ActionUnitPose(result)
    }

    /** Overall expression intensity: mean of active weights. */
    public fun intensity(): Float {
        val active = activeUnits()
        if (active.isEmpty()) return 0f
        return active.values.sum() / active.size
    }

    public companion object {
        public val NEUTRAL: ActionUnitPose = ActionUnitPose()

        public fun of(vararg weights: Pair<ActionUnit, Float>): ActionUnitPose = ActionUnitPose(mapOf(*weights))
    }
}

/** Named emotions as AU presets (Ekman basic six plus common game states). */
public enum class Emotion {
    NEUTRAL,
    HAPPY,
    SAD,
    ANGRY,
    FEARFUL,
    SURPRISED,
    DISGUSTED,
    CONTEMPT,
    PAIN,
    DETERMINED,
    EXHAUSTED,
    SMUG,
}

public object EmotionPresets {
    public fun pose(emotion: Emotion): ActionUnitPose =
        when (emotion) {
            Emotion.NEUTRAL -> ActionUnitPose.NEUTRAL
            Emotion.HAPPY ->
                ActionUnitPose.of(
                    ActionUnit.CHEEK_RAISE to 0.7f,
                    ActionUnit.LIP_CORNER_PULL to 0.85f,
                    ActionUnit.LID_TIGHTEN to 0.3f,
                )
            Emotion.SAD ->
                ActionUnitPose.of(
                    ActionUnit.INNER_BROW_RAISE to 0.8f,
                    ActionUnit.LIP_CORNER_DEPRESS to 0.7f,
                    ActionUnit.CHIN_RAISE to 0.4f,
                )
            Emotion.ANGRY ->
                ActionUnitPose.of(
                    ActionUnit.BROW_LOWER to 0.9f,
                    ActionUnit.UPPER_LID_RAISE to 0.5f,
                    ActionUnit.LID_TIGHTEN to 0.6f,
                    ActionUnit.LIP_PRESS to 0.7f,
                )
            Emotion.FEARFUL ->
                ActionUnitPose.of(
                    ActionUnit.INNER_BROW_RAISE to 0.7f,
                    ActionUnit.OUTER_BROW_RAISE to 0.7f,
                    ActionUnit.BROW_LOWER to 0.4f,
                    ActionUnit.UPPER_LID_RAISE to 0.8f,
                    ActionUnit.LIP_STRETCH to 0.7f,
                    ActionUnit.JAW_DROP to 0.3f,
                )
            Emotion.SURPRISED ->
                ActionUnitPose.of(
                    ActionUnit.INNER_BROW_RAISE to 0.8f,
                    ActionUnit.OUTER_BROW_RAISE to 0.9f,
                    ActionUnit.UPPER_LID_RAISE to 0.9f,
                    ActionUnit.JAW_DROP to 0.6f,
                    ActionUnit.LIPS_PART to 0.5f,
                )
            Emotion.DISGUSTED ->
                ActionUnitPose.of(
                    ActionUnit.NOSE_WRINKLE to 0.9f,
                    ActionUnit.UPPER_LIP_RAISE to 0.7f,
                    ActionUnit.BROW_LOWER to 0.4f,
                    ActionUnit.LIP_CORNER_DEPRESS to 0.4f,
                )
            Emotion.CONTEMPT ->
                ActionUnitPose.of(
                    ActionUnit.LIP_CORNER_PULL to 0.45f,
                    ActionUnit.CHEEK_RAISE to 0.25f,
                    ActionUnit.LID_TIGHTEN to 0.35f,
                )
            Emotion.PAIN ->
                ActionUnitPose.of(
                    ActionUnit.BROW_LOWER to 0.8f,
                    ActionUnit.CHEEK_RAISE to 0.6f,
                    ActionUnit.LID_TIGHTEN to 0.8f,
                    ActionUnit.NOSE_WRINKLE to 0.5f,
                    ActionUnit.LIP_STRETCH to 0.6f,
                    ActionUnit.EYE_CLOSED_LEFT to 0.5f,
                    ActionUnit.EYE_CLOSED_RIGHT to 0.5f,
                )
            Emotion.DETERMINED ->
                ActionUnitPose.of(
                    ActionUnit.BROW_LOWER to 0.55f,
                    ActionUnit.LID_TIGHTEN to 0.5f,
                    ActionUnit.LIP_TIGHTEN to 0.6f,
                    ActionUnit.CHIN_RAISE to 0.3f,
                )
            Emotion.EXHAUSTED ->
                ActionUnitPose.of(
                    ActionUnit.INNER_BROW_RAISE to 0.35f,
                    ActionUnit.EYE_CLOSED_LEFT to 0.35f,
                    ActionUnit.EYE_CLOSED_RIGHT to 0.35f,
                    ActionUnit.JAW_DROP to 0.25f,
                    ActionUnit.LIPS_PART to 0.3f,
                )
            Emotion.SMUG ->
                ActionUnitPose.of(
                    ActionUnit.LIP_CORNER_PULL to 0.5f,
                    ActionUnit.CHEEK_RAISE to 0.3f,
                    ActionUnit.LID_TIGHTEN to 0.4f,
                    ActionUnit.OUTER_BROW_RAISE to 0.25f,
                )
        }

    /**
     * Weighted emotion mix (e.g. 0.7 happy + 0.3 surprised = delighted).
     * Weights need not sum to 1; they scale each preset's contribution.
     */
    public fun mix(weighted: List<Pair<Emotion, Float>>): ActionUnitPose {
        var result = ActionUnitPose.NEUTRAL
        for ((emotion, weight) in weighted) {
            require(weight >= 0f) { "emotion weight must be >= 0" }
            result = result.addScaled(pose(emotion), weight)
        }
        return result
    }
}

/**
 * Maps action units to a character's blendshape names. One AU may drive
 * several shapes (left/right splits) with individual scales.
 */
public class FacialRigMapping(
    private val mapping: Map<ActionUnit, List<Pair<String, Float>>>,
) {
    public fun blendshapeWeights(pose: ActionUnitPose): Map<String, Float> {
        val result = mutableMapOf<String, Float>()
        for ((unit, targets) in mapping) {
            val weight = pose.weight(unit)
            if (weight <= 0.0001f) continue
            for ((shapeName, scale) in targets) {
                result[shapeName] =
                    ((result[shapeName] ?: 0f) + weight * scale).coerceIn(0f, 1f)
            }
        }
        return result
    }

    public fun shapeNames(): Set<String> = mapping.values.flatMap { targets -> targets.map { it.first } }.toSet()

    public companion object {
        /** ARKit-style blendshape names, the common interchange target. */
        public fun arkitStyle(): FacialRigMapping =
            FacialRigMapping(
                mapOf(
                    ActionUnit.INNER_BROW_RAISE to listOf("browInnerUp" to 1f),
                    ActionUnit.OUTER_BROW_RAISE to
                        listOf("browOuterUpLeft" to 1f, "browOuterUpRight" to 1f),
                    ActionUnit.BROW_LOWER to
                        listOf("browDownLeft" to 1f, "browDownRight" to 1f),
                    ActionUnit.CHEEK_RAISE to
                        listOf("cheekSquintLeft" to 1f, "cheekSquintRight" to 1f),
                    ActionUnit.NOSE_WRINKLE to listOf("noseSneerLeft" to 1f, "noseSneerRight" to 1f),
                    ActionUnit.UPPER_LIP_RAISE to listOf("mouthUpperUpLeft" to 1f, "mouthUpperUpRight" to 1f),
                    ActionUnit.LIP_CORNER_PULL to listOf("mouthSmileLeft" to 1f, "mouthSmileRight" to 1f),
                    ActionUnit.LIP_CORNER_DEPRESS to listOf("mouthFrownLeft" to 1f, "mouthFrownRight" to 1f),
                    ActionUnit.JAW_DROP to listOf("jawOpen" to 1f),
                    ActionUnit.LIPS_PART to listOf("mouthClose" to -0.5f),
                    ActionUnit.LIP_PRESS to listOf("mouthPressLeft" to 1f, "mouthPressRight" to 1f),
                    ActionUnit.EYE_CLOSED_LEFT to listOf("eyeBlinkLeft" to 1f),
                    ActionUnit.EYE_CLOSED_RIGHT to listOf("eyeBlinkRight" to 1f),
                    ActionUnit.CHEEK_PUFF to listOf("cheekPuff" to 1f),
                    ActionUnit.CHIN_RAISE to listOf("mouthShrugLower" to 1f),
                ),
            )
    }
}

/** Speech visemes (mouth shapes) for lip-sync. */
public enum class SpeechViseme {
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
    E,
    I,
    O,
    U,
}

/** One timed viseme key from a dialogue line. */
public data class VisemeCue(
    public val timeSeconds: Float,
    public val viseme: SpeechViseme,
    public val intensity: Float = 1f,
) {
    init {
        require(timeSeconds >= 0f) { "cue time must be >= 0" }
        require(intensity in 0f..1f) { "cue intensity must be in [0,1]" }
    }
}

/**
 * Viseme track with coarticulation: each cue influences a window around its
 * time with a raised-cosine kernel, so mouth shapes blend into neighbours
 * instead of snapping. Dominance weighting (strong shapes like PP/O resist
 * being washed out) follows the Cohen-Massaro model in simplified form.
 */
public class VisemeTrack(
    cues: List<VisemeCue>,
    public val coarticulationWindowSeconds: Float = 0.18f,
) {
    private val cues: List<VisemeCue> = cues.sortedBy { it.timeSeconds }

    init {
        require(coarticulationWindowSeconds > 0f) { "coarticulation window must be positive" }
    }

    public fun duration(): Float = cues.lastOrNull()?.timeSeconds ?: 0f

    /** Viseme weights at [timeSeconds]; sums to at most ~1. */
    public fun weightsAt(timeSeconds: Float): Map<SpeechViseme, Float> {
        val result = mutableMapOf<SpeechViseme, Float>()
        for (cue in cues) {
            val distance = abs(timeSeconds - cue.timeSeconds)
            if (distance >= coarticulationWindowSeconds) continue
            val normalized = distance / coarticulationWindowSeconds
            // Raised cosine kernel.
            val kernel = 0.5f * (1f + kotlin.math.cos(normalized * PI))
            val dominance = dominanceOf(cue.viseme)
            val weight = kernel * cue.intensity * dominance
            result[cue.viseme] = max(result[cue.viseme] ?: 0f, weight)
        }
        // Normalise so overlapping cues do not overdrive the mouth.
        val total = result.values.sum()
        if (total > 1f) {
            for (key in result.keys.toList()) {
                result[key] = result.getValue(key) / total
            }
        }
        return result
    }

    /** Converts viseme weights to action units (jaw, lips) for the face. */
    public fun actionUnitsAt(timeSeconds: Float): ActionUnitPose {
        var pose = ActionUnitPose.NEUTRAL
        for ((viseme, weight) in weightsAt(timeSeconds)) {
            pose = pose.addScaled(visemePose(viseme), weight)
        }
        return pose
    }

    private fun dominanceOf(viseme: SpeechViseme): Float =
        when (viseme) {
            SpeechViseme.PP, SpeechViseme.O, SpeechViseme.U -> 1.3f
            SpeechViseme.AA -> 1.15f
            SpeechViseme.SILENCE -> 0.8f
            else -> 1f
        }

    private fun visemePose(viseme: SpeechViseme): ActionUnitPose =
        when (viseme) {
            SpeechViseme.SILENCE -> ActionUnitPose.NEUTRAL
            SpeechViseme.PP ->
                ActionUnitPose.of(ActionUnit.LIP_PRESS to 0.9f, ActionUnit.LIP_TIGHTEN to 0.4f)
            SpeechViseme.FF ->
                ActionUnitPose.of(ActionUnit.UPPER_LIP_RAISE to 0.3f, ActionUnit.LIP_TIGHTEN to 0.5f)
            SpeechViseme.TH ->
                ActionUnitPose.of(ActionUnit.LIPS_PART to 0.5f, ActionUnit.JAW_DROP to 0.2f)
            SpeechViseme.DD ->
                ActionUnitPose.of(ActionUnit.LIPS_PART to 0.6f, ActionUnit.JAW_DROP to 0.35f)
            SpeechViseme.KK ->
                ActionUnitPose.of(ActionUnit.LIPS_PART to 0.7f, ActionUnit.JAW_DROP to 0.45f)
            SpeechViseme.CH ->
                ActionUnitPose.of(ActionUnit.LIP_STRETCH to 0.4f, ActionUnit.JAW_DROP to 0.3f)
            SpeechViseme.SS ->
                ActionUnitPose.of(ActionUnit.LIP_STRETCH to 0.55f, ActionUnit.LIP_TIGHTEN to 0.3f)
            SpeechViseme.NN ->
                ActionUnitPose.of(ActionUnit.LIPS_PART to 0.4f, ActionUnit.JAW_DROP to 0.25f)
            SpeechViseme.RR ->
                ActionUnitPose.of(ActionUnit.LIP_STRETCH to 0.3f, ActionUnit.JAW_DROP to 0.3f)
            SpeechViseme.AA ->
                ActionUnitPose.of(ActionUnit.JAW_DROP to 0.85f, ActionUnit.LIPS_PART to 0.8f)
            SpeechViseme.E ->
                ActionUnitPose.of(ActionUnit.LIP_STRETCH to 0.6f, ActionUnit.JAW_DROP to 0.35f)
            SpeechViseme.I ->
                ActionUnitPose.of(ActionUnit.LIP_STRETCH to 0.75f, ActionUnit.JAW_DROP to 0.15f)
            SpeechViseme.O ->
                ActionUnitPose.of(ActionUnit.JAW_DROP to 0.55f, ActionUnit.LIP_SUCK to 0.4f)
            SpeechViseme.U ->
                ActionUnitPose.of(ActionUnit.JAW_DROP to 0.3f, ActionUnit.LIP_SUCK to 0.7f)
        }

    private companion object {
        const val PI: Float = 3.141592653589793f
    }
}

/**
 * Gaze controller: smooth pursuit of a target with saccadic jumps when the
 * error is large, plus blink scheduling (rate rises with exertion/fear,
 * suppressed while speaking emphatically -- simplified to parameters).
 * Deterministic given the seed: blink/saccade timing draws from an internal
 * SplitMix64 stream.
 */
public class GazeController(
    seed: Long,
    public val maxYawRadians: Float = 0.6f,
    public val maxPitchRadians: Float = 0.45f,
    public val pursuitRate: Float = 8f,
    public val saccadeThresholdRadians: Float = 0.25f,
) {
    private var rngState: Long = seed
    private var timeToNextBlink: Float = 2f
    private var blinkPhase: Float = -1f
    private var timeToNextSaccade: Float = 1f
    private var saccadeOffset: Vec2 = Vec2.ZERO

    /** Current gaze direction as (yaw, pitch) radians, character-local. */
    public var gaze: Vec2 = Vec2.ZERO
        private set

    /** Blink closure in [0,1]; 1 = fully closed. */
    public var blinkClosure: Float = 0f
        private set

    public var blinksPerMinute: Float = 17f

    init {
        require(maxYawRadians > 0f && maxPitchRadians > 0f) { "gaze limits must be positive" }
        require(pursuitRate > 0f) { "pursuitRate must be positive" }
    }

    private fun nextRandomFloat(): Float {
        rngState += GOLDEN
        var z = rngState
        z = (z xor (z ushr 30)) * MIX_A
        z = (z xor (z ushr 27)) * MIX_B
        z = z xor (z ushr 31)
        return (z ushr 40).toFloat() / (1 shl 24).toFloat()
    }

    /**
     * Advances gaze toward [targetYawPitch] (character-local radians) and
     * updates blinking. Returns the AU pose contribution (gaze + blink).
     */
    public fun update(
        dt: Float,
        targetYawPitch: Vec2,
    ): ActionUnitPose {
        require(dt >= 0f) { "dt must be >= 0" }
        val clampedTarget =
            Vec2(
                targetYawPitch.x.coerceIn(-maxYawRadians, maxYawRadians),
                targetYawPitch.y.coerceIn(-maxPitchRadians, maxPitchRadians),
            )
        // Idle saccades: small random offsets when fixating.
        timeToNextSaccade -= dt
        if (timeToNextSaccade <= 0f) {
            timeToNextSaccade = 0.4f + nextRandomFloat() * 1.6f
            saccadeOffset =
                Vec2(
                    (nextRandomFloat() - 0.5f) * 0.06f,
                    (nextRandomFloat() - 0.5f) * 0.04f,
                )
        }
        val desired = clampedTarget + saccadeOffset
        val error = desired - gaze
        gaze =
            if (error.length() > saccadeThresholdRadians) {
                // Saccade: jump most of the way in one step.
                gaze + error * 0.85f
            } else {
                val factor = 1f - exp(-pursuitRate * dt)
                gaze + error * factor
            }
        updateBlink(dt)
        return actionUnits()
    }

    private fun updateBlink(dt: Float) {
        if (blinkPhase >= 0f) {
            blinkPhase += dt / BLINK_DURATION
            blinkClosure =
                when {
                    blinkPhase < 0.4f -> blinkPhase / 0.4f
                    blinkPhase < 1f -> 1f - (blinkPhase - 0.4f) / 0.6f
                    else -> 0f
                }
            if (blinkPhase >= 1f) {
                blinkPhase = -1f
                blinkClosure = 0f
                val meanInterval = 60f / max(1f, blinksPerMinute)
                timeToNextBlink = meanInterval * (0.5f + nextRandomFloat())
            }
        } else {
            timeToNextBlink -= dt
            if (timeToNextBlink <= 0f) blinkPhase = 0f
        }
    }

    /** Forces a blink now (emphasis, impact, dialogue beat). */
    public fun blinkNow() {
        if (blinkPhase < 0f) blinkPhase = 0f
    }

    public fun actionUnits(): ActionUnitPose {
        val weights = mutableMapOf<ActionUnit, Float>()
        if (gaze.x > 0.01f) weights[ActionUnit.GAZE_RIGHT] = (gaze.x / maxYawRadians).coerceIn(0f, 1f)
        if (gaze.x < -0.01f) weights[ActionUnit.GAZE_LEFT] = (-gaze.x / maxYawRadians).coerceIn(0f, 1f)
        if (gaze.y > 0.01f) weights[ActionUnit.GAZE_UP] = (gaze.y / maxPitchRadians).coerceIn(0f, 1f)
        if (gaze.y < -0.01f) weights[ActionUnit.GAZE_DOWN] = (-gaze.y / maxPitchRadians).coerceIn(0f, 1f)
        if (blinkClosure > 0.001f) {
            weights[ActionUnit.EYE_CLOSED_LEFT] = blinkClosure
            weights[ActionUnit.EYE_CLOSED_RIGHT] = blinkClosure
        }
        return ActionUnitPose(weights)
    }

    /** World gaze direction from character yaw + local gaze. */
    public fun worldDirection(characterYaw: Float): Vec3 {
        val yaw = characterYaw + gaze.x
        val pitch = gaze.y
        return Vec3(
            -kotlin.math.sin(yaw) * kotlin.math.cos(pitch),
            kotlin.math.sin(pitch),
            -kotlin.math.cos(yaw) * kotlin.math.cos(pitch),
        )
    }

    private companion object {
        const val BLINK_DURATION: Float = 0.22f
        const val GOLDEN: Long = -7046029254386353131L
        const val MIX_A: Long = -4658895280553007687L
        const val MIX_B: Long = -7723592293110705685L
    }
}

/**
 * Composes the full facial performance each frame: emotion base, speech
 * layer (max-blended so lips win), gaze/blink layer, with expression
 * transitions smoothed by critically damped approach rates per layer.
 */
public class FacialPerformance(
    seed: Long = 0L,
) {
    public val gaze: GazeController = GazeController(seed)
    private var currentEmotion: ActionUnitPose = ActionUnitPose.NEUTRAL
    private var targetEmotion: ActionUnitPose = ActionUnitPose.NEUTRAL

    /** How fast expressions change (1/s exponential rate). */
    public var emotionRate: Float = 5f

    public fun setEmotion(
        emotion: Emotion,
        intensity: Float = 1f,
    ) {
        require(intensity in 0f..1f) { "intensity must be in [0,1]" }
        targetEmotion =
            EmotionPresets
                .pose(emotion)
                .addScaled(ActionUnitPose.NEUTRAL, 0f)
                .blend(ActionUnitPose.NEUTRAL, 1f - intensity)
    }

    public fun setEmotionPose(pose: ActionUnitPose) {
        targetEmotion = pose
    }

    /**
     * Advances and returns the composed AU pose. [speech] is the viseme AU
     * pose for this frame (or NEUTRAL when silent).
     */
    public fun update(
        dt: Float,
        speech: ActionUnitPose = ActionUnitPose.NEUTRAL,
        gazeTarget: Vec2 = Vec2.ZERO,
    ): ActionUnitPose {
        require(dt >= 0f) { "dt must be >= 0" }
        val factor = 1f - exp(-emotionRate * dt)
        currentEmotion = currentEmotion.blend(targetEmotion, factor)
        val gazePose = gaze.update(dt, gazeTarget)
        return currentEmotion.maxWith(speech).maxWith(gazePose)
    }

    public fun currentEmotionPose(): ActionUnitPose = currentEmotion

    /** Snaps emotion immediately (cutscene start, teleport). */
    public fun snapEmotion() {
        currentEmotion = targetEmotion
    }
}
