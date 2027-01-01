package dev.ma3d.gpulwjgl

import dev.ma3d.math.Vec3
import dev.ma3d.renderpbr.BufferUsage
import dev.ma3d.renderpbr.DescriptorBinding
import dev.ma3d.renderpbr.DescriptorKind
import dev.ma3d.renderpbr.DescriptorSetLayout
import dev.ma3d.renderpbr.MemoryKind
import dev.ma3d.renderpbr.ShaderStage
import dev.ma3d.renderpbr.SpirvEnum
import dev.ma3d.renderpbr.SpirvOp
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * GPU particles: emitter model, deterministic CPU reference simulation,
 * the compute shader that integrates the same state in a storage
 * buffer, and the native dispatch that runs it.
 *
 * Particle layout is shared verbatim between CPU and GPU:
 * struct Particle { vec4 positionLife; vec4 velocitySize; } — xyz
 * position, w remaining life; xyz velocity, w size. Dead particles have
 * life <= 0 and are skipped by both the integrator and the renderer;
 * the indirect draw count comes from an alive-count compaction plan.
 * Determinism matters (replays are first-class in Ma3d), so spawning
 * uses a seeded xorshift generator, never wall-clock randomness.
 */

/** Deterministic xorshift32 generator (same sequence CPU and tests). */
public class DeterministicRandom(
    seed: Int,
) {
    private var state: Int = if (seed == 0) DEFAULT_SEED else seed

    public fun nextInt(): Int {
        var value = state
        value = value xor (value shl 13)
        value = value xor (value ushr 17)
        value = value xor (value shl 5)
        state = value
        return value
    }

    /** Uniform float in [0, 1). */
    public fun nextFloat(): Float = (nextInt() ushr 8).toFloat() / 16_777_216f

    /** Uniform float in [min, max). */
    public fun range(
        min: Float,
        max: Float,
    ): Float = min + nextFloat() * (max - min)

    /** Random unit vector (uniform on the sphere). */
    public fun unitVector(): Vec3 {
        val z = range(-1f, 1f)
        val angle = range(0f, 2f * Math.PI.toFloat())
        val radius = sqrt(max(0f, 1f - z * z))
        return Vec3(radius * cos(angle), radius * sin(angle), z)
    }

    /** Random direction inside a cone around [axis] (half-angle radians). */
    public fun coneDirection(
        axis: Vec3,
        halfAngleRadians: Float,
    ): Vec3 {
        val unitAxis = axis.normalized()
        val cosHalf = cos(halfAngleRadians)
        val z = range(cosHalf, 1f)
        val angle = range(0f, 2f * Math.PI.toFloat())
        val radius = sqrt(max(0f, 1f - z * z))
        val helper = if (kotlin.math.abs(unitAxis.y) > 0.99f) Vec3.UNIT_X else Vec3.UP
        val tangent = helper.cross(unitAxis).normalized()
        val bitangent = unitAxis.cross(tangent)
        return (
            tangent * (radius * cos(angle)) +
                bitangent * (radius * sin(angle)) +
                unitAxis * z
        ).normalized()
    }

    public fun reseed(seed: Int) {
        state = if (seed == 0) DEFAULT_SEED else seed
    }

    public companion object {
        public const val DEFAULT_SEED: Int = 0x2545F491
    }
}

/** Emitter shape: where particles spawn. */
public enum class EmitterShape {
    POINT,
    SPHERE,
    CONE,
    BOX,
}

