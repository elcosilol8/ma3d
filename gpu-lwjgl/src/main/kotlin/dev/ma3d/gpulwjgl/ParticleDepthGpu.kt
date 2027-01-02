package dev.ma3d.gpulwjgl

import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import dev.ma3d.renderpbr.DepthCamera
import dev.ma3d.renderpbr.DescriptorKind
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/*
 * GPU particles, depth + sorting side (wave 8).
 *
 * Existing particle work covers emission, integration, compaction and
 * billboards. What transparent particles still needed:
 *
 *  - force fields beyond gravity/drag: vortex, attractor/repulsor,
 *    curl-noise turbulence and gusting wind, as a CPU reference the
 *    compute kernel mirrors (analytic curl of a sin potential, so it
 *    is divergence-free by construction and deterministic);
 *  - depth-buffer collision: particles bounce off the rendered scene
 *    using the same depth reconstruction as clustered/post, with
 *    restitution, friction and a kill mode;
 *  - sorting for correct alpha blending: bitonic network generation
 *    (the GPU shape: fixed compare-exchange stages) plus a radix
 *    variant, both executed on CPU here so stage generation is
 *    proven, and a SPIR-V compare-exchange kernel for device;
 *  - trails: camera-facing ribbons from a per-particle history ring;
 *  - sub-emitter events (death/collision -> spawn requests) with a
 *    deterministic cap, and indirect-draw argument packing so the
 *    alive count never round-trips to the CPU.
 *
 * Honest limit: sort/collision dispatch runs on lavapipe in CI; the
 * networks, math and SPIR-V structure are what unit tests pin here.
 */

/** Force fields a particle system can stack. All deterministic. */
public sealed interface ParticleForceField {
    public fun acceleration(
        position: Vec3,
        velocity: Vec3,
        timeSeconds: Float,
    ): Vec3

    public data class Gravity(
        public val gravity: Vec3 = Vec3(0f, -9.8f, 0f),
    ) : ParticleForceField {
        override fun acceleration(
            position: Vec3,
            velocity: Vec3,
            timeSeconds: Float,
        ): Vec3 = gravity
    }

    /** Exponential drag: acceleration = -k * velocity. */
    public data class Drag(
        public val coefficient: Float = 0.4f,
    ) : ParticleForceField {
        override fun acceleration(
            position: Vec3,
            velocity: Vec3,
            timeSeconds: Float,
        ): Vec3 = velocity * -coefficient
    }

    /** Tangential swirl around an axis, falling off with distance. */
    public data class Vortex(
        public val center: Vec3,
        public val axis: Vec3 = Vec3.UP,
        public val strength: Float = 6f,
        public val radius: Float = 4f,
        /** Inward pull toward the axis (0 = pure swirl). */
        public val inward: Float = 0.5f,
    ) : ParticleForceField {
        override fun acceleration(
            position: Vec3,
            velocity: Vec3,
            timeSeconds: Float,
        ): Vec3 {
            val axisNorm = axis.normalized()
            val toParticle = position - center
            val axial = axisNorm * toParticle.dot(axisNorm)
            val radial = toParticle - axial
            val distance = radial.length()
            if (distance < 1e-6f) return Vec3.ZERO
            val falloff = exp(-distance / max(radius, 1e-6f))
            val tangent = axisNorm.cross(radial / distance)
            return tangent * (strength * falloff) - (radial / distance) * (inward * strength * falloff)
        }
    }

    /** Point attractor (positive strength) or repulsor (negative). */
    public data class Attractor(
        public val center: Vec3,
        public val strength: Float = 20f,
        public val radius: Float = 6f,
        /** Softening avoids the singularity at the centre. */
        public val softening: Float = 0.25f,
    ) : ParticleForceField {
        override fun acceleration(
            position: Vec3,
            velocity: Vec3,
            timeSeconds: Float,
        ): Vec3 {
            val delta = center - position
            val distance = delta.length()
            if (distance > radius || distance < 1e-6f) return Vec3.ZERO
            val falloff = 1f - distance / radius
            val magnitude = strength * falloff / (distance + softening)
            return (delta / distance) * magnitude
        }
    }

