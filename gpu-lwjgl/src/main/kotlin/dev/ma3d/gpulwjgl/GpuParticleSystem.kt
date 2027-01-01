package dev.ma3d.gpulwjgl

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
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max

/*
 * Persistent GPU particle system: particles live in a device buffer
 * across frames, a compute dispatch integrates them and atomically
 * counts the alive ones into an indirect-draw argument buffer, so the
 * render pass draws exactly the alive count with no CPU readback.
 *
 * Emission is CPU-seeded into a staging ring (deterministic RNG from
 * ParticleSimulation) and uploaded into dead slots the CPU tracks from
 * the last readback-free estimate; integration and counting are GPU.
 * The counter shader is flattened SSBOs like the integrate shader —
 * no nested Block structs anywhere near lavapipe.
 */

/** Indirect draw arguments layout (VkDrawIndirectCommand). */
public object IndirectDrawLayout {
    public const val BYTES: Int = 16
    public const val OFFSET_VERTEX_COUNT: Int = 0
    public const val OFFSET_INSTANCE_COUNT: Int = 4
    public const val OFFSET_FIRST_VERTEX: Int = 8
    public const val OFFSET_FIRST_INSTANCE: Int = 12

    public fun pack(
        vertexCount: Int,
        instanceCount: Int,
    ): ByteArray {
        val buffer = ByteBuffer.allocate(BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(vertexCount)
        buffer.putInt(instanceCount)
        buffer.putInt(0)
        buffer.putInt(0)
        return buffer.array()
    }

    /** CPU-side alive count, the oracle for the GPU counter. */
    public fun countAliveCpu(particles: Array<Particle>): Int = particles.count { it.life > 0f }

    /** Expected indirect args after a step, for verification. */
    public fun expectedArgs(aliveCount: Int): ByteArray = pack(VulkanParticleSystem.VERTICES_PER_PARTICLE, max(aliveCount, 0))

    public fun instanceCount(bytes: ByteArray): Int {
        require(bytes.size >= BYTES) { "indirect args ${bytes.size} bytes, expected $BYTES" }
        return ByteBuffer
            .wrap(bytes)
            .order(ByteOrder.LITTLE_ENDIAN)
            .getInt(OFFSET_INSTANCE_COUNT)
    }
}

/**
 * Compute shader: counts alive particles (life > 0) with an atomic add
 * into counter[0], and writes the indirect instance count. Bindings:
 * 0 = particle vec4 data[], 1 = uint counter/indirect[].
 * Push constants: particle count (uint) + vertices per particle.
 */
public object ParticleCountShader {
    public const val PARTICLE_BINDING: Int = 0
    public const val COUNTER_BINDING: Int = 1
    public const val PUSH_CONSTANT_BYTES: Int = 8

    /** OpAtomicIAdd. */
    public const val OP_ATOMIC_I_ADD: Int = 234