/** Particle system configuration (authored in Studio / Rotlang). */
public data class ParticleEmitterConfig(
    public val capacity: Int = 4096,
    public val emissionRate: Float = 240f,
    public val lifetimeMin: Float = 0.8f,
    public val lifetimeMax: Float = 1.6f,
    public val speedMin: Float = 1.5f,
    public val speedMax: Float = 3.5f,
    public val direction: Vec3 = Vec3.UP,
    public val coneHalfAngleRadians: Float = 0.35f,
    public val shape: EmitterShape = EmitterShape.CONE,
    public val shapeRadius: Float = 0.25f,
    public val boxExtents: Vec3 = Vec3(0.5f, 0.1f, 0.5f),
    public val gravity: Vec3 = Vec3(0f, -3.5f, 0f),
    /** Velocity damping per second (0 = none, 1 = full stop). */
    public val drag: Float = 0.12f,
    public val sizeMin: Float = 0.04f,
    public val sizeMax: Float = 0.12f,
    public val seed: Int = 1337,
) {
    init {
        require(capacity > 0) { "capacity must be positive" }
        require(emissionRate >= 0f) { "emissionRate must be >= 0" }
        require(lifetimeMin > 0f && lifetimeMax >= lifetimeMin) { "invalid lifetime range" }
        require(speedMin >= 0f && speedMax >= speedMin) { "invalid speed range" }
        require(coneHalfAngleRadians in 0f..Math.PI.toFloat()) { "cone angle out of range" }
        require(drag in 0f..1f) { "drag must be in [0, 1]" }
        require(sizeMin > 0f && sizeMax >= sizeMin) { "invalid size range" }
    }

    /** Steady-state alive count at the configured rate (capacity aside). */
    public val steadyStateAlive: Float
        get() = emissionRate * (lifetimeMin + lifetimeMax) * 0.5f

    /** True when the pool is too small for the emission rate. */
    public val isCapacityBound: Boolean
        get() = steadyStateAlive > capacity
}

/** One particle, CPU mirror of the GPU struct. */
public data class Particle(
    public var position: Vec3 = Vec3.ZERO,
    public var life: Float = 0f,
    public var velocity: Vec3 = Vec3.ZERO,
    public var size: Float = 0f,
    public var totalLife: Float = 0f,
) {
    public val alive: Boolean
        get() = life > 0f

    /** Age fraction 0 (born) .. 1 (dead), for colour/size curves. */
    public val ageFraction: Float
        get() = if (totalLife > 0f) (1f - life / totalLife).coerceIn(0f, 1f) else 1f
}

/**
 * CPU reference simulation. The GPU integrator performs exactly these
 * updates per particle (semi-implicit Euler, exponential drag); the
 * test suite checks the shader's structure and this math, and native
 * runs compare readback against this reference within float tolerance.
 */
public class ParticleSimulation(
    public val config: ParticleEmitterConfig,
    public var origin: Vec3 = Vec3.ZERO,
) {
    public val particles: Array<Particle> = Array(config.capacity) { Particle() }

    private val random: DeterministicRandom = DeterministicRandom(config.seed)
    private var emissionAccumulator: Float = 0f
    private var spawnCursor: Int = 0

    public var totalSpawned: Long = 0L
        private set

    public var simulationTime: Float = 0f
        private set

    public val aliveCount: Int
        get() = particles.count { it.alive }

    /**
     * Advances the simulation. Emission is rate × dt with the fractional
     * remainder carried, so long-run rate is exact at any frame rate.
     * Returns how many particles spawned this step.
     */
    public fun step(dt: Float): Int {
        require(dt >= 0f) { "dt must be >= 0" }
        if (dt == 0f) return 0
        simulationTime += dt
        emissionAccumulator += config.emissionRate * dt
        var toSpawn = emissionAccumulator.toInt()
        emissionAccumulator -= toSpawn
        var spawned = 0
        while (toSpawn > 0) {
            if (spawnOne()) spawned++
            toSpawn--
        }
        val dragFactor = max(0f, 1f - config.drag * dt)
        for (particle in particles) {
            if (!particle.alive) continue
            particle.life -= dt
            if (particle.life <= 0f) {
                particle.life = 0f
                continue
            }
            particle.velocity = (particle.velocity + config.gravity * dt) * dragFactor
            particle.position += particle.velocity * dt
        }
        return spawned
    }

    /** Burst emission (explosions, impacts); returns actually spawned. */
    public fun burst(count: Int): Int {
        require(count >= 0) { "burst count must be >= 0" }
        var spawned = 0
        repeat(count) { if (spawnOne()) spawned++ }
        return spawned
    }

    private fun spawnOne(): Boolean {
        // Ring cursor: reuse the oldest slot first; if the whole pool is
        // alive the spawn is dropped (capacity bound, reported by config).
        repeat(config.capacity) {
            val index = spawnCursor
            spawnCursor = (spawnCursor + 1) % config.capacity
            val particle = particles[index]
            if (!particle.alive) {
                initialize(particle)
                totalSpawned++
                return true
            }
        }
        return false
    }

    private fun initialize(particle: Particle) {
        val offset =
            when (config.shape) {
                EmitterShape.POINT -> Vec3.ZERO
                EmitterShape.SPHERE -> random.unitVector() * (config.shapeRadius * random.nextFloat())
                EmitterShape.CONE -> random.unitVector() * (config.shapeRadius * 0.25f)
                EmitterShape.BOX ->
                    Vec3(
                        random.range(-config.boxExtents.x, config.boxExtents.x),
                        random.range(-config.boxExtents.y, config.boxExtents.y),
                        random.range(-config.boxExtents.z, config.boxExtents.z),
                    )
            }
        val direction =
            when (config.shape) {
                EmitterShape.SPHERE -> random.unitVector()
                else -> random.coneDirection(config.direction, config.coneHalfAngleRadians)
            }
        particle.position = origin + offset
        particle.velocity = direction * random.range(config.speedMin, config.speedMax)
        particle.totalLife = random.range(config.lifetimeMin, config.lifetimeMax)
        particle.life = particle.totalLife
        particle.size = random.range(config.sizeMin, config.sizeMax)
    }

    public fun reset() {
        for (particle in particles) particle.life = 0f
        emissionAccumulator = 0f
        spawnCursor = 0
        totalSpawned = 0L
        simulationTime = 0f
        random.reseed(config.seed)
    }

    /** Alive particles compacted to the front (draw order / upload). */
    public fun compactAlive(): List<Particle> = particles.filter { it.alive }

    /** Bounds of alive particles, for frustum culling the whole system. */
    public fun aliveBounds(): Pair<Vec3, Vec3>? {
        var min: Vec3? = null
        var max: Vec3? = null
        for (particle in particles) {
            if (!particle.alive) continue
            min = min?.componentMin(particle.position) ?: particle.position
            max = max?.componentMax(particle.position) ?: particle.position
        }
        val lo = min ?: return null
        val hi = max ?: return null
        return lo to hi
    }
}