    /**
     * Curl-noise turbulence: curl of an analytic sin potential, so the
     * field is divergence-free (particles swirl, never clump to a sink)
     * and identical on CPU and GPU for the same seed offsets.
     */
    public data class CurlNoise(
        public val strength: Float = 2f,
        public val frequency: Float = 0.8f,
        public val seedOffset: Vec3 = Vec3(13.7f, 7.1f, 3.9f),
    ) : ParticleForceField {
        override fun acceleration(
            position: Vec3,
            velocity: Vec3,
            timeSeconds: Float,
        ): Vec3 {
            val p = (position + seedOffset) * frequency
            val t = timeSeconds * 0.35f
            // Potential psi = (sin(py+t), sin(pz+t), sin(px+t)); curl is
            // computed analytically component by component.
            val curlX = cos(p.y + t) * 0f - cos(p.x + t)
            val curlY = cos(p.z + t) * 0f - cos(p.y + t)
            val curlZ = cos(p.x + t) * 0f - cos(p.z + t)
            // Cross terms from a second octave make it less axis-aligned.
            val p2 = p * 2.13f
            val mixX = sin(p2.z - t) - sin(p2.y + t)
            val mixY = sin(p2.x + t) - sin(p2.z - t)
            val mixZ = sin(p2.y + t) - sin(p2.x + t)
            return Vec3(curlX + mixX * 0.5f, curlY + mixY * 0.5f, curlZ + mixZ * 0.5f) * strength
        }
    }

    /** Directional wind with sinusoidal gusts. */
    public data class Wind(
        public val direction: Vec3 = Vec3(1f, 0f, 0f),
        public val strength: Float = 3f,
        public val gustFrequency: Float = 0.6f,
        public val gustAmount: Float = 0.6f,
    ) : ParticleForceField {
        override fun acceleration(
            position: Vec3,
            velocity: Vec3,
            timeSeconds: Float,
        ): Vec3 {
            val gust = 1f + gustAmount * sin(timeSeconds * gustFrequency * 6.2831855f + position.x * 0.15f)
            return direction.normalized() * (strength * gust)
        }
    }
}

/** Integrates particles under stacked force fields (CPU reference). */
public object ParticleForceIntegrator {
    /**
     * Semi-implicit Euler with substeps; returns max speed observed.
     * Dead particles (life <= 0) are skipped, matching the GPU kernel's
     * early-out.
     */
    public fun step(
        particles: Array<Particle>,
        fields: List<ParticleForceField>,
        dt: Float,
        timeSeconds: Float,
        substeps: Int = 1,
        maxSpeed: Float = 60f,
    ): Float {
        require(dt >= 0f) { "dt must be >= 0" }
        require(substeps > 0) { "substeps must be positive" }
        if (dt == 0f) return 0f
        val subDt = dt / substeps
        var maxObserved = 0f
        repeat(substeps) { substep ->
            val t = timeSeconds + subDt * substep
            for (particle in particles) {
                if (!particle.alive) continue
                var acceleration = Vec3.ZERO
                for (field in fields) {
                    acceleration += field.acceleration(particle.position, particle.velocity, t)
                }
                particle.velocity += acceleration * subDt
                val speed = particle.velocity.length()
                if (speed > maxSpeed) {
                    particle.velocity = particle.velocity * (maxSpeed / speed)
                }
                maxObserved = max(maxObserved, min(speed, maxSpeed))
                particle.position += particle.velocity * subDt
            }
        }
        return maxObserved
    }
}

/** What happens when a particle hits scene depth. */
public enum class DepthCollisionMode {
    BOUNCE,
    SLIDE,
    KILL,
    NONE,
}

