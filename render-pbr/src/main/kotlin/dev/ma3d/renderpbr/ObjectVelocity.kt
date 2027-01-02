package dev.ma3d.renderpbr

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import dev.ma3d.math.Vec4
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Per-object velocity for TAA (wave 8).
 *
 * Wave 7 shipped TAA whose velocity buffer was camera-only: a moving
 * object in a static camera reprojected history as if it had not moved,
 * which is exactly where ghosting is worst. This file is the CPU
 * definition of the object-velocity pass the GPU mirrors:
 *
 *  - every renderable carries previous + current model matrices (and,
 *    for skinned/morphing meshes, previous + current deformation), so a
 *    vertex projects through both frames and the difference is its
 *    motion vector in UV space (currentUv - previousUv, the convention
 *    TemporalUpscaling and TaaResolver already use);
 *  - a tracker owns the previous frame's poses, detects teleports,
 *    spawns and scale pops, and marks history invalid per object
 *    instead of resetting the whole accumulator;
 *  - a CPU rasterizer fills a velocity/depth/object-id/reactive buffer
 *    with perspective-correct interpolation, tile dilation by closest
 *    depth (foreground motion wins at silhouettes) and a disocclusion
 *    mask, so the resolve can be golden-tested without a GPU;
 *  - the object-aware resolve rejects history when the reprojected
 *    texel belongs to a different object, not only when depth differs:
 *    two coplanar surfaces sliding past each other have equal depth and
 *    different colour, and depth-only rejection ghosts there.
 *
 * Honest limit: this defines and tests the math. The Vulkan velocity
 * prepass that fills the same buffer on device lives in gpu-lwjgl
 * (ObjectVelocityGpu); until CI lavapipe runs it, only the CPU
 * reference and the SPIR-V structure are verified locally.
 */

/** How a renderable deforms between frames; drives the velocity variant. */
public enum class VelocityObjectKind {
    /** Never moves; velocity is camera motion only, history always valid. */
    STATIC,

    /** Whole-object transform changes (vehicles, doors, projectiles). */
    RIGID,

    /** Bone palette changes; previous bones are required for correctness. */
    SKINNED,

    /** Morph-target weights change (faces, cloth approximations). */
    MORPH,

    /** Procedural vertex displacement (foliage wind) with no pose change. */
    PROCEDURAL,

    /** Particles/transparents: no stable surface, force reactive history. */
    TRANSPARENT,
}

/** Why an object's history may not be trusted this frame. */
public enum class HistoryInvalidReason {
    NONE,
    SPAWNED,
    TELEPORTED,
    ROTATED_TOO_FAST,
    SCALE_POP,
    KIND_CHANGED,
    CAMERA_CUT,
    EXPLICIT_RESET,
}

/** One object's pose for one frame, as the scene graph reports it. */
public data class ObjectPose(
    public val objectId: Int,
    public val model: Mat4,
    public val kind: VelocityObjectKind = VelocityObjectKind.RIGID,
    /** 0..1: 1 forces fresh colour in the resolve (transparents, FX). */
    public val reactive: Float = 0f,
    /** World-space centre, for teleport distance when matrices are scaled. */
    public val worldCenter: Vec3? = null,
) {
    init {
        require(objectId >= 0) { "objectId must be >= 0 (0 is sky/background)" }
        require(reactive in 0f..1f) { "reactive must be in [0, 1]" }
    }

    /** Translation column of the model matrix. */
    public fun translation(): Vec3 = worldCenter ?: Vec3(model[0, 3], model[1, 3], model[2, 3])

    /** Largest basis-column length: a robust uniform-scale estimate. */
    public fun scaleEstimate(): Float {
        var best = 0f
        for (col in 0..2) {
            val length = sqrt(model[0, col] * model[0, col] + model[1, col] * model[1, col] + model[2, col] * model[2, col])
            best = max(best, length)
        }
        return best
    }

    /** Normalized X basis, for rotation-delta estimation. */
    public fun basisX(): Vec3 {
        val axis = Vec3(model[0, 0], model[1, 0], model[2, 0])
        val length = axis.length()
        return if (length > 1e-8f) axis / length else Vec3.UNIT_X
    }
}

/** Previous + current pose of one object plus its history verdict. */
public data class ObjectMotionState(
    public val objectId: Int,
    public val kind: VelocityObjectKind,
    public val previousModel: Mat4,
    public val currentModel: Mat4,
    public val reactive: Float,
    public val invalidReason: HistoryInvalidReason,
    /** World units the object centre moved this frame. */
    public val translationDelta: Float,
    /** Radians the X basis rotated this frame (lower bound on rotation). */
    public val rotationDelta: Float,
) {
    public val historyValid: Boolean
        get() = invalidReason == HistoryInvalidReason.NONE

    /** Reactive weight the resolve must use: invalid history is fully reactive. */
    public fun effectiveReactive(): Float = if (historyValid) reactive else 1f
}