/** Shared CPU/GPU particle buffer layout. */
public object ParticleBufferLayout {
    /** vec4 positionLife + vec4 velocitySize. */
    public const val STRIDE_BYTES: Int = 32
    public const val OFFSET_POSITION_LIFE: Int = 0
    public const val OFFSET_VELOCITY_SIZE: Int = 16
    public const val WORKGROUP_SIZE: Int = 64

    public fun bufferBytes(capacity: Int): Long = capacity.toLong() * STRIDE_BYTES

    public fun dispatchGroups(capacity: Int): Int = ceil(capacity.toDouble() / WORKGROUP_SIZE).toInt()

    public fun pack(particles: Array<Particle>): ByteArray {
        val buffer =
            ByteBuffer.allocate(particles.size * STRIDE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        for (particle in particles) {
            buffer.putFloat(particle.position.x)
            buffer.putFloat(particle.position.y)
            buffer.putFloat(particle.position.z)
            buffer.putFloat(particle.life)
            buffer.putFloat(particle.velocity.x)
            buffer.putFloat(particle.velocity.y)
            buffer.putFloat(particle.velocity.z)
            buffer.putFloat(particle.size)
        }
        return buffer.array()
    }

    public fun unpack(
        bytes: ByteArray,
        capacity: Int,
    ): Array<Particle> {
        require(bytes.size >= capacity * STRIDE_BYTES) {
            "particle buffer ${bytes.size} bytes too small for capacity $capacity"
        }
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return Array(capacity) {
            val particle = Particle()
            particle.position = Vec3(buffer.float, buffer.float, buffer.float)
            particle.life = buffer.float
            particle.velocity = Vec3(buffer.float, buffer.float, buffer.float)
            particle.size = buffer.float
            particle.totalLife = max(particle.life, 0f)
            particle
        }
    }

    /**
     * Alive-count compaction plan for indirect drawing: prefix sums over
     * blocks of [WORKGROUP_SIZE], the shape the GPU scan shader uses.
     * Returns (blockOffsets, totalAlive).
     */
    public fun compactionPlan(particles: Array<Particle>): Pair<IntArray, Int> {
        val blocks = dispatchGroups(particles.size)
        val offsets = IntArray(blocks)
        var running = 0
        for (block in 0 until blocks) {
            offsets[block] = running
            val start = block * WORKGROUP_SIZE
            val end = min(start + WORKGROUP_SIZE, particles.size)
            for (index in start until end) {
                if (particles[index].alive) running++
            }
        }
        return offsets to running
    }
}

/**
 * Compute shader integrating particles in place:
 * layout(local_size 64) — if id >= count return; load particle; if
 * life <= 0 return; life -= dt; velocity = (velocity + gravity*dt) *
 * dragFactor; position += velocity*dt; store. Push constants carry
 * (dt, dragFactor, gravity.xyz, count) in 32 bytes.
 */
public object ParticleComputeShader {
    public const val BUFFER_BINDING: Int = 0
    public const val PUSH_CONSTANT_BYTES: Int = 32