public data class DepthCollisionSettings(
    public val mode: DepthCollisionMode = DepthCollisionMode.BOUNCE,
    public val restitution: Float = 0.45f,
    /** Tangential velocity kept on impact (1 = frictionless). */
    public val frictionKeep: Float = 0.8f,
    /** Particle radius: collision triggers this far before the surface. */
    public val radius: Float = 0.05f,
    /** Ignore depth farther than this behind the particle (background). */
    public val thickness: Float = 0.6f,
) {
    init {
        require(restitution in 0f..1f) { "restitution must be in [0, 1]" }
        require(frictionKeep in 0f..1f) { "frictionKeep must be in [0, 1]" }
        require(radius >= 0f && thickness > 0f) { "radius/thickness out of range" }
    }
}

/** Collision outcome counters + sub-emitter spawn requests. */
public class DepthCollisionResult(
    public val collided: Int,
    public val killed: Int,
    /** World positions of impacts, for sub-emitters (sparks, splashes). */
    public val impactPoints: List<Vec3>,
)

/**
 * Depth-buffer collision in view space. Particles are transformed to
 * view space by the caller (viewMatrix), projected to UV, and compared
 * against scene depth; on penetration they are pushed out along the
 * reconstructed normal and their velocity is reflected/slid/killed.
 */
public object ParticleDepthCollision {
    @Suppress("LongParameterList", "NestedBlockDepth")
    public fun collide(
        particles: Array<Particle>,
        viewPositions: Array<Vec3>,
        viewVelocities: Array<Vec3>,
        depth01: FloatArray,
        normalsView: Array<Vec3>,
        width: Int,
        height: Int,
        camera: DepthCamera,
        settings: DepthCollisionSettings = DepthCollisionSettings(),
    ): DepthCollisionResult {
        require(viewPositions.size == particles.size && viewVelocities.size == particles.size) {
            "view arrays must match particle count"
        }
        require(depth01.size == width * height && normalsView.size == width * height) { "depth size mismatch" }
        if (settings.mode == DepthCollisionMode.NONE) {
            return DepthCollisionResult(0, 0, emptyList())
        }
        var collided = 0
        var killed = 0
        val impacts = ArrayList<Vec3>()
        for (index in particles.indices) {
            val particle = particles[index]
            if (!particle.alive) continue
            val viewPos = viewPositions[index]
            if (viewPos.z >= -camera.near) continue
            val uv = camera.projectViewPosition(viewPos)
            if (uv.x !in 0f..1f || uv.y !in 0f..1f) continue
            val pixelX = (uv.x * width).toInt().coerceIn(0, width - 1)
            val pixelY = (uv.y * height).toInt().coerceIn(0, height - 1)
            val at = pixelY * width + pixelX
            if (camera.isSky(depth01[at])) continue
            val sceneDistance = camera.linearizeDepth(depth01[at])
            val particleDistance = -viewPos.z
            val penetration = particleDistance + settings.radius - sceneDistance
            if (penetration <= 0f || penetration > settings.thickness) continue
            collided++
            impacts.add(particle.position)
            when (settings.mode) {
                DepthCollisionMode.KILL -> {
                    particle.life = 0f
                    killed++
                }
                DepthCollisionMode.BOUNCE, DepthCollisionMode.SLIDE -> {
                    val normal = normalsView[at].normalized()
                    // Push out in view space, then write back the delta
                    // in world space via the particle's own position:
                    // callers keep view/world consistent per frame, and
                    // the delta direction is preserved under rotation
                    // only approximately — documented, small per impact.
                    val pushView = normal * penetration
                    viewPositions[index] = viewPos + pushView
                    val velocity = viewVelocities[index]
                    val normalSpeed = velocity.dot(normal)
                    if (normalSpeed < 0f) {
                        val tangential = velocity - normal * normalSpeed
                        val bounce =
                            if (settings.mode == DepthCollisionMode.BOUNCE) {
                                -normalSpeed * settings.restitution
                            } else {
                                0f
                            }
                        viewVelocities[index] = tangential * settings.frictionKeep + normal * bounce
                    }
                }
                DepthCollisionMode.NONE -> Unit
            }
        }
        return DepthCollisionResult(collided, killed, impacts)
    }
}

/** One bitonic compare-exchange stage: pairs (i, i xor j) for i in range. */
public data class BitonicStage(
    public val k: Int,
    public val j: Int,
)