/** Tuning for teleport/pop detection. Distances are world units. */
public data class VelocityTrackerSettings(
    /** Centre movement above which history is a different place, not motion. */
    public val teleportDistance: Float = 4f,
    /** Basis rotation (radians/frame) above which reprojection is unreliable. */
    public val maxRotationPerFrame: Float = 1.2f,
    /** Scale ratio change (e.g. 0.25 = +/-25%) treated as a pop. */
    public val maxScaleChangeRatio: Float = 0.25f,
    /** Frames an unseen object is kept before its pose is forgotten. */
    public val staleFrames: Int = 4,
) {
    init {
        require(teleportDistance > 0f) { "teleportDistance must be positive" }
        require(maxRotationPerFrame > 0f) { "maxRotationPerFrame must be positive" }
        require(maxScaleChangeRatio in 0f..2f) { "maxScaleChangeRatio must be in [0, 2]" }
        require(staleFrames >= 0) { "staleFrames must be >= 0" }
    }
}

/** Per-frame summary of tracker decisions, for HUD/debug reporting. */
public data class VelocityTrackerStats(
    public val objects: Int,
    public val spawned: Int,
    public val teleported: Int,
    public val invalidHistory: Int,
    public val despawned: Int,
    public val maxTranslationDelta: Float,
) {
    public fun describe(): String =
        "objectVelocity objects=$objects spawned=$spawned teleported=$teleported " +
            "invalid=$invalidHistory despawned=$despawned maxDelta=${"%.3f".format(maxTranslationDelta)}"
}

/**
 * Owns previous poses across frames. Feed the visible (or all simulated)
 * objects once per frame; get back motion states whose previous model is
 * last frame's current model. A camera cut invalidates everything for
 * one frame without forgetting poses, so the next frame is valid again.
 */
public class ObjectVelocityTracker(
    public val settings: VelocityTrackerSettings = VelocityTrackerSettings(),
) {
    private class Entry(
        var pose: ObjectPose,
        var lastSeenFrame: Long,
    )

    private val entries = HashMap<Int, Entry>()
    private var cameraCutPending: Boolean = false
    private var explicitResetPending: Boolean = false

    public var frameIndex: Long = 0
        private set

    public var lastStats: VelocityTrackerStats? = null
        private set

    public val trackedCount: Int
        get() = entries.size

    /** Next [update] marks every object CAMERA_CUT (poses are kept). */
    public fun notifyCameraCut() {
        cameraCutPending = true
    }

    /** Next [update] marks every object EXPLICIT_RESET and forgets poses. */
    public fun reset() {
        explicitResetPending = true
    }

    public fun forget(objectId: Int) {
        entries.remove(objectId)
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod")
    public fun update(poses: List<ObjectPose>): List<ObjectMotionState> {
        frameIndex++
        if (explicitResetPending) {
            entries.clear()
            explicitResetPending = false
        }
        val cut = cameraCutPending
        cameraCutPending = false
        var spawned = 0
        var teleported = 0
        var invalid = 0
        var maxDelta = 0f
        val seen = HashSet<Int>()
        val states = ArrayList<ObjectMotionState>(poses.size)
        for (pose in poses) {
            require(seen.add(pose.objectId)) { "duplicate objectId ${pose.objectId} in one frame" }
            val entry = entries[pose.objectId]
            val state =
                if (entry == null) {
                    spawned++
                    ObjectMotionState(
                        objectId = pose.objectId,
                        kind = pose.kind,
                        previousModel = pose.model,
                        currentModel = pose.model,
                        reactive = pose.reactive,
                        invalidReason = HistoryInvalidReason.SPAWNED,
                        translationDelta = 0f,
                        rotationDelta = 0f,
                    )
                } else {
                    val previous = entry.pose
                    val translationDelta = previous.translation().distanceTo(pose.translation())
                    val rotationDelta =
                        acos(previous.basisX().dot(pose.basisX()).coerceIn(-1f, 1f))
                    val prevScale = max(previous.scaleEstimate(), 1e-8f)
                    val scaleChange = abs(pose.scaleEstimate() / prevScale - 1f)
                    val reason =
                        when {
                            cut -> HistoryInvalidReason.CAMERA_CUT
                            previous.kind != pose.kind -> HistoryInvalidReason.KIND_CHANGED
                            pose.kind != VelocityObjectKind.STATIC &&
                                translationDelta > settings.teleportDistance ->
                                HistoryInvalidReason.TELEPORTED
                            pose.kind != VelocityObjectKind.STATIC &&
                                rotationDelta > settings.maxRotationPerFrame ->
                                HistoryInvalidReason.ROTATED_TOO_FAST
                            scaleChange > settings.maxScaleChangeRatio -> HistoryInvalidReason.SCALE_POP
                            else -> HistoryInvalidReason.NONE
                        }
                    if (reason == HistoryInvalidReason.TELEPORTED) teleported++
                    maxDelta = max(maxDelta, translationDelta)
                    ObjectMotionState(
                        objectId = pose.objectId,
                        kind = pose.kind,
                        previousModel = previous.model,
                        currentModel = pose.model,
                        reactive = pose.reactive,
                        invalidReason = reason,
                        translationDelta = translationDelta,
                        rotationDelta = rotationDelta,
                    )
                }
            if (!state.historyValid) invalid++
            states.add(state)
            val existing = entries[pose.objectId]
            if (existing == null) {
                entries[pose.objectId] = Entry(pose, frameIndex)
            } else {
                existing.pose = pose
                existing.lastSeenFrame = frameIndex
            }
        }
        var despawned = 0
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            if (frameIndex - entry.lastSeenFrame > settings.staleFrames) {
                iterator.remove()
                despawned++
            }
        }
        lastStats =
            VelocityTrackerStats(
                objects = states.size,
                spawned = spawned,
                teleported = teleported,
                invalidHistory = invalid,
                despawned = despawned,
                maxTranslationDelta = maxDelta,
            )
        return states
    }
}