    /** Push constant bytes: dt, dragFactor, gravity xyz, count, pad x2. */
    public fun pushConstants(
        dt: Float,
        drag: Float,
        gravity: Vec3,
        count: Int,
    ): ByteArray {
        val buffer = ByteBuffer.allocate(PUSH_CONSTANT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        // Offsets match the shader block: dt 0, dragFactor 4, gravity
        // vec3 at 16 (vec3 alignment), count at 28.
        buffer.putFloat(dt)
        buffer.putFloat(max(0f, 1f - drag * dt))
        buffer.putFloat(0f)
        buffer.putFloat(0f)
        buffer.putFloat(gravity.x)
        buffer.putFloat(gravity.y)
        buffer.putFloat(gravity.z)
        buffer.putInt(count)
        return buffer.array()
    }

    @Suppress("LongMethod")
    public fun integrate(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val module = SpirvAssembler(VulkanShaderLayout.spirvVersionWord(apiVersion))
        module.capability(SpirvEnum.CAPABILITY_SHADER)
        val floatType = module.typeFloat()
        val uintType = module.typeInt(signed = false)
        val vec4Type = module.typeVector(floatType, 4)
        // Flattened storage: struct ParticleBuffer { vec4 data[]; } where
        // particle i occupies data[2i] (positionLife) and data[2i+1]
        // (velocitySize) — byte-identical to ParticleBufferLayout. The
        // previous form nested a struct Particle decorated Block inside
        // the buffer Block; Block is only legal on the outermost struct
        // of a buffer variable, and Mesa/lavapipe rejects the nested
        // decoration at pipeline creation with VK_ERROR_UNKNOWN (-13)
        // while accepting the same module shape for graphics. Flattening
        // removes the nested struct entirely, so no driver has to
        // interpret nested-block layout. VulkanShaders.validate now
        // rejects nested Block decorations in unit tests.
        val particleArray = module.typeRuntimeArray(vec4Type)
        module.decorate(particleArray, SpirvDecoration.ARRAY_STRIDE, 16)
        val bufferStruct = module.typeStruct(listOf(particleArray))
        module.decorate(bufferStruct, SpirvEnum.DECORATION_BLOCK)
        module.memberDecorate(bufferStruct, 0, SpirvEnum.DECORATION_OFFSET, 0)
        val bufferVariable =
            module.globalVariable(SpirvEnum.STORAGE_BUFFER, bufferStruct, "particles")
        module.decorate(bufferVariable, SpirvEnum.DECORATION_DESCRIPTOR_SET, 0)
        module.decorate(bufferVariable, SpirvEnum.DECORATION_BINDING, BUFFER_BINDING)
        // Push constants: struct { float dt; float dragFactor; vec3
        // gravity; uint count; } with std430-ish offsets 0/4/16/28 —
        // vec3 alignment forces gravity to 16.
        val vec3Type = module.typeVector(floatType, 3)
        val pushStruct = module.typeStruct(listOf(floatType, floatType, vec3Type, uintType))
        module.decorate(pushStruct, SpirvEnum.DECORATION_BLOCK)
        module.memberDecorate(pushStruct, 0, SpirvEnum.DECORATION_OFFSET, 0)
        module.memberDecorate(pushStruct, 1, SpirvEnum.DECORATION_OFFSET, 4)
        module.memberDecorate(pushStruct, 2, SpirvEnum.DECORATION_OFFSET, 16)
        module.memberDecorate(pushStruct, 3, SpirvEnum.DECORATION_OFFSET, 28)
        val pushVariable =
            module.globalVariable(SpirvEnum.STORAGE_PUSH_CONSTANT, pushStruct, "params")
        val globalId =
            module.globalVariable(
                SpirvEnum.STORAGE_INPUT,
                module.typeVector(uintType, 3),
                "gl_GlobalInvocationID",
            )
        module.decorate(globalId, SpirvEnum.DECORATION_BUILT_IN, 28)

        val function = module.function(VulkanShaders.ENTRY_POINT)
        module.entryPoint(
            SpirvEnum.EXEC_GL_COMPUTE,
            function.functionId,
            VulkanShaders.ENTRY_POINT,
            listOf(bufferVariable, pushVariable, globalId),
        )
        module.executionMode(
            function.functionId,
            SpirvEnum.MODE_LOCAL_SIZE,
            ParticleBufferLayout.WORKGROUP_SIZE,
            1,
            1,
        )
        function.label()
        val idVector = function.load(module.typeVector(uintType, 3), globalId)
        val index = function.extract(uintType, idVector, 0)
        // count = params.count (member 3)
        val pushPtr = module.typePointer(SpirvEnum.STORAGE_PUSH_CONSTANT, uintType)
        val countPtr = function.accessChain(pushPtr, pushVariable, listOf(module.constantInt(3)))
        val count = function.load(uintType, countPtr)
        val inRange = function.binary(SpirvOp.U_LESS_THAN, module.typeBool(), index, count)
        val bodyLabel = function.newLabel()
        val mergeLabel = function.newLabel()
        function.selectionMerge(mergeLabel)
        function.branchConditional(inRange, bodyLabel, mergeLabel)
        function.emitLabel(bodyLabel)
        // positionLife = data[2*index], velocitySize = data[2*index+1]
        val vec4PtrType = module.typePointer(SpirvEnum.STORAGE_BUFFER, vec4Type)
        val baseIndex =
            function.binary(SpirvOp.I_MUL, uintType, index, module.constantUint(2))
        val positionPtr =
            function.accessChain(vec4PtrType, bufferVariable, listOf(module.constantInt(0), baseIndex))
        val velocityIndex =
            function.binary(SpirvOp.I_ADD, uintType, baseIndex, module.constantUint(1))
        val velocityPtr =
            function.accessChain(vec4PtrType, bufferVariable, listOf(module.constantInt(0), velocityIndex))
        val positionLife = function.load(vec4Type, positionPtr)
        val velocitySize = function.load(vec4Type, velocityPtr)
        val life = function.extract(floatType, positionLife, 3)
        val alive =
            function.binary(
                SpirvOp.F_ORD_GREATER_THAN,
                module.typeBool(),
                life,
                module.constantFloat(0f),
            )
        val integrateLabel = function.newLabel()
        val doneLabel = function.newLabel()
        function.selectionMerge(doneLabel)
        function.branchConditional(alive, integrateLabel, doneLabel)
        function.emitLabel(integrateLabel)
        // dt / dragFactor / gravity from push constants.
        val pushFloatPtr = module.typePointer(SpirvEnum.STORAGE_PUSH_CONSTANT, floatType)
        val dtPtr = function.accessChain(pushFloatPtr, pushVariable, listOf(module.constantInt(0)))
        val dt = function.load(floatType, dtPtr)
        val dragPtr = function.accessChain(pushFloatPtr, pushVariable, listOf(module.constantInt(1)))
        val dragFactor = function.load(floatType, dragPtr)
        val pushVec3Ptr = module.typePointer(SpirvEnum.STORAGE_PUSH_CONSTANT, vec3Type)
        val gravityPtr =
            function.accessChain(pushVec3Ptr, pushVariable, listOf(module.constantInt(2)))
        val gravity = function.load(vec3Type, gravityPtr)
        val newLife = function.fSub(floatType, life, dt)
        val position =
            function.shuffle(
                vec3Type,
                positionLife,
                positionLife,
                listOf(0, 1, 2),
            )
        val velocity =
            function.shuffle(
                vec3Type,
                velocitySize,
                velocitySize,
                listOf(0, 1, 2),
            )
        val size = function.extract(floatType, velocitySize, 3)
        val gravityStep = function.vectorTimesScalar(vec3Type, gravity, dt)
        val accelerated =
            function.binary(SpirvOp.F_ADD, vec3Type, velocity, gravityStep)
        val newVelocity = function.vectorTimesScalar(vec3Type, accelerated, dragFactor)
        val moveStep = function.vectorTimesScalar(vec3Type, newVelocity, dt)
        val newPosition = function.binary(SpirvOp.F_ADD, vec3Type, position, moveStep)
        val newPositionLife =
            function.construct(
                vec4Type,
                listOf(
                    function.extract(floatType, newPosition, 0),
                    function.extract(floatType, newPosition, 1),
                    function.extract(floatType, newPosition, 2),
                    newLife,
                ),
            )
        val newVelocitySize =
            function.construct(
                vec4Type,
                listOf(
                    function.extract(floatType, newVelocity, 0),
                    function.extract(floatType, newVelocity, 1),
                    function.extract(floatType, newVelocity, 2),
                    size,
                ),
            )
        function.store(positionPtr, newPositionLife)
        function.store(velocityPtr, newVelocitySize)
        function.branch(doneLabel)
        function.emitLabel(doneLabel)
        function.branch(mergeLabel)
        function.emitLabel(mergeLabel)
        function.returnVoid()
        function.finish()
        return module.build()
    }
}

/**
 * Native runner: uploads a particle buffer, dispatches the integrate
 * shader, reads it back. Used by tests (honest skip without a device)
 * and as the shape the renderer's persistent particle system takes.
 */
public object VulkanParticleCompute {
    public fun descriptorLayout(): DescriptorSetLayout =
        DescriptorSetLayout(
            listOf(
                DescriptorBinding(
                    binding = ParticleComputeShader.BUFFER_BINDING,
                    kind = DescriptorKind.STORAGE_BUFFER,
                    stages = setOf(ShaderStage.COMPUTE),
                ),
            ),
        )

