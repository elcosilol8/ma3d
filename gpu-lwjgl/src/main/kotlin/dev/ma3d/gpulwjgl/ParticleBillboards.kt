package dev.ma3d.gpulwjgl

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import dev.ma3d.math.Vec4
import dev.ma3d.renderpbr.BlendState
import dev.ma3d.renderpbr.BufferUsage
import dev.ma3d.renderpbr.CullMode
import dev.ma3d.renderpbr.DepthStencilState
import dev.ma3d.renderpbr.DescriptorBinding
import dev.ma3d.renderpbr.DescriptorKind
import dev.ma3d.renderpbr.DescriptorSetLayout
import dev.ma3d.renderpbr.MemoryKind
import dev.ma3d.renderpbr.RasterState
import dev.ma3d.renderpbr.ShaderStage
import dev.ma3d.renderpbr.SpirvEnum
import dev.ma3d.renderpbr.SpirvOp
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * GPU particle emission, compaction and billboard drawing — the pieces
 * that make [VulkanParticleSystem] presentable in the presenter.
 *
 * Wave 7. Before this, particles integrated on GPU but spawned on CPU
 * ([ParticleSimulation]) and had no draw path at all. Now:
 *
 * - [ParticleEmissionShader] respawns dead particles on GPU under a
 *   per-frame emission budget (atomic ticket), with a hash RNG keyed
 *   by particle index + frame seed, mirroring [ParticleSimulation]'s
 *   shape/direction math. Which dead slots win the ticket race is
 *   deliberately nondeterministic; how many spawn is exact.
 * - [ParticleCompactionShader] appends alive indices so the indirect
 *   instance count from [VulkanParticleSystem.recordStep] actually
 *   draws the alive set (without compaction, instance i would read
 *   particle i and alive particles past the count would vanish).
 * - [ParticleBillboardShaders] draws camera-facing quads straight
 *   from the particle SSBO (no vertex buffer), soft-disc alpha,
 *   life fade. The buffer stores no totalLife, so fade is by
 *   remaining life against a fade window, not age fraction.
 *
 * [ParticleBillboardRenderer] owns the system plus these passes and
 * is what the presenter drives. Creation failure is a declared
 * fallback ([ParticleBillboardRenderer.createOrNull]), never a fake.
 */

/** Deterministic hash RNG shared by the emission shader and its mirror. */
public object ParticleHashRng {
    public fun hash(seed: UInt): UInt {
        var h = seed
        h = h xor (h shr 16)
        h *= 2246822519u
        h = h xor (h shr 13)
        h *= 3266489917u
        h = h xor (h shr 16)
        return h
    }

    /** Uniform float in [0, 1) from the top 24 bits. */
    public fun rand01(seed: UInt): Float = (hash(seed) shr 8).toFloat() / 16777216f

    /** Stream [stream] for particle [index] in frame [frameSeed]. */
    public fun stream(
        index: Int,
        frameSeed: Int,
        stream: Int,
        configSeed: Int,
    ): Float =
        rand01(
            index.toUInt() * 2654435761u +
                frameSeed.toUInt() * 40503u +
                stream.toUInt() * 97u +
                configSeed.toUInt(),
        )
}

/** GPU respawn of dead particles under an emission budget. */
public object ParticleEmissionShader {
    public const val PARTICLES_BINDING: Int = 0
    public const val COUNTER_BINDING: Int = 1
    public const val PUSH_CONSTANT_BYTES: Int = 96
    public const val LOCAL_SIZE: Int = 64

    public fun bindings(): List<Pair<Int, DescriptorKind>> =
        listOf(
            PARTICLES_BINDING to DescriptorKind.STORAGE_BUFFER,
            COUNTER_BINDING to DescriptorKind.STORAGE_BUFFER,
        )