/** Four-bone skin weights for one vertex (indices into a bone palette). */
public data class SkinWeights(
    public val boneIndices: IntArray,
    public val weights: FloatArray,
) {
    init {
        require(boneIndices.size == weights.size && boneIndices.isNotEmpty()) { "skin weights size mismatch" }
        require(boneIndices.size <= 4) { "at most 4 bone influences per vertex" }
        require(weights.all { it >= 0f }) { "skin weights must be >= 0" }
    }

    /** Weights renormalized to sum 1 (zero-sum falls back to first bone). */
    public fun normalizedWeights(): FloatArray {
        val sum = weights.sum()
        if (sum <= 1e-8f) return FloatArray(weights.size) { if (it == 0) 1f else 0f }
        return FloatArray(weights.size) { weights[it] / sum }
    }

    override fun equals(other: Any?): Boolean =
        other is SkinWeights &&
            boneIndices.contentEquals(other.boneIndices) &&
            weights.contentEquals(other.weights)

    override fun hashCode(): Int = 31 * boneIndices.contentHashCode() + weights.contentHashCode()
}

/** Result of projecting one vertex through both frames. */
public data class VertexMotion(
    /** Motion in UV space: currentUv - previousUv. Zero when invalid. */
    public val velocityUv: Vec2,
    public val currentUv: Vec2,
    public val previousUv: Vec2,
    /** Current clip w; <= 0 means behind the camera. */
    public val currentW: Float,
    public val previousW: Float,
    /** False when either projection is behind its camera: force reactive. */
    public val valid: Boolean,
) {
    public fun velocityPixels(
        width: Int,
        height: Int,
    ): Vec2 = Vec2(velocityUv.x * width, velocityUv.y * height)
}

/** Clip-space projection helpers shared by CPU reference and packing. */
public object VelocityProjection {
    /** Full clip position (no perspective divide): clip = mvp * (p, 1). */
    public fun clipPosition(
        mvp: Mat4,
        point: Vec3,
    ): Vec4 =
        Vec4(
            mvp[0, 0] * point.x + mvp[0, 1] * point.y + mvp[0, 2] * point.z + mvp[0, 3],
            mvp[1, 0] * point.x + mvp[1, 1] * point.y + mvp[1, 2] * point.z + mvp[1, 3],
            mvp[2, 0] * point.x + mvp[2, 1] * point.y + mvp[2, 2] * point.z + mvp[2, 3],
            mvp[3, 0] * point.x + mvp[3, 1] * point.y + mvp[3, 2] * point.z + mvp[3, 3],
        )

    /** NDC -> UV with top-left origin, matching the rest of the renderer. */
    public fun clipToUv(clip: Vec4): Vec2 {
        require(abs(clip.w) > 1e-8f) { "clip w too small to project" }
        return Vec2(clip.x / clip.w * 0.5f + 0.5f, 0.5f - clip.y / clip.w * 0.5f)
    }

    /** Depth in [0, 1] from clip (OpenGL-style NDC z in [-1, 1]). */
    public fun clipToDepth01(clip: Vec4): Float {
        require(abs(clip.w) > 1e-8f) { "clip w too small to project" }
        return (clip.z / clip.w * 0.5f + 0.5f).coerceIn(0f, 1f)
    }

    /**
     * Motion of one rigid vertex. [previousViewProjection] must be the
     * unjittered previous VP: jitter belongs to sampling, not motion,
     * or every static pixel reports a jitter-sized velocity.
     */
    public fun rigidVertexMotion(
        localPosition: Vec3,
        state: ObjectMotionState,
        currentViewProjection: Mat4,
        previousViewProjection: Mat4,
    ): VertexMotion =
        motionFromWorld(
            currentWorld = state.currentModel.transformPoint(localPosition),
            previousWorld = state.previousModel.transformPoint(localPosition),
            currentViewProjection = currentViewProjection,
            previousViewProjection = previousViewProjection,
        )