    @Suppress("LongMethod")
    public fun integrateOnce(
        backend: VulkanBackend,
        particles: Array<Particle>,
        dt: Float,
        drag: Float,
        gravity: Vec3,
        apiVersion: VulkanVersion? = null,
    ): Array<Particle> {
        require(particles.isNotEmpty()) { "particle array must not be empty" }
        val bytes = ParticleBufferLayout.pack(particles)
        val buffer =
            backend.createBuffer(
                bytes.size.toLong(),
                setOf(BufferUsage.STORAGE, BufferUsage.TRANSFER_SRC, BufferUsage.TRANSFER_DST),
                MemoryKind.HOST_COHERENT,
                "particles",
            )
        var shader: VulkanShaderModule? = null
        var setLayout: VulkanDescriptorSetLayout? = null
        var layout: VulkanPipelineLayout? = null
        var pool: VulkanDescriptorPool? = null
        try {
            backend.writeBuffer(buffer, 0, bytes)
            shader =
                VulkanShaderModule.create(
                    backend,
                    ShaderStage.COMPUTE,
                    ParticleComputeShader.integrate(apiVersion ?: backend.features.apiVersion),
                    label = "particle-integrate",
                )
            val desc = descriptorLayout()
            setLayout = VulkanDescriptorSetLayout.create(backend, desc)
            layout =
                VulkanPipelineLayout.create(
                    backend,
                    listOf(setLayout),
                    listOf(
                        PushConstantRangeDesc(
                            stages = setOf(ShaderStage.COMPUTE),
                            offset = 0,
                            size = ParticleComputeShader.PUSH_CONSTANT_BYTES,
                        ),
                    ),
                )
            pool = VulkanDescriptorPool.create(backend, listOf(desc), setsPerLayout = 1)
            val pipeline = VulkanComputePipeline.create(backend, shader, layout)
            try {
                val set = pool.allocate(setLayout)
                pool.writeBuffer(
                    set,
                    ParticleComputeShader.BUFFER_BINDING,
                    DescriptorKind.STORAGE_BUFFER,
                    buffer.handle,
                )
                val push =
                    ParticleComputeShader.pushConstants(dt, drag, gravity, particles.size)
                backend.submitAndWait { commandBuffer ->
                    pipeline.bind(commandBuffer)
                    pipeline.bindDescriptorSet(commandBuffer, set)
                    MemoryStack.stackPush().use { stack ->
                        val pushBuffer = stack.malloc(push.size)
                        pushBuffer.put(push)
                        pushBuffer.flip()
                        VK10.vkCmdPushConstants(
                            commandBuffer,
                            layout.handle,
                            VK10.VK_SHADER_STAGE_COMPUTE_BIT,
                            0,
                            pushBuffer,
                        )
                    }
                    VK10.vkCmdDispatch(
                        commandBuffer,
                        ParticleBufferLayout.dispatchGroups(particles.size),
                        1,
                        1,
                    )
                }
            } finally {
                pipeline.close()
            }
            val readback = backend.readBuffer(buffer, 0, bytes.size)
            return ParticleBufferLayout.unpack(readback, particles.size)
        } finally {
            pool?.close()
            layout?.close()
            setLayout?.close()
            shader?.close()
            backend.destroyBuffer(buffer)
        }
    }