    public fun pushConstants(
        particleCount: Int,
        verticesPerParticle: Int = 6,
    ): ByteArray {
        val buffer =
            ByteBuffer.allocate(PUSH_CONSTANT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(particleCount)
        buffer.putInt(verticesPerParticle)
        return buffer.array()
    }

    @Suppress("LongMethod")
    public fun countAlive(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val module = SpirvAssembler(VulkanShaderLayout.spirvVersionWord(apiVersion))
        module.capability(SpirvEnum.CAPABILITY_SHADER)
        val floatType = module.typeFloat()
        val uintType = module.typeInt(signed = false)
        val vec4Type = module.typeVector(floatType, 4)

        val particleArray = module.typeRuntimeArray(vec4Type)
        module.decorate(particleArray, SpirvDecoration.ARRAY_STRIDE, 16)
        val particleStruct = module.typeStruct(listOf(particleArray))
        module.decorate(particleStruct, SpirvEnum.DECORATION_BLOCK)
        module.memberDecorate(particleStruct, 0, SpirvEnum.DECORATION_OFFSET, 0)
        val particleVariable =
            module.globalVariable(SpirvEnum.STORAGE_BUFFER, particleStruct, "particles")
        module.decorate(particleVariable, SpirvEnum.DECORATION_DESCRIPTOR_SET, 0)
        module.decorate(particleVariable, SpirvEnum.DECORATION_BINDING, PARTICLE_BINDING)

        val counterArray = module.typeRuntimeArray(uintType)
        module.decorate(counterArray, SpirvDecoration.ARRAY_STRIDE, 4)
        val counterStruct = module.typeStruct(listOf(counterArray))
        module.decorate(counterStruct, SpirvEnum.DECORATION_BLOCK)
        module.memberDecorate(counterStruct, 0, SpirvEnum.DECORATION_OFFSET, 0)
        val counterVariable =
            module.globalVariable(SpirvEnum.STORAGE_BUFFER, counterStruct, "counter")
        module.decorate(counterVariable, SpirvEnum.DECORATION_DESCRIPTOR_SET, 0)
        module.decorate(counterVariable, SpirvEnum.DECORATION_BINDING, COUNTER_BINDING)

        val pushStruct = module.typeStruct(listOf(uintType, uintType))
        module.decorate(pushStruct, SpirvEnum.DECORATION_BLOCK)
        module.memberDecorate(pushStruct, 0, SpirvEnum.DECORATION_OFFSET, 0)
        module.memberDecorate(pushStruct, 1, SpirvEnum.DECORATION_OFFSET, 4)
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
            listOf(particleVariable, counterVariable, pushVariable, globalId),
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
        val pushPtr = module.typePointer(SpirvEnum.STORAGE_PUSH_CONSTANT, uintType)
        val countPtr =
            function.accessChain(pushPtr, pushVariable, listOf(module.constantInt(0)))
        val count = function.load(uintType, countPtr)
        val inRange =
            function.binary(SpirvOp.U_LESS_THAN, module.typeBool(), index, count)
        val bodyLabel = function.newLabel()
        val mergeLabel = function.newLabel()
        function.selectionMerge(mergeLabel)
        function.branchConditional(inRange, bodyLabel, mergeLabel)
        function.emitLabel(bodyLabel)
        // life = data[2*index].w
        val vec4Ptr = module.typePointer(SpirvEnum.STORAGE_BUFFER, vec4Type)
        val baseIndex =
            function.binary(SpirvOp.I_MUL, uintType, index, module.constantUint(2))
        val positionPtr =
            function.accessChain(
                vec4Ptr,
                particleVariable,
                listOf(module.constantInt(0), baseIndex),
            )
        val positionLife = function.load(vec4Type, positionPtr)
        val life = function.extract(floatType, positionLife, 3)
        val alive =
            function.binary(
                SpirvOp.F_ORD_GREATER_THAN,
                module.typeBool(),
                life,
                module.constantFloat(0f),
            )
        val countLabel = function.newLabel()
        val doneLabel = function.newLabel()
        function.selectionMerge(doneLabel)
        function.branchConditional(alive, countLabel, doneLabel)
        function.emitLabel(countLabel)
        // atomicAdd(counter[1], 1): word 1 is instanceCount in the
        // indirect args; word 0 (vertexCount) is preset by the CPU.
        val uintPtr = module.typePointer(SpirvEnum.STORAGE_BUFFER, uintType)
        val counterPtr =
            function.accessChain(
                uintPtr,
                counterVariable,
                listOf(module.constantInt(0), module.constantUint(1)),
            )
        // OpAtomicIAdd resultType result pointer scope semantics value;
        // scope 1 = Device, semantics 0 = None (relaxed is fine for a
        // count consumed after a barrier).
        function.result(
            OP_ATOMIC_I_ADD,
            uintType,
            counterPtr,
            module.constantUint(1),
            module.constantUint(0),
            module.constantUint(1),
        )
        function.branch(doneLabel)
        function.emitLabel(doneLabel)
        function.branch(mergeLabel)
        function.emitLabel(mergeLabel)
        function.returnVoid()
        function.finish()
        return module.build()
    }

    public fun descriptorLayout(): DescriptorSetLayout =
        DescriptorSetLayout(
            listOf(
                DescriptorBinding(
                    binding = PARTICLE_BINDING,
                    kind = DescriptorKind.STORAGE_BUFFER,
                    stages = setOf(ShaderStage.COMPUTE),
                ),
                DescriptorBinding(
                    binding = COUNTER_BINDING,
                    kind = DescriptorKind.STORAGE_BUFFER,
                    stages = setOf(ShaderStage.COMPUTE),
                ),
            ),
        )
}

/**
 * Persistent particle buffers + pipelines. One [step] records:
 * reset indirect args (transfer write), integrate dispatch, barrier,
 * count dispatch, barrier to indirect-draw read. The caller records
 * the actual indirect draw with [indirectBufferHandle].
 */
@Suppress("LongParameterList") // private constructor: bundle of owned Vulkan resources
public class VulkanParticleSystem private constructor(
    private val backend: VulkanBackend,
    public val config: ParticleEmitterConfig,
    /** Particle SSBO (posLife + velSize per particle); read by billboards. */
    public val particleBuffer: VulkanBuffer,
    /** Indirect draw args; instanceCount is the alive count after a step. */
    public val indirectBuffer: VulkanBuffer,
    private val integrateShader: VulkanShaderModule,
    private val countShader: VulkanShaderModule,
    private val setLayouts: List<VulkanDescriptorSetLayout>,
    private val layouts: List<VulkanPipelineLayout>,
    private val pool: VulkanDescriptorPool,
    private val integratePipeline: VulkanComputePipeline,
    private val countPipeline: VulkanComputePipeline,
    private val integrateSet: Long,
    private val countSet: Long,
) : AutoCloseable {
    private var closed: Boolean = false

    public var stepsRecorded: Long = 0
        private set

    public val particleBufferHandle: Long
        get() = particleBuffer.handle

    public val indirectBufferHandle: Long
        get() = indirectBuffer.handle

    /** Uploads a full particle state (initial seed / respawn sync). */
    public fun upload(particles: Array<Particle>) {
        check(!closed) { "particle system closed" }
        require(particles.size == config.capacity) {
            "expected ${config.capacity} particles, got ${particles.size}"
        }
        backend.writeBuffer(particleBuffer, 0, ParticleBufferLayout.pack(particles))
    }

    /** Reads back the full particle state (tests, editor inspect). */
    public fun readback(): Array<Particle> {
        check(!closed) { "particle system closed" }
        val bytes =
            backend.readBuffer(
                particleBuffer,
                0,
                ParticleBufferLayout.bufferBytes(config.capacity).toInt(),
            )
        return ParticleBufferLayout.unpack(bytes, config.capacity)
    }

    /** Reads the indirect instance count from the last completed step. */
    public fun readAliveCount(): Int {
        check(!closed) { "particle system closed" }
        return IndirectDrawLayout.instanceCount(
            backend.readBuffer(indirectBuffer, 0, IndirectDrawLayout.BYTES),
        )
    }

    /**
     * Records one simulation step into [commandBuffer]. The indirect
     * args reset uses vkCmdFillBuffer for vertexCount and zeroes the
     * instance count the counter shader then atomically increments.
     */
    public fun recordStep(
        commandBuffer: VkCommandBuffer,
        dt: Float,
    ) {
        check(!closed) { "particle system closed" }
        require(dt >= 0f) { "dt must be >= 0" }
        // Reset indirect args: [vertexCount=6, instanceCount=0, 0, 0]
        // as two 8-byte fills (vkCmdFillBuffer writes 32-bit patterns).
        VK10.vkCmdFillBuffer(
            commandBuffer,
            indirectBuffer.handle,
            0,
            4,
            VERTICES_PER_PARTICLE,
        )
        VK10.vkCmdFillBuffer(commandBuffer, indirectBuffer.handle, 4, 12, 0)
        recordBufferBarrier(
            commandBuffer,
            indirectBuffer.handle,
            IndirectDrawLayout.BYTES.toLong(),
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
        )
        // Integrate.
        integratePipeline.bind(commandBuffer)
        integratePipeline.bindDescriptorSet(commandBuffer, integrateSet)
        val push =
            ParticleComputeShader.pushConstants(
                dt,
                config.drag,
                config.gravity,
                config.capacity,
            )
        pushConstants(commandBuffer, layouts[0].handle, push)
        VK10.vkCmdDispatch(
            commandBuffer,
            ParticleBufferLayout.dispatchGroups(config.capacity),
            1,
            1,
        )
        recordBufferBarrier(
            commandBuffer,
            particleBuffer.handle,
            ParticleBufferLayout.bufferBytes(config.capacity),
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT,
        )
        // Count alive into indirect instanceCount.
        countPipeline.bind(commandBuffer)
        countPipeline.bindDescriptorSet(commandBuffer, countSet)
        pushConstants(
            commandBuffer,
            layouts[1].handle,
            ParticleCountShader.pushConstants(config.capacity, VERTICES_PER_PARTICLE),
        )
        VK10.vkCmdDispatch(
            commandBuffer,
            ParticleBufferLayout.dispatchGroups(config.capacity),
            1,
            1,
        )
        recordBufferBarrier(
            commandBuffer,
            indirectBuffer.handle,
            IndirectDrawLayout.BYTES.toLong(),
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT,
            VK10.VK_ACCESS_INDIRECT_COMMAND_READ_BIT,
        )
        stepsRecorded++
    }

    /** Convenience: record + submit + wait (tests, one-shot captures). */
    public fun stepAndWait(dt: Float) {
        backend.submitAndWait { commandBuffer -> recordStep(commandBuffer, dt) }
    }

    private fun pushConstants(
        commandBuffer: VkCommandBuffer,
        layoutHandle: Long,
        bytes: ByteArray,
    ) {
        MemoryStack.stackPush().use { stack ->
            val buffer = stack.malloc(bytes.size)
            buffer.put(bytes)
            buffer.flip()
            VK10.vkCmdPushConstants(
                commandBuffer,
                layoutHandle,
                VK10.VK_SHADER_STAGE_COMPUTE_BIT,
                0,
                buffer,
            )
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { backend.waitIdle() }
        integratePipeline.close()
        countPipeline.close()
        pool.close()
        layouts.forEach { it.close() }
        setLayouts.forEach { it.close() }
        integrateShader.close()
        countShader.close()
        backend.destroyBuffer(particleBuffer)
        backend.destroyBuffer(indirectBuffer)
    }

    public companion object {
        public const val VERTICES_PER_PARTICLE: Int = 6

        internal fun recordBufferBarrier(
            commandBuffer: VkCommandBuffer,
            buffer: Long,
            sizeBytes: Long,
            srcStage: Int,
            dstStage: Int,
            srcAccess: Int,
            dstAccess: Int,
        ) {
            MemoryStack.stackPush().use { stack ->
                val barrier =
                    org.lwjgl.vulkan.VkBufferMemoryBarrier
                        .calloc(1, stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER)
                        .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                        .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                        .buffer(buffer)
                        .offset(0)
                        .size(sizeBytes)
                        .srcAccessMask(srcAccess)
                        .dstAccessMask(dstAccess)
                VK10.vkCmdPipelineBarrier(
                    commandBuffer,
                    srcStage,
                    dstStage,
                    0,
                    null,
                    barrier,
                    null,
                )
            }
        }

        @Suppress("LongMethod")
        public fun create(
            backend: VulkanBackend,
            config: ParticleEmitterConfig,
        ): VulkanParticleSystem {
            val particleBuffer =
                backend.createBuffer(
                    ParticleBufferLayout.bufferBytes(config.capacity),
                    setOf(
                        BufferUsage.STORAGE,
                        BufferUsage.TRANSFER_SRC,
                        BufferUsage.TRANSFER_DST,
                        BufferUsage.VERTEX,
                    ),
                    MemoryKind.HOST_COHERENT,
                    "particle-system",
                )
            val indirectBuffer =
                backend.createBuffer(
                    IndirectDrawLayout.BYTES.toLong(),
                    setOf(
                        BufferUsage.STORAGE,
                        BufferUsage.TRANSFER_SRC,
                        BufferUsage.TRANSFER_DST,
                        BufferUsage.INDIRECT,
                    ),
                    MemoryKind.HOST_COHERENT,
                    "particle-indirect",
                )
            // Defined initial state: every particle dead (life = 0),
            // indirect args zero. Device memory is uninitialized;
            // emission claims slots with life <= 0 and compaction /
            // count-alive treat life > 0 as alive, so heap garbage
            // would spawn immortal particles at garbage positions
            // and inflate the indirect instance count.
            backend.writeBuffer(
                particleBuffer,
                0,
                ByteArray(ParticleBufferLayout.bufferBytes(config.capacity).toInt()),
            )
            backend.writeBuffer(indirectBuffer, 0, ByteArray(IndirectDrawLayout.BYTES))
            var integrateShader: VulkanShaderModule? = null
            var countShader: VulkanShaderModule? = null
            val setLayouts = mutableListOf<VulkanDescriptorSetLayout>()
            val layouts = mutableListOf<VulkanPipelineLayout>()
            var pool: VulkanDescriptorPool? = null
            var integratePipeline: VulkanComputePipeline? = null
            var countPipeline: VulkanComputePipeline? = null
            try {
                val apiVersion = backend.features.apiVersion
                integrateShader =
                    VulkanShaderModule.create(
                        backend,
                        ShaderStage.COMPUTE,
                        ParticleComputeShader.integrate(apiVersion),
                        label = "particle-integrate",
                    )
                countShader =
                    VulkanShaderModule.create(
                        backend,
                        ShaderStage.COMPUTE,
                        ParticleCountShader.countAlive(apiVersion),
                        label = "particle-count",
                    )
                val integrateDesc = VulkanParticleCompute.descriptorLayout()
                val countDesc = ParticleCountShader.descriptorLayout()
                val integrateSetLayout =
                    VulkanDescriptorSetLayout.create(backend, integrateDesc)
                val countSetLayout = VulkanDescriptorSetLayout.create(backend, countDesc)
                setLayouts += integrateSetLayout
                setLayouts += countSetLayout
                val integrateLayout =
                    VulkanPipelineLayout.create(
                        backend,
                        listOf(integrateSetLayout),
                        listOf(
                            PushConstantRangeDesc(
                                stages = setOf(ShaderStage.COMPUTE),
                                offset = 0,
                                size = ParticleComputeShader.PUSH_CONSTANT_BYTES,
                            ),
                        ),
                    )
                val countLayout =
                    VulkanPipelineLayout.create(
                        backend,
                        listOf(countSetLayout),
                        listOf(
                            PushConstantRangeDesc(
                                stages = setOf(ShaderStage.COMPUTE),
                                offset = 0,
                                size = ParticleCountShader.PUSH_CONSTANT_BYTES,
                            ),
                        ),
                    )
                layouts += integrateLayout
                layouts += countLayout
                pool =
                    VulkanDescriptorPool.create(
                        backend,
                        listOf(integrateDesc, countDesc),
                        setsPerLayout = 1,
                    )
                integratePipeline =
                    VulkanComputePipeline.create(backend, integrateShader, integrateLayout)
                countPipeline =
                    VulkanComputePipeline.create(backend, countShader, countLayout)
                val integrateSet = pool.allocate(integrateSetLayout)
                pool.writeBuffer(
                    integrateSet,
                    ParticleComputeShader.BUFFER_BINDING,
                    DescriptorKind.STORAGE_BUFFER,
                    particleBuffer.handle,
                )
                val countSet = pool.allocate(countSetLayout)
                pool.writeBuffer(
                    countSet,
                    ParticleCountShader.PARTICLE_BINDING,
                    DescriptorKind.STORAGE_BUFFER,
                    particleBuffer.handle,
                )
                pool.writeBuffer(
                    countSet,
                    ParticleCountShader.COUNTER_BINDING,
                    DescriptorKind.STORAGE_BUFFER,
                    indirectBuffer.handle,
                )
                return VulkanParticleSystem(
                    backend = backend,
                    config = config,
                    particleBuffer = particleBuffer,
                    indirectBuffer = indirectBuffer,
                    integrateShader = integrateShader,
                    countShader = countShader,
                    setLayouts = setLayouts,
                    layouts = layouts,
                    pool = pool,
                    integratePipeline = integratePipeline,
                    countPipeline = countPipeline,
                    integrateSet = integrateSet,
                    countSet = countSet,
                )
            } catch (failure: Throwable) {
                integratePipeline?.close()
                countPipeline?.close()
                pool?.close()
                layouts.forEach { runCatching { it.close() } }
                setLayouts.forEach { runCatching { it.close() } }
                integrateShader?.close()
                countShader?.close()
                runCatching { backend.destroyBuffer(particleBuffer) }
                runCatching { backend.destroyBuffer(indirectBuffer) }
                throw failure
            }
        }
    }
}