    /** Motion from already-deformed world positions in both frames. */
    public fun motionFromWorld(
        currentWorld: Vec3,
        previousWorld: Vec3,
        currentViewProjection: Mat4,
        previousViewProjection: Mat4,
    ): VertexMotion {
        val currentClip = clipPosition(currentViewProjection, currentWorld)
        val previousClip = clipPosition(previousViewProjection, previousWorld)
        val valid = currentClip.w > 1e-6f && previousClip.w > 1e-6f
        if (!valid) {
            return VertexMotion(Vec2.ZERO, Vec2.ZERO, Vec2.ZERO, currentClip.w, previousClip.w, false)
        }
        val currentUv = clipToUv(currentClip)
        val previousUv = clipToUv(previousClip)
        return VertexMotion(
            velocityUv = currentUv - previousUv,
            currentUv = currentUv,
            previousUv = previousUv,
            currentW = currentClip.w,
            previousW = previousClip.w,
            valid = true,
        )
    }

    /** Skinned world position: sum of bone matrices weighted, in model space then posed. */
    public fun skinnedWorld(
        localPosition: Vec3,
        skin: SkinWeights,
        bones: List<Mat4>,
        model: Mat4,
    ): Vec3 {
        val weights = skin.normalizedWeights()
        var result = Vec3.ZERO
        for (i in skin.boneIndices.indices) {
            val bone =
                bones.getOrNull(skin.boneIndices[i])
                    ?: throw IllegalArgumentException("bone index ${skin.boneIndices[i]} outside palette of ${bones.size}")
            result += bone.transformPoint(localPosition) * weights[i]
        }
        return model.transformPoint(result)
    }

    /** Skinned vertex motion; previous bones are what make limbs track. */
    @Suppress("LongParameterList")
    public fun skinnedVertexMotion(
        localPosition: Vec3,
        skin: SkinWeights,
        currentBones: List<Mat4>,
        previousBones: List<Mat4>,
        state: ObjectMotionState,
        currentViewProjection: Mat4,
        previousViewProjection: Mat4,
    ): VertexMotion =
        motionFromWorld(
            currentWorld = skinnedWorld(localPosition, skin, currentBones, state.currentModel),
            previousWorld = skinnedWorld(localPosition, skin, previousBones, state.previousModel),
            currentViewProjection = currentViewProjection,
            previousViewProjection = previousViewProjection,
        )

    /** Morph-deformed position: base + sum(weight * delta). */
    public fun morphedPosition(
        base: Vec3,
        deltas: List<Vec3>,
        weights: FloatArray,
    ): Vec3 {
        require(deltas.size == weights.size) { "morph deltas/weights size mismatch" }
        var result = base
        for (i in deltas.indices) result += deltas[i] * weights[i]
        return result
    }

    /**
     * Deterministic foliage wind displacement. The same function with
     * previous time gives the previous position, so a static tree still
     * reports the velocity its leaves actually had.
     */
    public fun windDisplacement(
        localPosition: Vec3,
        timeSeconds: Float,
        strength: Float = 0.08f,
        frequency: Float = 1.7f,
    ): Vec3 {
        val phase = timeSeconds * frequency + localPosition.x * 0.9f + localPosition.z * 1.3f
        val bend = max(localPosition.y, 0f)
        return Vec3(
            sin(phase) * strength * bend,
            sin(phase * 1.31f + 1.7f) * strength * 0.35f * bend,
            cos(phase * 0.83f) * strength * 0.6f * bend,
        )
    }

    private fun cos(value: Float): Float = kotlin.math.cos(value)
}

/** RG16F velocity codec: the format the GPU velocity target uses. */
public object VelocityCodec {
    /** IEEE half conversion (round-to-nearest-even on the mantissa). */
    public fun floatToHalf(value: Float): Int {
        if (value.isNaN()) return 0x7E00
        val bits = value.toRawBits()
        val sign = (bits ushr 16) and 0x8000
        val exponent = ((bits ushr 23) and 0xFF) - 112
        val mantissa = bits and 0x7FFFFF
        return when {
            exponent >= 31 -> sign or 0x7C00
            exponent <= 0 -> {
                if (exponent < -10) {
                    sign
                } else {
                    var shifted = (mantissa or 0x800000) shr (14 - exponent)
                    val roundBit = (mantissa or 0x800000) shr (13 - exponent) and 1
                    if (roundBit == 1) shifted++
                    sign or shifted
                }
            }
            else -> {
                var half = sign or (exponent shl 10) or (mantissa shr 13)
                if (mantissa and 0x1000 != 0) half++
                half
            }
        }
    }

    public fun halfToFloat(half: Int): Float {
        val sign = if (half and 0x8000 != 0) -1f else 1f
        val exponent = (half shr 10) and 0x1F
        val mantissa = half and 0x3FF
        return when {
            exponent == 0 -> sign * (mantissa / 1024f) * 6.103515625e-5f
            exponent == 31 -> if (mantissa == 0) sign * Float.POSITIVE_INFINITY else Float.NaN
            else -> sign * (1f + mantissa / 1024f) * Math.pow(2.0, (exponent - 15).toDouble()).toFloat()
        }
    }