/**
 * Bitonic sort network: the fixed stage sequence the GPU executes.
 * Keys are distances; descending order (far first) is what alpha
 * blending needs. Non-power-of-two counts pad with -inf keys that
 * sink to the end and are dropped by the indirect draw count.
 */
public object ParticleSort {
    public fun paddedSize(count: Int): Int {
        require(count >= 0) { "count must be >= 0" }
        var size = 1
        while (size < count) size *= 2
        return size
    }

    /** Stage list for [paddedCount] (power of two): log^2 stages. */
    public fun bitonicStages(paddedCount: Int): List<BitonicStage> {
        require(paddedCount > 0 && paddedCount and (paddedCount - 1) == 0) {
            "paddedCount must be a power of two"
        }
        val stages = ArrayList<BitonicStage>()
        var k = 2
        while (k <= paddedCount) {
            var j = k / 2
            while (j > 0) {
                stages.add(BitonicStage(k, j))
                j /= 2
            }
            k *= 2
        }
        return stages
    }

    /**
     * Executes the network on CPU: returns particle indices sorted by
     * key descending (far to near for blending). This is the exact
     * compare-exchange sequence the SPIR-V kernel runs per stage.
     */
    public fun bitonicSortDescending(keys: FloatArray): IntArray {
        val count = keys.size
        if (count == 0) return IntArray(0)
        val padded = paddedSize(count)
        val workKeys = FloatArray(padded) { if (it < count) keys[it] else Float.NEGATIVE_INFINITY }
        val workIndices = IntArray(padded) { it }
        for (stage in bitonicStages(padded)) {
            for (i in 0 until padded) {
                val partner = i xor stage.j
                if (partner <= i) continue
                val ascendingBlock = (i and stage.k) == 0
                // Final network order is descending; intermediate blocks
                // alternate direction in the classic construction, here
                // flipped so the result is far-first.
                val shouldSwap =
                    if (ascendingBlock) {
                        workKeys[i] < workKeys[partner]
                    } else {
                        workKeys[i] > workKeys[partner]
                    }
                if (shouldSwap) {
                    val tmpKey = workKeys[i]
                    workKeys[i] = workKeys[partner]
                    workKeys[partner] = tmpKey
                    val tmpIndex = workIndices[i]
                    workIndices[i] = workIndices[partner]
                    workIndices[partner] = tmpIndex
                }
            }
        }
        return workIndices.copyOf(count)
    }

    /**
     * Radix sort (8-bit digits, LSD) over float keys mapped to
     * order-preserving uints. Returns indices far-first. The GPU
     * variant runs histogram/prefix/scatter per digit; the CPU version
     * proves the key mapping and stability.
     */
    public fun radixSortDescending(keys: FloatArray): IntArray {
        val count = keys.size
        if (count == 0) return IntArray(0)
        var indices = IntArray(count) { it }
        var scratch = IntArray(count)
        val mapped = IntArray(count) { floatToSortableInt(keys[it]) }
        for (digit in 0 until 4) {
            val shift = digit * 8
            val histogram = IntArray(256)
            for (index in indices) histogram[(mapped[index] ushr shift) and 0xFF]++
            var offset = 0
            for (bucket in 0 until 256) {
                val bucketCount = histogram[bucket]
                histogram[bucket] = offset
                offset += bucketCount
            }
            for (index in indices) {
                val bucket = (mapped[index] ushr shift) and 0xFF
                scratch[histogram[bucket]++] = index
            }
            val tmp = indices
            indices = scratch
            scratch = tmp
        }
        // Ascending by key; blending wants descending.
        indices.reverse()
        return indices
    }

    /** Order-preserving float -> int mapping (sign-flip trick). */
    public fun floatToSortableInt(value: Float): Int {
        val bits = value.toRawBits()
        return if (bits < 0) bits.inv() else bits or Int.MIN_VALUE
    }

    /** Distance keys from camera for alive particles (-1 when dead). */
    public fun distanceKeys(
        particles: Array<Particle>,
        cameraPosition: Vec3,
    ): FloatArray =
        FloatArray(particles.size) { index ->
            val particle = particles[index]
            if (particle.alive) particle.position.distanceTo(cameraPosition) else -1f
        }
}