    /**
     * Ladder form of [integrateOnce]: tries the flattened module at the
     * device SPIR-V level, then at SPIR-V 1.0, recording every attempt.
     * Only creation-stage rejections (shader module / pipeline) fall
     * through to the next candidate; dispatch/readback failures are
     * engine bugs and propagate. When every candidate is rejected at
     * creation the caller gets the full record — never a silent skip
     * and never a CPU result dressed up as GPU output. Callers that
     * want the CPU reference as an explicit fallback use
     * [integrateCpuReference] and label it as such.
     */
    public fun integrateWithLadder(
        backend: VulkanBackend,
        particles: Array<Particle>,
        dt: Float,
        drag: Float,
        gravity: Vec3,
    ): ParticleComputeOutcome {
        val attempts = mutableListOf<ParticleComputeAttempt>()
        val versions =
            listOf(backend.features.apiVersion, VulkanVersion(1, 0, 0)).distinct()
        for (version in versions) {
            try {
                val result = integrateOnce(backend, particles, dt, drag, gravity, version)
                attempts +=
                    ParticleComputeAttempt(version, ComputeStage.SUCCEEDED, 0, "dispatch+readback ok")
                return ParticleComputeOutcome(result, attempts, usedCpuFallback = false)
            } catch (failure: VulkanCallException) {
                val stage = ComputeLadder.stageForOperation(failure.operation)
                attempts +=
                    ParticleComputeAttempt(
                        version,
                        stage,
                        failure.result,
                        failure.message ?: failure.operation,
                    )
                if (stage != ComputeStage.SHADER_MODULE && stage != ComputeStage.PIPELINE_CREATION) {
                    throw failure
                }
            }
        }
        throw ParticleComputeUnavailableException(attempts)
    }