    /** Packs UV velocity into one Int (low half = x, high half = y). */
    public fun packRg16f(velocityUv: Vec2): Int = floatToHalf(velocityUv.x) or (floatToHalf(velocityUv.y) shl 16)

    public fun unpackRg16f(packed: Int): Vec2 = Vec2(halfToFloat(packed and 0xFFFF), halfToFloat((packed ushr 16) and 0xFFFF))

    /** Worst-case UV error of the codec at this magnitude (half ulp). */
    public fun quantizationError(velocityUv: Vec2): Float {
        val decoded = unpackRg16f(packRg16f(velocityUv))
        return max(abs(decoded.x - velocityUv.x), abs(decoded.y - velocityUv.y))
    }
}

/** One triangle of the velocity prepass, in current clip space. */
public class VelocityTriangle(
    public val clipPositions: Array<Vec4>,
    /** Per-vertex UV velocity (interpolated perspective-correctly). */
    public val velocities: Array<Vec2>,
    public val objectId: Int,
    public val reactive: Float = 0f,
) {
    init {
        require(clipPositions.size == 3 && velocities.size == 3) { "velocity triangle needs 3 vertices" }
        require(objectId >= 0) { "objectId must be >= 0" }
        require(reactive in 0f..1f) { "reactive must be in [0, 1]" }
    }
}

/**
 * CPU velocity buffer: velocity UV, depth01 (1 = sky), object id
 * (0 = sky) and reactive mask per pixel. This is the exact layout the
 * GPU prepass writes (RG16F + R32F depth + R32UI id + R8 reactive).
 */