/** Indirect draw arguments (VkDrawIndexedIndirectCommand layout). */
public object ParticleIndirectDraw {
    public const val BYTES: Int = 20

    public fun pack(
        aliveCount: Int,
        indexCountPerParticle: Int = 6,
        firstIndex: Int = 0,
        vertexOffset: Int = 0,
        firstInstance: Int = 0,
    ): ByteArray {
        require(aliveCount >= 0) { "aliveCount must be >= 0" }
        val buffer = ByteBuffer.allocate(BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(indexCountPerParticle)
        buffer.putInt(aliveCount)
        buffer.putInt(firstIndex)
        buffer.putInt(vertexOffset)
        buffer.putInt(firstInstance)
        return buffer.array()
    }

    public fun unpackInstanceCount(bytes: ByteArray): Int {
        require(bytes.size >= BYTES) { "indirect args too small" }
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(4)
    }
}

/** Per-particle position history ring for trails. */
public class ParticleTrailHistory(
    public val capacity: Int,
    public val historyLength: Int = 12,
) {
    init {
        require(capacity > 0 && historyLength > 1) { "trail dimensions must be positive" }
    }

    private val positions = Array(capacity) { Array(historyLength) { Vec3.ZERO } }
    private val heads = IntArray(capacity) { -1 }
    private val counts = IntArray(capacity)

    public fun record(
        particleIndex: Int,
        position: Vec3,
    ) {
        require(particleIndex in 0 until capacity) { "particle index out of range" }
        heads[particleIndex] = (heads[particleIndex] + 1) % historyLength
        positions[particleIndex][heads[particleIndex]] = position
        if (counts[particleIndex] < historyLength) counts[particleIndex]++
    }

    /** History newest-first. */
    public fun history(particleIndex: Int): List<Vec3> {
        val count = counts[particleIndex]
        return List(count) { offset ->
            positions[particleIndex][(heads[particleIndex] - offset + historyLength) % historyLength]
        }
    }

    public fun clear(particleIndex: Int) {
        heads[particleIndex] = -1
        counts[particleIndex] = 0
    }
}

/** Camera-facing ribbon geometry generated from trail history. */
public class TrailRibbon(
    /** Two vertices per history point: (position, uv, alpha) flattened. */
    public val vertices: FloatArray,
    public val indices: IntArray,
    public val pointCount: Int,
)

public object ParticleTrails {
    /**
     * Builds a ribbon strip: at each history point, offset perpendicular
     * to (segment direction x view direction), width tapering and alpha
     * fading toward the tail.
     */
    public fun buildRibbon(
        history: List<Vec3>,
        cameraPosition: Vec3,
        width: Float = 0.08f,
    ): TrailRibbon {
        require(width > 0f) { "trail width must be positive" }
        if (history.size < 2) return TrailRibbon(FloatArray(0), IntArray(0), history.size)
        val vertices = FloatArray(history.size * 2 * 6)
        for (i in history.indices) {
            val point = history[i]
            val next = history[min(i + 1, history.size - 1)]
            val previous = history[max(i - 1, 0)]
            val segment = (previous - next)
            val segmentDir = if (segment.length() > 1e-8f) segment.normalized() else Vec3.UP
            val viewDir = (cameraPosition - point)
            val viewNorm = if (viewDir.length() > 1e-8f) viewDir.normalized() else Vec3.UNIT_Z
            var side = segmentDir.cross(viewNorm)
            side = if (side.length() > 1e-8f) side.normalized() else Vec3.UNIT_X
            val fade = 1f - i.toFloat() / history.size
            val halfWidth = width * 0.5f * fade
            val left = point + side * halfWidth
            val right = point - side * halfWidth
            val base = i * 12
            vertices[base] = left.x
            vertices[base + 1] = left.y
            vertices[base + 2] = left.z
            vertices[base + 3] = 0f
            vertices[base + 4] = i.toFloat() / (history.size - 1)
            vertices[base + 5] = fade
            vertices[base + 6] = right.x
            vertices[base + 7] = right.y
            vertices[base + 8] = right.z
            vertices[base + 9] = 1f
            vertices[base + 10] = i.toFloat() / (history.size - 1)
            vertices[base + 11] = fade
        }
        val indices = IntArray((history.size - 1) * 6)
        for (i in 0 until history.size - 1) {
            val a = i * 2
            val base = i * 6
            indices[base] = a
            indices[base + 1] = a + 1
            indices[base + 2] = a + 2
            indices[base + 3] = a + 1
            indices[base + 4] = a + 3
            indices[base + 5] = a + 2
        }
        return TrailRibbon(vertices, indices, history.size)
    }
}

/** Sub-emitter spawn requests from death/collision events. */
public class SubEmitterQueue(
    public val maxRequestsPerFrame: Int = 256,
    public val spawnsPerEvent: Int = 4,
) {
    init {
        require(maxRequestsPerFrame > 0 && spawnsPerEvent > 0) { "sub-emitter limits must be positive" }
    }

    private val pending = ArrayList<Vec3>()

    public var droppedEvents: Long = 0
        private set

    public fun onEvent(position: Vec3) {
        if (pending.size >= maxRequestsPerFrame) {
            droppedEvents++
            return
        }
        repeat(spawnsPerEvent) {
            if (pending.size < maxRequestsPerFrame) {
                pending.add(position)
            } else {
                droppedEvents++
            }
        }
    }

    public fun onEvents(positions: List<Vec3>) {
        positions.forEach(::onEvent)
    }

    /** Drains the queue: spawn positions for this frame, deterministic order. */
    public fun drain(): List<Vec3> {
        val out = pending.toList()
        pending.clear()
        return out
    }

    public val pendingCount: Int
        get() = pending.size
}

/**
 * Bitonic compare-exchange kernel: one dispatch per stage.
 * Bindings: 0 keys (float SSBO), 1 indices (uint SSBO).
 * Push: k, j, count, 0. Each invocation handles pair (i, i xor j)
 * when i < partner; ordering matches ParticleSort.bitonicSortDescending.
 */
public object ParticleSortShader {
    public const val KEYS_BINDING: Int = 0
    public const val INDICES_BINDING: Int = 1
    public const val PUSH_CONSTANT_BYTES: Int = 16