    @Suppress("LongParameterList")
    public fun packPushConstants(
        config: ParticleEmitterConfig,
        budget: Int,
        frameSeed: Int,
        origin: Vec3,
    ): ByteArray {
        val direction = config.direction.normalized()
        val buffer = ByteBuffer.allocate(PUSH_CONSTANT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        // vec4 0: capacity, budget, frameSeed, shape
        buffer.putFloat(config.capacity.toFloat())
        buffer.putFloat(budget.toFloat())
        buffer.putFloat(frameSeed.toFloat())
        buffer.putFloat(config.shape.ordinal.toFloat())
        // vec4 1: origin.xyz, shapeRadius
        buffer.putFloat(origin.x)
        buffer.putFloat(origin.y)
        buffer.putFloat(origin.z)
        buffer.putFloat(config.shapeRadius)
        // vec4 2: direction.xyz, cos(coneHalfAngle)
        buffer.putFloat(direction.x)
        buffer.putFloat(direction.y)
        buffer.putFloat(direction.z)
        buffer.putFloat(cos(config.coneHalfAngleRadians))
        // vec4 3: speedMin, speedMax, lifetimeMin, lifetimeMax
        buffer.putFloat(config.speedMin)
        buffer.putFloat(config.speedMax)
        buffer.putFloat(config.lifetimeMin)
        buffer.putFloat(config.lifetimeMax)
        // vec4 4: sizeMin, sizeMax, boxExtents.x, boxExtents.y
        buffer.putFloat(config.sizeMin)
        buffer.putFloat(config.sizeMax)
        buffer.putFloat(config.boxExtents.x)
        buffer.putFloat(config.boxExtents.y)
        // vec4 5: boxExtents.z, configSeed, 0, 0
        buffer.putFloat(config.boxExtents.z)
        buffer.putFloat(config.seed.toFloat())
        buffer.putFloat(0f)
        buffer.putFloat(0f)
        return buffer.array()
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod")
    public fun emit(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val builder = ComputeShaderBuilder(apiVersion, LOCAL_SIZE)
        val particles =
            builder.bufferStructVec4(PARTICLES_BINDING, "particles", fieldCount = 2)
        val counter = builder.bufferUint(COUNTER_BINDING, "emissionCounter")
        builder.pushConstants(vec4Count = 6)
        builder.beginBody()
        val index = builder.globalIdComponent(0)
        val head = builder.pushVec4(0)
        val capacity = builder.floatToUint(builder.extract(head, 0))
        val budget = builder.floatToUint(builder.extract(head, 1))
        val frameSeed = builder.floatToUint(builder.extract(head, 2))
        val shape = builder.extract(head, 3)
        builder.guardReturn(builder.uLess(index, capacity)) {
            val posLife = builder.loadField(particles, index, 0)
            val life = builder.extract(posLife, 3)
            builder.ifThen(builder.fLessEq(life, builder.constFloat(0f))) {
                val ticket = builder.atomicAddUint(counter, builder.constUint(0), builder.constUint(1))
                builder.ifThen(builder.uLess(ticket, budget)) {
                    spawn(builder, particles, index, frameSeed, shape)
                }
            }
        }
        return builder.finish()
    }

    @Suppress("LongMethod")
    private fun spawn(
        builder: ComputeShaderBuilder,
        particles: ComputeBufferDecl,
        index: Int,
        frameSeed: Int,
        shape: Int,
    ) {
        val originRadius = builder.pushVec4(1)
        val directionCos = builder.pushVec4(2)
        val speedLife = builder.pushVec4(3)
        val sizeBox = builder.pushVec4(4)
        val boxSeed = builder.pushVec4(5)
        val configSeed = builder.floatToUint(builder.extract(boxSeed, 1))

        fun rand(stream: Int): Int {
            val seed =
                builder.uAdd(
                    builder.uAdd(
                        builder.uMul(index, builder.constUint(2654435761u.toInt())),
                        builder.uMul(frameSeed, builder.constUint(40503)),
                    ),
                    builder.uAdd(
                        builder.uMul(builder.constUint(stream), builder.constUint(97)),
                        configSeed,
                    ),
                )
            var h = seed
            h = builder.bitXor(h, builder.shiftRight(h, builder.constUint(16)))
            h = builder.uMul(h, builder.constUint(2246822519u.toInt()))
            h = builder.bitXor(h, builder.shiftRight(h, builder.constUint(13)))
            h = builder.uMul(h, builder.constUint(3266489917u.toInt()))
            h = builder.bitXor(h, builder.shiftRight(h, builder.constUint(16)))
            return builder.fDiv(
                builder.uintToFloat(builder.shiftRight(h, builder.constUint(8))),
                builder.constFloat(16777216f),
            )
        }
        val r0 = rand(0)
        val r1 = rand(1)
        val r2 = rand(2)
        val r3 = rand(3)
        val r4 = rand(4)
        val r5 = rand(5)
        val r6 = rand(6)
        val r7 = rand(7)
        val one = builder.constFloat(1f)
        val two = builder.constFloat(2f)
        val zero = builder.constFloat(0f)
        val twoPi = builder.constFloat(6.2831855f)

        fun unitDirection(
            ra: Int,
            rb: Int,
        ): Int {
            val z = builder.fSub(builder.fMul(two, ra), one)
            val phi = builder.fMul(twoPi, rb)
            val s = builder.sqrt(builder.fMax(zero, builder.fSub(one, builder.fMul(z, z))))
            return builder.vec3Of(
                builder.fMul(s, builder.cos(phi)),
                builder.fMul(s, builder.sin(phi)),
                z,
            )
        }
        val radius = builder.extract(originRadius, 3)
        val isSphere = builder.fLess(shape, builder.constFloat(1.5f))
        val isPoint = builder.fLess(shape, builder.constFloat(0.5f))
        val isBox = builder.fGreater(shape, builder.constFloat(2.5f))
        // Offset: point 0, sphere dir*radius*r2, cone dir*radius/4,
        // box (2r-1)*extents. Selected, not branched, so the mirror
        // stays a pure function of the same random streams.
        val sphereOffset =
            builder.vScale(builder.vec3Type, unitDirection(r0, r1), builder.fMul(radius, r2))
        val coneOffset =
            builder.vScale(
                builder.vec3Type,
                unitDirection(r0, r1),
                builder.fMul(radius, builder.constFloat(0.25f)),
            )
        val boxOffset =
            builder.vec3Of(
                builder.fMul(
                    builder.fSub(builder.fMul(two, r0), one),
                    builder.extract(sizeBox, 2),
                ),
                builder.fMul(
                    builder.fSub(builder.fMul(two, r1), one),
                    builder.extract(sizeBox, 3),
                ),
                builder.fMul(
                    builder.fSub(builder.fMul(two, r2), one),
                    builder.extract(boxSeed, 0),
                ),
            )
        val zeroVec = builder.vec3Of(zero, zero, zero)
        val shapedOffset =
            builder.selectVec(
                builder.vec3Type,
                isBox,
                boxOffset,
                builder.selectVec(
                    builder.vec3Type,
                    builder.and(isSphere, builder.not(isPoint)),
                    sphereOffset,
                    coneOffset,
                ),
            )
        val offset = builder.selectVec(builder.vec3Type, isPoint, zeroVec, shapedOffset)
        // Direction: sphere shape flies outward, everything else
        // samples the cone around the configured direction.
        val baseDirection = builder.xyz(directionCos)
        val cosCone = builder.extract(directionCos, 3)
        val cosTheta = builder.fMix(cosCone, one, r3)
        val sinTheta =
            builder.sqrt(builder.fMax(zero, builder.fSub(one, builder.fMul(cosTheta, cosTheta))))
        val phi = builder.fMul(twoPi, r4)
        val helper =
            builder.selectVec(
                builder.vec3Type,
                builder.fLess(
                    builder.ext(GlslStd450Ops.F_ABS, builder.extract(baseDirection, 1)),
                    builder.constFloat(0.9f),
                ),
                builder.vec3Of(zero, one, zero),
                builder.vec3Of(one, zero, zero),
            )
        val tangent =
            builder.normalize3(
                builder.extVec(
                    builder.vec3Type,
                    GlslStd450Ops.CROSS,
                    baseDirection,
                    helper,
                ),
            )
        val bitangent =
            builder.extVec(builder.vec3Type, GlslStd450Ops.CROSS, baseDirection, tangent)
        val coneDirection =
            builder.vAdd(
                builder.vec3Type,
                builder.vScale(builder.vec3Type, baseDirection, cosTheta),
                builder.vScale(
                    builder.vec3Type,
                    builder.vAdd(
                        builder.vec3Type,
                        builder.vScale(builder.vec3Type, tangent, builder.cos(phi)),
                        builder.vScale(builder.vec3Type, bitangent, builder.sin(phi)),
                    ),
                    sinTheta,
                ),
            )
        val direction =
            builder.selectVec(
                builder.vec3Type,
                builder.and(isSphere, builder.not(isPoint)),
                unitDirection(r3, r4),
                coneDirection,
            )
        val speed =
            builder.fMix(builder.extract(speedLife, 0), builder.extract(speedLife, 1), r5)
        val life =
            builder.fMix(builder.extract(speedLife, 2), builder.extract(speedLife, 3), r6)
        val size =
            builder.fMix(builder.extract(sizeBox, 0), builder.extract(sizeBox, 1), r7)
        val position = builder.vAdd(builder.vec3Type, builder.xyz(originRadius), offset)
        val velocity = builder.vScale(builder.vec3Type, direction, speed)
        builder.storeField(
            particles,
            index,
            0,
            builder.vec4Of(
                builder.extract(position, 0),
                builder.extract(position, 1),
                builder.extract(position, 2),
                life,
            ),
        )
        builder.storeField(
            particles,
            index,
            1,
            builder.vec4Of(
                builder.extract(velocity, 0),
                builder.extract(velocity, 1),
                builder.extract(velocity, 2),
                size,
            ),
        )
    }
}

/** CPU mirror of the emission spawn math (same streams, same shapes). */
public object ParticleEmissionReference {
    public fun spawnParticle(
        config: ParticleEmitterConfig,
        origin: Vec3,
        index: Int,
        frameSeed: Int,
    ): Particle {
        fun rand(stream: Int): Float = ParticleHashRng.stream(index, frameSeed, stream, config.seed)
        val r0 = rand(0)
        val r1 = rand(1)
        val r2 = rand(2)
        val r3 = rand(3)
        val r4 = rand(4)
        val r5 = rand(5)
        val r6 = rand(6)
        val r7 = rand(7)

        fun unitDirection(
            ra: Float,
            rb: Float,
        ): Vec3 {
            val z = 2f * ra - 1f
            val phi = 6.2831855f * rb
            val s = sqrt(maxOf(0f, 1f - z * z))
            return Vec3(s * cos(phi), s * sin(phi), z)
        }
        val offset =
            when (config.shape) {
                EmitterShape.POINT -> Vec3.ZERO
                EmitterShape.SPHERE -> unitDirection(r0, r1) * (config.shapeRadius * r2)
                EmitterShape.CONE -> unitDirection(r0, r1) * (config.shapeRadius * 0.25f)
                EmitterShape.BOX ->
                    Vec3(
                        (2f * r0 - 1f) * config.boxExtents.x,
                        (2f * r1 - 1f) * config.boxExtents.y,
                        (2f * r2 - 1f) * config.boxExtents.z,
                    )
            }
        val direction =
            if (config.shape == EmitterShape.SPHERE) {
                unitDirection(r3, r4)
            } else {
                val base = config.direction.normalized()
                val cosCone = cos(config.coneHalfAngleRadians)
                val cosTheta = cosCone + (1f - cosCone) * r3
                val sinTheta = sqrt(maxOf(0f, 1f - cosTheta * cosTheta))
                val phi = 6.2831855f * r4
                val helper = if (kotlin.math.abs(base.y) < 0.9f) Vec3(0f, 1f, 0f) else Vec3(1f, 0f, 0f)
                val tangent = base.cross(helper).normalized()
                val bitangent = base.cross(tangent)
                base * cosTheta +
                    (tangent * cos(phi) + bitangent * sin(phi)) * sinTheta
            }
        val life = config.lifetimeMin + (config.lifetimeMax - config.lifetimeMin) * r6
        return Particle(
            position = origin + offset,
            life = life,
            velocity = direction * (config.speedMin + (config.speedMax - config.speedMin) * r5),
            size = config.sizeMin + (config.sizeMax - config.sizeMin) * r7,
            totalLife = life,
        )
    }

    /** Emission budget accumulator: fractional carry, capacity-capped. */
    public class BudgetAccumulator(
        public val config: ParticleEmitterConfig,
    ) {
        private var carry: Float = 0f

        public var totalBudgeted: Long = 0
            private set

        public fun budgetFor(dt: Float): Int {
            require(dt >= 0f) { "dt must be >= 0" }
            carry += config.emissionRate * dt
            val budget = minOf(carry.toInt(), config.capacity)
            carry -= budget
            if (carry > config.capacity) carry = config.capacity.toFloat()
            totalBudgeted += budget
            return budget
        }
    }
}

/** Appends alive particle indices for the indirect billboard draw. */
public object ParticleCompactionShader {
    public const val PARTICLES_BINDING: Int = 0
    public const val INDICES_BINDING: Int = 1
    public const val COUNTER_BINDING: Int = 2
    public const val PUSH_CONSTANT_BYTES: Int = 16
    public const val LOCAL_SIZE: Int = 64

    public fun bindings(): List<Pair<Int, DescriptorKind>> =
        listOf(
            PARTICLES_BINDING to DescriptorKind.STORAGE_BUFFER,
            INDICES_BINDING to DescriptorKind.STORAGE_BUFFER,
            COUNTER_BINDING to DescriptorKind.STORAGE_BUFFER,
        )

    public fun packPushConstants(capacity: Int): ByteArray {
        val buffer = ByteBuffer.allocate(PUSH_CONSTANT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putFloat(capacity.toFloat())
        buffer.putFloat(0f)
        buffer.putFloat(0f)
        buffer.putFloat(0f)
        return buffer.array()
    }

    public fun compact(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val builder = ComputeShaderBuilder(apiVersion, LOCAL_SIZE)
        val particles =
            builder.bufferStructVec4(
                PARTICLES_BINDING,
                "particles",
                fieldCount = 2,
                access = ComputeAccess.READ_ONLY,
            )
        val indices =
            builder.bufferUint(INDICES_BINDING, "aliveIndices", ComputeAccess.WRITE_ONLY)
        val counter = builder.bufferUint(COUNTER_BINDING, "compactionCounter")
        builder.pushConstants(vec4Count = 1)
        builder.beginBody()
        val index = builder.globalIdComponent(0)
        val capacity = builder.floatToUint(builder.extract(builder.pushVec4(0), 0))
        builder.guardReturn(builder.uLess(index, capacity)) {
            val life = builder.extract(builder.loadField(particles, index, 0), 3)
            builder.ifThen(builder.fGreater(life, builder.constFloat(0f))) {
                val slot = builder.atomicAddUint(counter, builder.constUint(0), builder.constUint(1))
                builder.storeElement(indices, slot, index)
            }
        }
        return builder.finish()
    }
}

/** Billboard vertex/fragment pair reading the particle SSBO directly. */
public object ParticleBillboardShaders {
    public const val PARTICLES_BINDING: Int = 0
    public const val INDICES_BINDING: Int = 1
    public const val PUSH_CONSTANT_BYTES: Int = 112

    public fun descriptorLayout(): DescriptorSetLayout =
        DescriptorSetLayout(
            listOf(
                DescriptorBinding(
                    PARTICLES_BINDING,
                    DescriptorKind.STORAGE_BUFFER,
                    stages = setOf(ShaderStage.VERTEX),
                ),
                DescriptorBinding(
                    INDICES_BINDING,
                    DescriptorKind.STORAGE_BUFFER,
                    stages = setOf(ShaderStage.VERTEX),
                ),
            ),
        )

    /**
     * Push layout: mat4 viewProjection (Vulkan clip, jittered),
     * vec4 cameraRight.xyz + sizeScale, vec4 cameraUp.xyz +
     * fadeSeconds, vec4 color.rgba.
     */
    @Suppress("LongParameterList")
    public fun packPushConstants(
        viewProjection: Mat4,
        cameraRight: Vec3,
        cameraUp: Vec3,
        sizeScale: Float,
        fadeSeconds: Float,
        color: Vec4,
    ): ByteArray {
        val buffer = ByteBuffer.allocate(PUSH_CONSTANT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        val columnMajor = VertexPacking.matrixColumnMajor(viewProjection)
        for (value in columnMajor) buffer.putFloat(value)
        buffer.putFloat(cameraRight.x)
        buffer.putFloat(cameraRight.y)
        buffer.putFloat(cameraRight.z)
        buffer.putFloat(sizeScale)
        buffer.putFloat(cameraUp.x)
        buffer.putFloat(cameraUp.y)
        buffer.putFloat(cameraUp.z)
        buffer.putFloat(fadeSeconds)
        buffer.putFloat(color.x)
        buffer.putFloat(color.y)
        buffer.putFloat(color.z)
        buffer.putFloat(color.w)
        return buffer.array()
    }

    /** Corner offsets for the 6 quad vertices, in draw order. */
    public fun cornerX(vertexIndex: Int): Float = if (vertexIndex == 1 || vertexIndex == 4 || vertexIndex == 5) 1f else -1f

    public fun cornerY(vertexIndex: Int): Float = if (vertexIndex == 2 || vertexIndex == 3 || vertexIndex == 5) 1f else -1f

    /** Life fade mirrored by the vertex shader: clamp(life/fade, 0, 1). */
    public fun fadeAlpha(
        life: Float,
        fadeSeconds: Float,
    ): Float = if (fadeSeconds <= 0f) 1f else (life / fadeSeconds).coerceIn(0f, 1f)

    @Suppress("LongMethod")
    public fun vertex(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val module = SpirvAssembler(VulkanShaderLayout.spirvVersionWord(apiVersion))
        module.capability(SpirvEnum.CAPABILITY_SHADER)
        val floatType = module.typeFloat()
        val intType = module.typeInt()
        val uintType = module.typeInt(signed = false)
        val boolType = module.typeBool()
        val vec2Type = module.typeVector(floatType, 2)
        val vec3Type = module.typeVector(floatType, 3)
        val vec4Type = module.typeVector(floatType, 4)
        val mat4Type = module.typeMatrix(vec4Type, 4)
        // Particle SSBO: struct { Particle particles[] } stride 32.
        val particleStruct = module.typeStruct(listOf(vec4Type, vec4Type))
        module.memberDecorate(particleStruct, 0, SpirvEnum.DECORATION_OFFSET, 0)
        module.memberDecorate(particleStruct, 1, SpirvEnum.DECORATION_OFFSET, 16)
        val particleArray = module.typeRuntimeArray(particleStruct)
        module.decorate(particleArray, ComputeDecorations.ARRAY_STRIDE, ParticleBufferLayout.STRIDE_BYTES)
        val particleBlock = module.typeStruct(listOf(particleArray))
        module.decorate(particleBlock, SpirvEnum.DECORATION_BLOCK)
        module.memberDecorate(particleBlock, 0, SpirvEnum.DECORATION_OFFSET, 0)
        val particles =
            module.globalVariable(SpirvEnum.STORAGE_BUFFER, particleBlock, "particles")
        module.decorate(particles, SpirvEnum.DECORATION_DESCRIPTOR_SET, 0)
        module.decorate(particles, SpirvEnum.DECORATION_BINDING, PARTICLES_BINDING)
        module.decorate(particles, VulkanComputeShaders.DECORATION_NON_WRITABLE)
        // Alive index SSBO: struct { uint indices[] } stride 4.
        val indexArray = module.typeRuntimeArray(uintType)
        module.decorate(indexArray, ComputeDecorations.ARRAY_STRIDE, 4)
        val indexBlock = module.typeStruct(listOf(indexArray))
        module.decorate(indexBlock, SpirvEnum.DECORATION_BLOCK)
        module.memberDecorate(indexBlock, 0, SpirvEnum.DECORATION_OFFSET, 0)
        val indices = module.globalVariable(SpirvEnum.STORAGE_BUFFER, indexBlock, "aliveIndices")
        module.decorate(indices, SpirvEnum.DECORATION_DESCRIPTOR_SET, 0)
        module.decorate(indices, SpirvEnum.DECORATION_BINDING, INDICES_BINDING)
        module.decorate(indices, VulkanComputeShaders.DECORATION_NON_WRITABLE)
        // Push constants: mat4 + vec4[3].
        val pushArray = module.typeArray(vec4Type, module.constantInt(3))
        module.decorate(pushArray, ComputeDecorations.ARRAY_STRIDE, 16)
        val pushStruct = module.typeStruct(listOf(mat4Type, pushArray))
        module.decorate(pushStruct, SpirvEnum.DECORATION_BLOCK)
        module.memberDecorate(pushStruct, 0, SpirvEnum.DECORATION_OFFSET, 0)
        module.memberDecorate(pushStruct, 0, ComputeDecorations.COL_MAJOR)
        module.memberDecorate(pushStruct, 0, ComputeDecorations.MATRIX_STRIDE, 16)
        module.memberDecorate(pushStruct, 1, SpirvEnum.DECORATION_OFFSET, 64)
        val push = module.globalVariable(SpirvEnum.STORAGE_PUSH_CONSTANT, pushStruct, "push")
        val vertexIndex = module.globalVariable(SpirvEnum.STORAGE_INPUT, intType, "gl_VertexIndex")
        module.decorate(vertexIndex, SpirvEnum.DECORATION_BUILT_IN, 42)
        val instanceIndex =
            module.globalVariable(SpirvEnum.STORAGE_INPUT, intType, "gl_InstanceIndex")
        module.decorate(instanceIndex, SpirvEnum.DECORATION_BUILT_IN, 43)
        val glPosition = module.globalVariable(SpirvEnum.STORAGE_OUTPUT, vec4Type, "gl_Position")
        module.decorate(glPosition, SpirvEnum.DECORATION_BUILT_IN, SpirvEnum.BUILT_IN_POSITION)
        val uvOut = module.globalVariable(SpirvEnum.STORAGE_OUTPUT, vec2Type, "vUv")
        module.decorate(uvOut, SpirvEnum.DECORATION_LOCATION, 0)
        val colorOut = module.globalVariable(SpirvEnum.STORAGE_OUTPUT, vec4Type, "vColor")
        module.decorate(colorOut, SpirvEnum.DECORATION_LOCATION, 1)
        val function = module.function(VulkanShaders.ENTRY_POINT)
        module.entryPoint(
            SpirvEnum.EXEC_VERTEX,
            function.functionId,
            VulkanShaders.ENTRY_POINT,
            listOf(particles, indices, push, vertexIndex, instanceIndex, glPosition, uvOut, colorOut),
        )
        function.label()
        val zero = module.constantFloat(0f)
        val one = module.constantFloat(1f)
        // particleIndex = indices[instanceIndex]
        val indexPointerType = module.typePointer(SpirvEnum.STORAGE_BUFFER, uintType)
        val instance = function.load(intType, instanceIndex)
        val indexPointer =
            function.accessChain(indexPointerType, indices, listOf(module.constantInt(0), instance))
        val particleIndex = function.load(uintType, indexPointer)
        val vec4PointerType = module.typePointer(SpirvEnum.STORAGE_BUFFER, vec4Type)
        val posLife =
            function.load(
                vec4Type,
                function.accessChain(
                    vec4PointerType,
                    particles,
                    listOf(module.constantInt(0), particleIndex, module.constantInt(0)),
                ),
            )
        val velSize =
            function.load(
                vec4Type,
                function.accessChain(
                    vec4PointerType,
                    particles,
                    listOf(module.constantInt(0), particleIndex, module.constantInt(1)),
                ),
            )
        // Push values.
        val mat4PointerType = module.typePointer(SpirvEnum.STORAGE_PUSH_CONSTANT, mat4Type)
        val viewProjection =
            function.load(
                mat4Type,
                function.accessChain(mat4PointerType, push, listOf(module.constantInt(0))),
            )
        val pushVec4PointerType = module.typePointer(SpirvEnum.STORAGE_PUSH_CONSTANT, vec4Type)

        fun pushVec4(index: Int): Int =
            function.load(
                vec4Type,
                function.accessChain(
                    pushVec4PointerType,
                    push,
                    listOf(module.constantInt(1), module.constantInt(index)),
                ),
            )
        val rightScale = pushVec4(0)
        val upFade = pushVec4(1)
        val color = pushVec4(2)
        val right = function.shuffle(vec3Type, rightScale, rightScale, listOf(0, 1, 2))
        val up = function.shuffle(vec3Type, upFade, upFade, listOf(0, 1, 2))
        val sizeScale = function.extract(floatType, rightScale, 3)
        val fadeSeconds = function.extract(floatType, upFade, 3)
        // Corner from vertex index (see cornerX/cornerY).
        val vi = function.load(intType, vertexIndex)

        fun isIndex(value: Int): Int = function.binary(SpirvOp.I_EQUAL, boolType, vi, module.constantInt(value))

        fun anyOf(vararg values: Int): Int {
            var result = isIndex(values[0])
            for (value in values.drop(1)) {
                result = function.binary(SpirvOp.LOGICAL_OR, boolType, result, isIndex(value))
            }
            return result
        }
        val cornerX =
            function.select(floatType, anyOf(1, 4, 5), one, module.constantFloat(-1f))
        val cornerY =
            function.select(floatType, anyOf(2, 3, 5), one, module.constantFloat(-1f))
        val center = function.shuffle(vec3Type, posLife, posLife, listOf(0, 1, 2))
        val life = function.extract(floatType, posLife, 3)
        val size = function.extract(floatType, velSize, 3)
        val halfSize =
            function.fMul(
                floatType,
                function.fMul(floatType, size, sizeScale),
                module.constantFloat(0.5f),
            )
        val offset =
            function.fAdd(
                vec3Type,
                function.vectorTimesScalar(
                    vec3Type,
                    right,
                    function.fMul(floatType, cornerX, halfSize),
                ),
                function.vectorTimesScalar(
                    vec3Type,
                    up,
                    function.fMul(floatType, cornerY, halfSize),
                ),
            )
        val world = function.fAdd(vec3Type, center, offset)
        val world4 =
            function.construct(
                vec4Type,
                listOf(
                    function.extract(floatType, world, 0),
                    function.extract(floatType, world, 1),
                    function.extract(floatType, world, 2),
                    one,
                ),
            )
        function.store(glPosition, function.matrixTimesVector(vec4Type, viewProjection, world4))
        function.store(uvOut, function.construct(vec2Type, listOf(cornerX, cornerY)))
        // alpha = color.a * clamp(life / fadeSeconds, 0, 1)
        val glsl = module.importGlslStd450()
        val fade =
            function.extInst(
                floatType,
                glsl,
                GlslStd450Ops.F_CLAMP,
                function.fDiv(floatType, life, fadeSeconds),
                zero,
                one,
            )
        function.store(
            colorOut,
            function.construct(
                vec4Type,
                listOf(
                    function.extract(floatType, color, 0),
                    function.extract(floatType, color, 1),
                    function.extract(floatType, color, 2),
                    function.fMul(floatType, function.extract(floatType, color, 3), fade),
                ),
            ),
        )
        function.returnVoid()
        function.finish()
        return module.build()
    }

    @Suppress("LongMethod")
    public fun fragment(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val module = SpirvAssembler(VulkanShaderLayout.spirvVersionWord(apiVersion))
        module.capability(SpirvEnum.CAPABILITY_SHADER)
        val floatType = module.typeFloat()
        val vec2Type = module.typeVector(floatType, 2)
        val vec4Type = module.typeVector(floatType, 4)
        val uvIn = module.globalVariable(SpirvEnum.STORAGE_INPUT, vec2Type, "vUv")
        module.decorate(uvIn, SpirvEnum.DECORATION_LOCATION, 0)
        val colorIn = module.globalVariable(SpirvEnum.STORAGE_INPUT, vec4Type, "vColor")
        module.decorate(colorIn, SpirvEnum.DECORATION_LOCATION, 1)
        val outColor = module.globalVariable(SpirvEnum.STORAGE_OUTPUT, vec4Type, "fragColor")
        module.decorate(outColor, SpirvEnum.DECORATION_LOCATION, 0)
        val function = module.function(VulkanShaders.ENTRY_POINT)
        module.entryPoint(
            SpirvEnum.EXEC_FRAGMENT,
            function.functionId,
            VulkanShaders.ENTRY_POINT,
            listOf(uvIn, colorIn, outColor),
        )
        module.executionMode(function.functionId, SpirvEnum.MODE_ORIGIN_UPPER_LEFT)
        function.label()
        val uv = function.load(vec2Type, uvIn)
        val color = function.load(vec4Type, colorIn)
        val glsl = module.importGlslStd450()
        val distance = function.extInst(floatType, glsl, GlslStd450Ops.LENGTH, uv)
        val disc =
            function.extInst(
                floatType,
                glsl,
                GlslStd450Ops.F_CLAMP,
                function.fSub(floatType, module.constantFloat(1f), distance),
                module.constantFloat(0f),
                module.constantFloat(1f),
            )
        val alpha =
            function.fMul(
                floatType,
                function.extract(floatType, color, 3),
                function.fMul(floatType, disc, disc),
            )
        function.store(
            outColor,
            function.construct(
                vec4Type,
                listOf(
                    function.extract(floatType, color, 0),
                    function.extract(floatType, color, 1),
                    function.extract(floatType, color, 2),
                    alpha,
                ),
            ),
        )
        function.returnVoid()
        function.finish()
        return module.build()
    }
}

/**
 * Persistent particle renderer for the presenter: emission +
 * integration + compaction recorded per frame, billboard draw inside
 * the opaque rendering scope. One system shared across frame slots;
 * counters are per slot because the host resets them after the slot
 * fence wait.
 */
@Suppress("LongParameterList", "TooManyFunctions")
public class ParticleBillboardRenderer private constructor(
    private val backend: VulkanBackend,
    public val config: ParticleEmitterConfig,
    public val slots: Int,
    public var origin: Vec3,
    public var color: Vec4,
    public var sizeScale: Float,
    public var fadeSeconds: Float,
    private val system: VulkanParticleSystem,
    private val emissionPass: VulkanComputePass,
    private val compactionPass: VulkanComputePass,
    private val emissionCounters: List<VulkanBuffer>,
    private val compactionCounters: List<VulkanBuffer>,
    private val indicesBuffer: VulkanBuffer,
    private val vertexShader: VulkanShaderModule,
    private val fragmentShader: VulkanShaderModule,
    private val setLayout: VulkanDescriptorSetLayout,
    private val pipelineLayout: VulkanPipelineLayout,
    private val pool: VulkanDescriptorPool,
    private val descriptorSet: Long,
) : AutoCloseable {
    private var closed: Boolean = false
    private val budget = ParticleEmissionReference.BudgetAccumulator(config)
    private val pipelines: MutableMap<String, VulkanGraphicsPipeline> = mutableMapOf()

    public var framesSimulated: Long = 0
        private set

    public var lastEmissionBudget: Int = 0
        private set

    public val aliveCount: Int
        get() = system.readAliveCount()

    /** Particle SSBO handle/size for frame-graph bindings. */
    public val particleBufferHandle: Long
        get() = system.particleBuffer.handle

    public val particleBufferBytes: Long
        get() = system.particleBuffer.sizeBytes

    /**
     * Records emission, integration and compaction. Call outside any
     * rendering scope, after the slot fence wait (host counter reset),
     * before the opaque pass that draws the billboards.
     */
    public fun recordSimulate(
        commandBuffer: VkCommandBuffer,
        slot: Int,
        dt: Float,
        frameIndex: Long,
    ) {
        check(!closed) { "particle renderer closed" }
        require(slot in 0 until slots) { "slot $slot out of range" }
        require(dt >= 0f) { "dt must be >= 0" }
        val emissionBudget = budget.budgetFor(dt)
        lastEmissionBudget = emissionBudget
        val zero =
            ByteBuffer
                .allocate(4)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0)
                .array()
        backend.writeBuffer(emissionCounters[slot], 0, zero)
        backend.writeBuffer(compactionCounters[slot], 0, zero)
        ComputeSync.hostWriteToComputeRead(commandBuffer, emissionCounters[slot])
        ComputeSync.hostWriteToComputeRead(commandBuffer, compactionCounters[slot])
        if (emissionBudget > 0) {
            emissionPass.writeBuffer(slot, ParticleEmissionShader.PARTICLES_BINDING, system.particleBuffer)
            emissionPass.writeBuffer(slot, ParticleEmissionShader.COUNTER_BINDING, emissionCounters[slot])
            emissionPass.recordDispatch(
                commandBuffer,
                slot,
                groupsX = ComputeDispatch.groups1d(config.capacity, ParticleEmissionShader.LOCAL_SIZE),
                pushBytes =
                    ParticleEmissionShader.packPushConstants(
                        config = config,
                        budget = emissionBudget,
                        frameSeed = frameIndex.toInt(),
                        origin = origin,
                    ),
            )
            ComputeSync.computeWriteToComputeRead(commandBuffer, system.particleBuffer)
        }
        system.recordStep(commandBuffer, dt)
        ComputeSync.computeWriteToComputeRead(commandBuffer, system.particleBuffer)
        compactionPass.writeBuffer(slot, ParticleCompactionShader.PARTICLES_BINDING, system.particleBuffer)
        compactionPass.writeBuffer(slot, ParticleCompactionShader.INDICES_BINDING, indicesBuffer)
        compactionPass.writeBuffer(slot, ParticleCompactionShader.COUNTER_BINDING, compactionCounters[slot])
        compactionPass.recordDispatch(
            commandBuffer,
            slot,
            groupsX = ComputeDispatch.groups1d(config.capacity, ParticleCompactionShader.LOCAL_SIZE),
            pushBytes = ParticleCompactionShader.packPushConstants(config.capacity),
        )
        ComputeSync.bufferBarrier(
            commandBuffer,
            indicesBuffer,
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_PIPELINE_STAGE_VERTEX_SHADER_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT,
        )
        ComputeSync.bufferBarrier(
            commandBuffer,
            system.particleBuffer,
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_PIPELINE_STAGE_VERTEX_SHADER_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT,
        )
        framesSimulated++
    }

    /** Billboard pipeline for one target shape; cached. */
    public fun pipeline(
        colorFormat: Int,
        depthFormat: Int?,
        dynamicRendering: Boolean,
        renderPass: VulkanRenderPass? = null,
    ): VulkanGraphicsPipeline {
        val key = "$colorFormat/$depthFormat/$dynamicRendering/${renderPass?.handle ?: 0}"
        return pipelines.getOrPut(key) {
            VulkanPipelines.createGraphics(
                backend = backend,
                vertexShader = vertexShader,
                fragmentShader = fragmentShader,
                layout = pipelineLayout,
                config =
                    VulkanGraphicsPipelineConfig(
                        vertexLayout = null,
                        raster = RasterState(cullMode = CullMode.NONE),
                        depthStencil =
                            DepthStencilState(depthTest = true, depthWrite = false),
                        blend = BlendState.ALPHA,
                        colorFormats = listOf(colorFormat),
                        depthFormat = depthFormat,
                        dynamicRendering = dynamicRendering,
                    ),
                renderPass = renderPass,
            )
        }
    }

    /**
     * Indirect billboard draw; call inside the opaque rendering
     * scope after scene draws. [jitterNdc] matches the scene pass so
     * TAA sees one consistent sampling grid.
     */
    @Suppress("LongParameterList")
    public fun recordDraw(
        commandBuffer: VkCommandBuffer,
        colorFormat: Int,
        depthFormat: Int?,
        dynamicRendering: Boolean,
        renderPass: VulkanRenderPass?,
        camera: PbrCamera,
        aspect: Float,
        jitterNdc: Vec2 = Vec2.ZERO,
    ) {
        check(!closed) { "particle renderer closed" }
        val pipeline = pipeline(colorFormat, depthFormat, dynamicRendering, renderPass)
        val forward = (camera.target - camera.position).normalized()
        val right = forward.cross(camera.up).normalized()
        val up = right.cross(forward)
        pipeline.bind(commandBuffer)
        pipeline.bindDescriptorSet(commandBuffer, descriptorSet)
        pipeline.pushConstants(
            commandBuffer,
            setOf(ShaderStage.VERTEX),
            0,
            ParticleBillboardShaders.packPushConstants(
                viewProjection =
                    VulkanUniformPacking.jitteredViewProjection(camera, aspect, jitterNdc),
                cameraRight = right,
                cameraUp = up,
                sizeScale = sizeScale,
                fadeSeconds = fadeSeconds,
                color = color,
            ),
        )
        VK10.vkCmdDrawIndirect(commandBuffer, system.indirectBuffer.handle, 0, 1, IndirectDrawLayout.BYTES)
    }

    public fun describe(): String =
        "particles capacity=${config.capacity} frames=$framesSimulated " +
            "budget=$lastEmissionBudget origin=$origin"

    override fun close() {
        if (closed) return
        closed = true
        pipelines.values.forEach { it.close() }
        pool.close()
        pipelineLayout.close()
        setLayout.close()
        fragmentShader.close()
        vertexShader.close()
        compactionPass.close()
        emissionPass.close()
        backend.destroyBuffer(indicesBuffer)
        compactionCounters.forEach { backend.destroyBuffer(it) }
        emissionCounters.forEach { backend.destroyBuffer(it) }
        system.close()
    }

    public companion object {
        /**
         * Creates the renderer, or null + exact driver failure. Only a
         * VulkanCallException becomes a fallback.
         */
        @Suppress("LongParameterList")
        public fun createOrNull(
            backend: VulkanBackend,
            config: ParticleEmitterConfig,
            slots: Int,
            origin: Vec3 = Vec3.ZERO,
            color: Vec4 = Vec4(1f, 0.8f, 0.5f, 0.85f),
            sizeScale: Float = 1f,
            fadeSeconds: Float = 0.35f,
        ): Pair<ParticleBillboardRenderer?, String?> =
            try {
                create(backend, config, slots, origin, color, sizeScale, fadeSeconds) to null
            } catch (failure: VulkanCallException) {
                null to
                    "particles unavailable: ${failure.operation} " +
                    "result=${failure.result} (${VulkanMapping.resultName(failure.result)}) " +
                    "on '${backend.deviceInfo.name}'"
            }

        @Suppress("LongParameterList", "LongMethod")
        public fun create(
            backend: VulkanBackend,
            config: ParticleEmitterConfig,
            slots: Int,
            origin: Vec3 = Vec3.ZERO,
            color: Vec4 = Vec4(1f, 0.8f, 0.5f, 0.85f),
            sizeScale: Float = 1f,
            fadeSeconds: Float = 0.35f,
        ): ParticleBillboardRenderer {
            require(slots > 0) { "slots must be positive" }
            val apiVersion = backend.features.apiVersion
            val created = mutableListOf<AutoCloseable>()
            val buffers = mutableListOf<VulkanBuffer>()

            fun <T : AutoCloseable> track(resource: T): T {
                created += resource
                return resource
            }

            fun counterBuffer(label: String): VulkanBuffer {
                val buffer =
                    backend.createBuffer(
                        16L,
                        setOf(BufferUsage.STORAGE),
                        MemoryKind.HOST_COHERENT,
                        label,
                    )
                buffers += buffer
                return buffer
            }
            try {
                val system = track(VulkanParticleSystem.create(backend, config))
                // Start empty; emission fills the pool over the first
                // lifetime instead of bursting a full pool at frame 0.
                system.upload(Array(config.capacity) { Particle() })
                val emissionPass =
                    track(
                        VulkanComputePass.create(
                            backend,
                            "particle-emission",
                            ParticleEmissionShader.emit(apiVersion),
                            ParticleEmissionShader.bindings(),
                            pushConstantBytes = ParticleEmissionShader.PUSH_CONSTANT_BYTES,
                            slots = slots,
                        ),
                    )
                val compactionPass =
                    track(
                        VulkanComputePass.create(
                            backend,
                            "particle-compaction",
                            ParticleCompactionShader.compact(apiVersion),
                            ParticleCompactionShader.bindings(),
                            pushConstantBytes = ParticleCompactionShader.PUSH_CONSTANT_BYTES,
                            slots = slots,
                        ),
                    )
                val emissionCounters = List(slots) { counterBuffer("particle-emission-counter-$it") }
                val compactionCounters = List(slots) { counterBuffer("particle-compaction-counter-$it") }
                val indicesBuffer =
                    backend
                        .createBuffer(
                            config.capacity.toLong() * 4L,
                            setOf(BufferUsage.STORAGE),
                            MemoryKind.HOST_COHERENT,
                            "particle-alive-indices",
                        ).also { buffers += it }
                val vertexShader =
                    track(
                        VulkanShaderModule.create(
                            backend,
                            ShaderStage.VERTEX,
                            ParticleBillboardShaders.vertex(apiVersion),
                            label = "particle-billboard-vertex",
                        ),
                    )
                val fragmentShader =
                    track(
                        VulkanShaderModule.create(
                            backend,
                            ShaderStage.FRAGMENT,
                            ParticleBillboardShaders.fragment(apiVersion),
                            label = "particle-billboard-fragment",
                        ),
                    )
                val desc = ParticleBillboardShaders.descriptorLayout()
                val setLayout = track(VulkanDescriptorSetLayout.create(backend, desc))
                val pipelineLayout =
                    track(
                        VulkanPipelineLayout.create(
                            backend,
                            listOf(setLayout),
                            listOf(
                                PushConstantRangeDesc(
                                    stages = setOf(ShaderStage.VERTEX),
                                    offset = 0,
                                    size = ParticleBillboardShaders.PUSH_CONSTANT_BYTES,
                                ),
                            ),
                        ),
                    )
                val pool =
                    track(
                        VulkanDescriptorPool.create(backend, listOf(desc), setsPerLayout = 1),
                    )
                val descriptorSet = pool.allocate(setLayout)
                pool.writeBuffer(
                    descriptorSet,
                    ParticleBillboardShaders.PARTICLES_BINDING,
                    DescriptorKind.STORAGE_BUFFER,
                    system.particleBuffer.handle,
                    0,
                    VK10.VK_WHOLE_SIZE,
                )
                pool.writeBuffer(
                    descriptorSet,
                    ParticleBillboardShaders.INDICES_BINDING,
                    DescriptorKind.STORAGE_BUFFER,
                    indicesBuffer.handle,
                    0,
                    VK10.VK_WHOLE_SIZE,
                )
                return ParticleBillboardRenderer(
                    backend = backend,
                    config = config,
                    slots = slots,
                    origin = origin,
                    color = color,
                    sizeScale = sizeScale,
                    fadeSeconds = fadeSeconds,
                    system = system,
                    emissionPass = emissionPass,
                    compactionPass = compactionPass,
                    emissionCounters = emissionCounters,
                    compactionCounters = compactionCounters,
                    indicesBuffer = indicesBuffer,
                    vertexShader = vertexShader,
                    fragmentShader = fragmentShader,
                    setLayout = setLayout,
                    pipelineLayout = pipelineLayout,
                    pool = pool,
                    descriptorSet = descriptorSet,
                )
            } catch (failure: Throwable) {
                buffers.forEach { runCatching { backend.destroyBuffer(it) } }
                created.asReversed().forEach { runCatching { it.close() } }
                throw failure
            }
        }
    }
}