public class VelocityBuffer(
    public val width: Int,
    public val height: Int,
) {
    init {
        require(width > 0 && height > 0) { "velocity buffer size must be positive" }
    }

    public val velocity: Array<Vec2> = Array(width * height) { Vec2.ZERO }
    public val depth: FloatArray = FloatArray(width * height) { 1f }
    public val objectIds: IntArray = IntArray(width * height)
    public val reactive: FloatArray = FloatArray(width * height)

    public fun index(
        x: Int,
        y: Int,
    ): Int {
        require(x in 0 until width && y in 0 until height) { "pixel ($x, $y) outside ${width}x$height" }
        return y * width + x
    }

    public fun clear() {
        velocity.fill(Vec2.ZERO)
        depth.fill(1f)
        objectIds.fill(0)
        reactive.fill(0f)
    }

    /**
     * Rasterizes triangles with a depth test (smaller depth01 wins).
     * Triangles with any vertex behind the camera are skipped whole:
     * clipping them properly is the GPU rasterizer's job, and a wrong
     * velocity is worse than reactive fresh colour. Returns pixels written.
     */
    @Suppress("NestedBlockDepth", "LongMethod")
    public fun rasterize(triangles: List<VelocityTriangle>): Int {
        var written = 0
        for (triangle in triangles) {
            if (triangle.clipPositions.any { it.w <= 1e-6f }) continue
            val screenX = FloatArray(3)
            val screenY = FloatArray(3)
            val invW = FloatArray(3)
            val depth01 = FloatArray(3)
            for (v in 0..2) {
                val clip = triangle.clipPositions[v]
                val uv = VelocityProjection.clipToUv(clip)
                screenX[v] = uv.x * width
                screenY[v] = uv.y * height
                invW[v] = 1f / clip.w
                depth01[v] = VelocityProjection.clipToDepth01(clip)
            }
            val area =
                (screenX[1] - screenX[0]) * (screenY[2] - screenY[0]) -
                    (screenY[1] - screenY[0]) * (screenX[2] - screenX[0])
            if (abs(area) < 1e-9f) continue
            val minX = max(0, min(screenX[0], min(screenX[1], screenX[2])).toInt())
            val maxX = min(width - 1, max(screenX[0], max(screenX[1], screenX[2])).toInt())
            val minY = max(0, min(screenY[0], min(screenY[1], screenY[2])).toInt())
            val maxY = min(height - 1, max(screenY[0], max(screenY[1], screenY[2])).toInt())
            for (y in minY..maxY) {
                for (x in minX..maxX) {
                    val px = x + 0.5f
                    val py = y + 0.5f
                    val w0 =
                        ((screenX[1] - px) * (screenY[2] - py) - (screenY[1] - py) * (screenX[2] - px)) / area
                    val w1 =
                        ((screenX[2] - px) * (screenY[0] - py) - (screenY[2] - py) * (screenX[0] - px)) / area
                    val w2 = 1f - w0 - w1
                    if (w0 < 0f || w1 < 0f || w2 < 0f) continue
                    val weights = floatArrayOf(w0, w1, w2)
                    var denom = 0f
                    var depthSum = 0f
                    var velX = 0f
                    var velY = 0f
                    for (v in 0..2) {
                        val weighted = weights[v] * invW[v]
                        denom += weighted
                        depthSum += weighted * depth01[v]
                        velX += weighted * triangle.velocities[v].x
                        velY += weighted * triangle.velocities[v].y
                    }
                    if (denom <= 1e-12f) continue
                    val pixelDepth = depthSum / denom
                    val at = y * width + x
                    if (pixelDepth >= depth[at]) continue
                    depth[at] = pixelDepth
                    velocity[at] = Vec2(velX / denom, velY / denom)
                    objectIds[at] = triangle.objectId
                    reactive[at] = triangle.reactive
                    written++
                }
            }
        }
        return written
    }

    /**
     * Tile dilation: every pixel in a tile takes the velocity (and id)
     * of the tile's closest-depth pixel. Foreground silhouettes then
     * drag their history with them instead of leaving a static halo.
     * Returns the dilated buffer; this buffer is unchanged.
     */
    public fun dilateByTiles(tileSize: Int = 8): VelocityBuffer {
        require(tileSize > 0) { "tileSize must be positive" }
        val out = VelocityBuffer(width, height)
        depth.copyInto(out.depth)
        reactive.copyInto(out.reactive)
        var tileY = 0
        while (tileY < height) {
            var tileX = 0
            while (tileX < width) {
                var bestIndex = tileY * width + tileX
                var bestDepth = depth[bestIndex]
                for (y in tileY until min(tileY + tileSize, height)) {
                    for (x in tileX until min(tileX + tileSize, width)) {
                        val at = y * width + x
                        if (depth[at] < bestDepth) {
                            bestDepth = depth[at]
                            bestIndex = at
                        }
                    }
                }
                for (y in tileY until min(tileY + tileSize, height)) {
                    for (x in tileX until min(tileX + tileSize, width)) {
                        val at = y * width + x
                        out.velocity[at] = velocity[bestIndex]
                        out.objectIds[at] = objectIds[bestIndex]
                    }
                }
                tileX += tileSize
            }
            tileY += tileSize
        }
        return out
    }

    /** Per-tile maximum speed in pixels: drives motion-blur/TAA weight maps. */
    public fun tileMaxSpeedPixels(tileSize: Int = 8): FloatArray {
        require(tileSize > 0) { "tileSize must be positive" }
        val tilesX = (width + tileSize - 1) / tileSize
        val tilesY = (height + tileSize - 1) / tileSize
        val out = FloatArray(tilesX * tilesY)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val v = velocity[y * width + x]
                val speed = sqrt((v.x * width) * (v.x * width) + (v.y * height) * (v.y * height))
                val tile = (y / tileSize) * tilesX + (x / tileSize)
                if (speed > out[tile]) out[tile] = speed
            }
        }
        return out
    }

    public fun coveredFraction(): Float = objectIds.count { it != 0 }.toFloat() / objectIds.size

    public fun meanSpeedPixels(): Float {
        var sum = 0.0
        for (v in velocity) {
            sum += sqrt((v.x * width) * (v.x * width) + (v.y * height) * (v.y * height)).toDouble()
        }
        return (sum / velocity.size).toFloat()
    }
}

/** Why history was rejected for a pixel, counted over a resolve. */
public data class TaaRejectionStats(
    public val pixels: Int,
    public val accepted: Int,
    public val outOfFrame: Int,
    public val depthMismatch: Int,
    public val objectMismatch: Int,
    public val reactiveForced: Int,
    public val meanHistoryWeight: Float,
) {
    public fun rejectedFraction(): Float = if (pixels == 0) 0f else 1f - accepted.toFloat() / pixels

    public fun describe(): String =
        "taaObject pixels=$pixels accepted=$accepted outOfFrame=$outOfFrame depth=$depthMismatch " +
            "object=$objectMismatch reactive=$reactiveForced meanWeight=${"%.3f".format(meanHistoryWeight)}"
}

/**
 * Object-aware TAA resolve (CPU reference for the GPU kernel in
 * gpu-lwjgl). History is sampled at the reprojected texel and rejected
 * on out-of-frame, depth mismatch, object-id mismatch or a fully
 * reactive mask; surviving history is clamped to the 3x3 neighbourhood
 * of fresh colour and blended with a speed-aware weight.
 */