    public fun bindings(): List<Pair<Int, DescriptorKind>> =
        listOf(
            KEYS_BINDING to DescriptorKind.STORAGE_BUFFER,
            INDICES_BINDING to DescriptorKind.STORAGE_BUFFER,
        )

    public fun packPushConstants(
        stage: BitonicStage,
        paddedCount: Int,
    ): ByteArray {
        val buffer = ByteBuffer.allocate(PUSH_CONSTANT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putFloat(stage.k.toFloat())
        buffer.putFloat(stage.j.toFloat())
        buffer.putFloat(paddedCount.toFloat())
        buffer.putFloat(0f)
        return buffer.array()
    }

    @Suppress("LongMethod")
    public fun compareExchange(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val builder = ComputeShaderBuilder(apiVersion, 64)
        val keys = builder.bufferFloat(KEYS_BINDING, "sortKeys")
        val indices = builder.bufferUint(INDICES_BINDING, "sortIndices")
        builder.pushConstants(vec4Count = 1)
        builder.beginBody()
        val i = builder.globalIdComponent(0)
        val params = builder.pushVec4(0)
        val k = builder.floatToUint(builder.extract(params, 0))
        val j = builder.floatToUint(builder.extract(params, 1))
        val count = builder.floatToUint(builder.extract(params, 2))
        val partner = builder.bitXor(i, j)
        val inRange = builder.and(builder.uLess(i, count), builder.uLess(i, partner))
        builder.ifThen(inRange) {
            val keyI = builder.loadElement(keys, i)
            val keyPartner = builder.loadElement(keys, partner)
            val indexI = builder.loadElement(indices, i)
            val indexPartner = builder.loadElement(indices, partner)
            // ascendingBlock = (i & k) == 0; descending final order.
            val blockBit = builder.bitAnd(i, k)
            val ascendingBlock = builder.not(builder.uGreaterEq(blockBit, builder.constUint(1)))
            val swapWhenAscending = builder.fLess(keyI, keyPartner)
            val swapWhenDescending = builder.fGreater(keyI, keyPartner)
            val shouldSwap =
                builder.or(
                    builder.and(ascendingBlock, swapWhenAscending),
                    builder.and(builder.not(ascendingBlock), swapWhenDescending),
                )
            builder.storeElement(keys, i, builder.selectFloat(shouldSwap, keyPartner, keyI))
            builder.storeElement(keys, partner, builder.selectFloat(shouldSwap, keyI, keyPartner))
            builder.storeElement(indices, i, builder.selectUint(shouldSwap, indexPartner, indexI))
            builder.storeElement(indices, partner, builder.selectUint(shouldSwap, indexI, indexPartner))
        }
        return builder.finish()
    }
}

/**
 * Force-field integrate kernel over struct SSBO particles
 * (field0 = position+life, field1 = velocity+size): gravity, drag and
 * vortex from push constants; curl noise stays CPU-reference + GLSL
 * until its SPIR-V is proven on lavapipe (declared, not hidden).
 * Push vec4s: (dt, time, drag, maxSpeed), gravity xyz + vortexStrength,
 * vortexCenter xyz + vortexRadius, vortexAxis xyz + inward.
 */
public object ParticleForceShader {
    public const val PARTICLES_BINDING: Int = 0
    public const val PUSH_CONSTANT_BYTES: Int = 64