    /**
     * CPU reference for one integrate step, mirroring the shader math
     * exactly (life -= dt; velocity = (velocity + gravity*dt) *
     * dragFactor; position += velocity*dt; dead particles untouched).
     * This is the declared fallback and the test oracle — it is never
     * substituted silently for a GPU dispatch.
     */
    public fun integrateCpuReference(
        particles: Array<Particle>,
        dt: Float,
        drag: Float,
        gravity: Vec3,
    ): Array<Particle> {
        val dragFactor = max(0f, 1f - drag * dt)
        return Array(particles.size) { index ->
            val particle = particles[index]
            if (particle.life <= 0f) {
                particle
            } else {
                val velocity = (particle.velocity + gravity * dt) * dragFactor
                particle.copy(
                    position = particle.position + velocity * dt,
                    velocity = velocity,
                    life = particle.life - dt,
                )
            }
        }
    }
}

/** One particle-compute ladder attempt. */
public data class ParticleComputeAttempt(
    public val apiVersion: VulkanVersion,
    public val stage: ComputeStage,
    public val result: Int,
    public val detail: String,
) {
    public fun describe(): String = "particle-compute spirvApi=$apiVersion stage=$stage result=$result $detail"
}

/** Successful particle dispatch plus the attempts that led to it. */
public class ParticleComputeOutcome(
    public val particles: Array<Particle>,
    public val attempts: List<ParticleComputeAttempt>,
    public val usedCpuFallback: Boolean,
) {
    public fun describe(): String =
        attempts.joinToString(separator = "\n") { it.describe() } +
            "\nusedCpuFallback=$usedCpuFallback particles=${particles.size}"
}

/** Every ladder candidate was rejected at creation; carries the record. */
public class ParticleComputeUnavailableException(
    public val attempts: List<ParticleComputeAttempt>,
) : RuntimeException(
        "particle compute rejected at creation on every candidate:\n" +
            attempts.joinToString(separator = "\n") { it.describe() },
    )