public class ObjectAwareTaaResolver(
    public val width: Int,
    public val height: Int,
    public val historyWeight: Float = 0.9f,
    public val depthRejectThreshold: Float = 0.05f,
) {
    init {
        require(width > 0 && height > 0) { "extent must be positive" }
        require(historyWeight in 0f..0.99f) { "historyWeight must be in [0, 0.99]" }
        require(depthRejectThreshold > 0f) { "depthRejectThreshold must be positive" }
    }

    private var history: Array<Vec3>? = null
    private var historyBuffer: VelocityBuffer? = null

    public var frameIndex: Int = 0
        private set

    public var lastStats: TaaRejectionStats? = null
        private set

    public fun reset() {
        history = null
        historyBuffer = null
        frameIndex = 0
        lastStats = null
    }

    @Suppress("LongMethod", "NestedBlockDepth")
    public fun resolve(
        current: Array<Vec3>,
        buffer: VelocityBuffer,
    ): Array<Vec3> {
        require(current.size == width * height) { "current size mismatch" }
        require(buffer.width == width && buffer.height == height) { "velocity buffer size mismatch" }
        val previous = history
        val previousBuffer = historyBuffer
        val out = Array(width * height) { Vec3.ZERO }
        var accepted = 0
        var outOfFrame = 0
        var depthMismatch = 0
        var objectMismatch = 0
        var reactiveForced = 0
        var weightSum = 0f
        if (previous == null || previousBuffer == null) {
            current.copyInto(out)
            reactiveForced = width * height
        } else {
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val at = y * width + x
                    val reactive = buffer.reactive[at].coerceIn(0f, 1f)
                    if (reactive >= 0.999f) {
                        out[at] = current[at]
                        reactiveForced++
                        continue
                    }
                    val vector = buffer.velocity[at]
                    val historyX = kotlin.math.floor(x - vector.x * width + 0.5f).toInt()
                    val historyY = kotlin.math.floor(y - vector.y * height + 0.5f).toInt()
                    if (historyX !in 0 until width || historyY !in 0 until height) {
                        out[at] = current[at]
                        outOfFrame++
                        continue
                    }
                    val historyAt = historyY * width + historyX
                    val depthDelta = abs(buffer.depth[at] - previousBuffer.depth[historyAt])
                    if (depthDelta > depthRejectThreshold * max(1f, buffer.depth[at])) {
                        out[at] = current[at]
                        depthMismatch++
                        continue
                    }
                    // The wave-8 addition: same depth, different surface.
                    if (buffer.objectIds[at] != previousBuffer.objectIds[historyAt]) {
                        out[at] = current[at]
                        objectMismatch++
                        continue
                    }
                    val clamped = clampToNeighborhood(current, x, y, previous[historyAt])
                    val speedPixels =
                        sqrt((vector.x * width) * (vector.x * width) + (vector.y * height) * (vector.y * height))
                    val speedFactor = kotlin.math.exp(-speedPixels * 0.02f).coerceIn(0.5f, 1f)
                    val weight = historyWeight * speedFactor * (1f - reactive)
                    out[at] = current[at].lerp(clamped, weight)
                    weightSum += weight
                    accepted++
                }
            }
        }
        val pixels = width * height
        lastStats =
            TaaRejectionStats(
                pixels = pixels,
                accepted = accepted,
                outOfFrame = outOfFrame,
                depthMismatch = depthMismatch,
                objectMismatch = objectMismatch,
                reactiveForced = reactiveForced,
                meanHistoryWeight = if (accepted == 0) 0f else weightSum / accepted,
            )
        history = out.copyOf()
        val snapshot = VelocityBuffer(width, height)
        buffer.velocity.copyInto(snapshot.velocity)
        buffer.depth.copyInto(snapshot.depth)
        buffer.objectIds.copyInto(snapshot.objectIds)
        buffer.reactive.copyInto(snapshot.reactive)
        historyBuffer = snapshot
        frameIndex++
        return out
    }

    private fun clampToNeighborhood(
        current: Array<Vec3>,
        x: Int,
        y: Int,
        historyColor: Vec3,
    ): Vec3 {
        var minColor = Vec3(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE)
        var maxColor = Vec3(-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        for (dy in -1..1) {
            for (dx in -1..1) {
                val nx = (x + dx).coerceIn(0, width - 1)
                val ny = (y + dy).coerceIn(0, height - 1)
                val color = current[ny * width + nx]
                minColor = minColor.componentMin(color)
                maxColor = maxColor.componentMax(color)
            }
        }
        return Vec3(
            historyColor.x.coerceIn(minColor.x, maxColor.x),
            historyColor.y.coerceIn(minColor.y, maxColor.y),
            historyColor.z.coerceIn(minColor.z, maxColor.z),
        )
    }
}

/**
 * GLSL 450 for the velocity prepass. One vertex shader, three variants
 * selected by defines; the fragment writes velocity + reactive, with
 * object id in a second attachment. Previous-frame inputs are the
 * whole point: a variant without them is the wave-7 camera-only path.
 */