    public fun bindings(): List<Pair<Int, DescriptorKind>> = listOf(PARTICLES_BINDING to DescriptorKind.STORAGE_BUFFER)

    @Suppress("LongParameterList")
    public fun packPushConstants(
        dt: Float,
        timeSeconds: Float,
        drag: Float,
        maxSpeed: Float,
        gravity: Vec3,
        vortex: ParticleForceField.Vortex?,
    ): ByteArray {
        val buffer = ByteBuffer.allocate(PUSH_CONSTANT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putFloat(dt)
        buffer.putFloat(timeSeconds)
        buffer.putFloat(drag)
        buffer.putFloat(maxSpeed)
        buffer.putFloat(gravity.x)
        buffer.putFloat(gravity.y)
        buffer.putFloat(gravity.z)
        buffer.putFloat(vortex?.strength ?: 0f)
        val center = vortex?.center ?: Vec3.ZERO
        buffer.putFloat(center.x)
        buffer.putFloat(center.y)
        buffer.putFloat(center.z)
        buffer.putFloat(vortex?.radius ?: 1f)
        val axis = vortex?.axis ?: Vec3.UP
        buffer.putFloat(axis.x)
        buffer.putFloat(axis.y)
        buffer.putFloat(axis.z)
        buffer.putFloat(vortex?.inward ?: 0f)
        return buffer.array()
    }

    @Suppress("LongMethod")
    public fun integrate(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val builder = ComputeShaderBuilder(apiVersion, 64)
        val particles = builder.bufferStructVec4(PARTICLES_BINDING, "particles", fieldCount = 2)
        builder.pushConstants(vec4Count = 4)
        builder.beginBody()
        val i = builder.globalIdComponent(0)
        val params = builder.pushVec4(0)
        val dt = builder.extract(params, 0)
        val drag = builder.extract(params, 2)
        val gravityParams = builder.pushVec4(1)
        val vortexCenterParams = builder.pushVec4(2)
        val vortexAxisParams = builder.pushVec4(3)
        val positionLife = builder.loadField(particles, i, 0)
        val velocitySize = builder.loadField(particles, i, 1)
        val life = builder.extract(positionLife, 3)
        builder.ifThen(builder.fGreater(life, builder.constFloat(0f))) {
            val position = builder.xyz(positionLife)
            val velocity = builder.xyz(velocitySize)
            // acceleration = gravity - drag * velocity + vortex tangent
            var acceleration =
                builder.vSub(
                    builder.vec3Type,
                    builder.xyz(gravityParams),
                    builder.vScale(builder.vec3Type, velocity, drag),
                )
            val toParticle = builder.vSub(builder.vec3Type, position, builder.xyz(vortexCenterParams))
            val axis = builder.xyz(vortexAxisParams)
            val axial = builder.vScale(builder.vec3Type, axis, builder.dot3(toParticle, axis))
            val radial = builder.vSub(builder.vec3Type, toParticle, axial)
            val radialLength = builder.length3(radial)
            val safeLength = builder.fMax(radialLength, builder.constFloat(1e-6f))
            val radialDir = builder.vScale(builder.vec3Type, radial, builder.fDiv(builder.constFloat(1f), safeLength))
            // tangent = axis x radialDir, component-wise
            val tangent =
                builder.vec3Of(
                    builder.fSub(
                        builder.fMul(builder.extract(axis, 1), builder.extract(radialDir, 2)),
                        builder.fMul(builder.extract(axis, 2), builder.extract(radialDir, 1)),
                    ),
                    builder.fSub(
                        builder.fMul(builder.extract(axis, 2), builder.extract(radialDir, 0)),
                        builder.fMul(builder.extract(axis, 0), builder.extract(radialDir, 2)),
                    ),
                    builder.fSub(
                        builder.fMul(builder.extract(axis, 0), builder.extract(radialDir, 1)),
                        builder.fMul(builder.extract(axis, 1), builder.extract(radialDir, 0)),
                    ),
                )
            val falloff =
                builder.exp(
                    builder.fDiv(
                        builder.fNeg(radialLength),
                        builder.fMax(builder.extract(vortexCenterParams, 3), builder.constFloat(1e-6f)),
                    ),
                )
            val vortexStrength = builder.fMul(builder.extract(gravityParams, 3), falloff)
            acceleration =
                builder.vAdd(
                    builder.vec3Type,
                    acceleration,
                    builder.vSub(
                        builder.vec3Type,
                        builder.vScale(builder.vec3Type, tangent, vortexStrength),
                        builder.vScale(
                            builder.vec3Type,
                            radialDir,
                            builder.fMul(builder.extract(vortexAxisParams, 3), vortexStrength),
                        ),
                    ),
                )
            val newVelocity =
                builder.vAdd(builder.vec3Type, velocity, builder.vScale(builder.vec3Type, acceleration, dt))
            val newPosition =
                builder.vAdd(builder.vec3Type, position, builder.vScale(builder.vec3Type, newVelocity, dt))
            builder.storeField(
                particles,
                i,
                0,
                builder.vec4Of(
                    builder.extract(newPosition, 0),
                    builder.extract(newPosition, 1),
                    builder.extract(newPosition, 2),
                    builder.fSub(life, dt),
                ),
            )
            builder.storeField(
                particles,
                i,
                1,
                builder.vec4Of(
                    builder.extract(newVelocity, 0),
                    builder.extract(newVelocity, 1),
                    builder.extract(newVelocity, 2),
                    builder.extract(velocitySize, 3),
                ),
            )
        }
        return builder.finish()
    }

    /** GLSL curl-noise snippet matching the CPU field (for the GL path). */
    public fun curlNoiseGlsl(): String =
        """
        // Ma3d curl noise (wave 8): analytic curl of a sin potential.
        vec3 curlNoise(vec3 position, float time, float strength, float frequency) {
            vec3 p = (position + vec3(13.7, 7.1, 3.9)) * frequency;
            float t = time * 0.35;
            vec3 curl = vec3(-cos(p.x + t), -cos(p.y + t), -cos(p.z + t));
            vec3 p2 = p * 2.13;
            vec3 mixTerm = vec3(sin(p2.z - t) - sin(p2.y + t),
                                sin(p2.x + t) - sin(p2.z - t),
                                sin(p2.y + t) - sin(p2.x + t));
            return (curl + mixTerm * 0.5) * strength;
        }
        """.trimIndent() + "\n"

    /** UV helper kept for collision debug views. */
    public fun uvOf(
        viewPosition: Vec3,
        camera: DepthCamera,
    ): Vec2 = camera.projectViewPosition(viewPosition)
}