public object VelocityGlsl {
    public fun vertexShader(kind: VelocityObjectKind): String {
        val header =
            """
            #version 450
            // Ma3d object velocity prepass (wave 8): ${kind.name}
            layout(location = 0) in vec3 inPosition;
            layout(location = 1) in vec4 inJoints;
            layout(location = 2) in vec4 inWeights;
            layout(set = 0, binding = 0) uniform Frame {
                mat4 currentViewProjection;
                mat4 previousViewProjection;
            } frame;
            layout(set = 1, binding = 0) uniform Object {
                mat4 currentModel;
                mat4 previousModel;
                vec4 params; // x: reactive, y: objectId, z: historyValid, w: time
            } objectData;
            layout(location = 0) out vec4 outCurrentClip;
            layout(location = 1) out vec4 outPreviousClip;
            layout(location = 2) out vec2 outParams;
            """.trimIndent()
        val deform =
            when (kind) {
                VelocityObjectKind.SKINNED ->
                    """
                    layout(set = 2, binding = 0) uniform Bones {
                        mat4 currentBones[128];
                        mat4 previousBones[128];
                    } bones;
                    vec3 deform(mat4 palette[128]) {
                        vec4 skinned = vec4(0.0);
                        skinned += palette[int(inJoints.x)] * vec4(inPosition, 1.0) * inWeights.x;
                        skinned += palette[int(inJoints.y)] * vec4(inPosition, 1.0) * inWeights.y;
                        skinned += palette[int(inJoints.z)] * vec4(inPosition, 1.0) * inWeights.z;
                        skinned += palette[int(inJoints.w)] * vec4(inPosition, 1.0) * inWeights.w;
                        return skinned.xyz;
                    }
                    """.trimIndent()
                VelocityObjectKind.PROCEDURAL ->
                    """
                    vec3 wind(vec3 p, float time) {
                        float phase = time * 1.7 + p.x * 0.9 + p.z * 1.3;
                        float bend = max(p.y, 0.0);
                        return vec3(sin(phase) * 0.08 * bend,
                                    sin(phase * 1.31 + 1.7) * 0.028 * bend,
                                    cos(phase * 0.83) * 0.048 * bend);
                    }
                    """.trimIndent()
                else -> ""
            }
        val main =
            when (kind) {
                VelocityObjectKind.SKINNED ->
                    """
                    void main() {
                        vec3 currentLocal = deform(bones.currentBones);
                        vec3 previousLocal = deform(bones.previousBones);
                        vec4 currentWorld = objectData.currentModel * vec4(currentLocal, 1.0);
                        vec4 previousWorld = objectData.previousModel * vec4(previousLocal, 1.0);
                        outCurrentClip = frame.currentViewProjection * currentWorld;
                        outPreviousClip = frame.previousViewProjection * previousWorld;
                        gl_Position = outCurrentClip;
                        outParams = objectData.params.xz;
                    }
                    """.trimIndent()
                VelocityObjectKind.PROCEDURAL ->
                    """
                    void main() {
                        float dt = 1.0 / 60.0;
                        vec3 currentLocal = inPosition + wind(inPosition, objectData.params.w);
                        vec3 previousLocal = inPosition + wind(inPosition, objectData.params.w - dt);
                        vec4 currentWorld = objectData.currentModel * vec4(currentLocal, 1.0);
                        vec4 previousWorld = objectData.previousModel * vec4(previousLocal, 1.0);
                        outCurrentClip = frame.currentViewProjection * currentWorld;
                        outPreviousClip = frame.previousViewProjection * previousWorld;
                        gl_Position = outCurrentClip;
                        outParams = objectData.params.xz;
                    }
                    """.trimIndent()
                else ->
                    """
                    void main() {
                        vec4 currentWorld = objectData.currentModel * vec4(inPosition, 1.0);
                        vec4 previousWorld = objectData.previousModel * vec4(inPosition, 1.0);
                        outCurrentClip = frame.currentViewProjection * currentWorld;
                        outPreviousClip = frame.previousViewProjection * previousWorld;
                        gl_Position = outCurrentClip;
                        outParams = objectData.params.xz;
                    }
                    """.trimIndent()
            }
        return listOf(header, deform, main).filter { it.isNotEmpty() }.joinToString("\n") + "\n"
    }

    public fun fragmentShader(): String =
        """
        #version 450
        // Velocity in UV space; invalid history becomes fully reactive.
        layout(location = 0) in vec4 inCurrentClip;
        layout(location = 1) in vec4 inPreviousClip;
        layout(location = 2) in vec2 inParams; // reactive, historyValid
        layout(location = 0) out vec4 outVelocity; // xy: velocity UV, z: depth01, w: reactive
        layout(location = 1) out uint outObjectId;
        layout(push_constant) uniform Push { uint objectId; } push;
        vec2 clipToUv(vec4 clip) {
            vec2 ndc = clip.xy / clip.w;
            return vec2(ndc.x * 0.5 + 0.5, 0.5 - ndc.y * 0.5);
        }
        void main() {
            vec2 velocity = clipToUv(inCurrentClip) - clipToUv(inPreviousClip);
            float depth01 = inCurrentClip.z / inCurrentClip.w * 0.5 + 0.5;
            float reactive = inParams.y < 0.5 ? 1.0 : inParams.x;
            outVelocity = vec4(velocity, depth01, reactive);
            outObjectId = push.objectId;
        }
        """.trimIndent() + "\n"
}
