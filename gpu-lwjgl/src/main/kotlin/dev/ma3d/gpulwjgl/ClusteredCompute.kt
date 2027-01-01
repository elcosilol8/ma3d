package dev.ma3d.gpulwjgl

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec3
import dev.ma3d.renderpbr.BufferUsage
import dev.ma3d.renderpbr.DescriptorKind
import dev.ma3d.renderpbr.MemoryKind
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ln
import kotlin.math.tan

/*
 * Clustered light assignment on the GPU (wave 7).
 *
 * Until now the CPU assigned punctual lights to froxel clusters every
 * frame (ClusteredLighting.assign) and uploaded the index SSBO. The
 * buffer layout was already the one a compute pass would write; this
 * file is that pass. One invocation per cluster loops over every
 * light, transforms its world position into view space with the push
 * -constant view matrix, and applies exactly the CPU test: sphere vs
 * the cluster's view-space AABB (far-plane corners, conservative).
 * Lights are visited in ascending index order and appended until the
 * per-cluster cap, so the resulting index lists are byte-identical
 * to the CPU assignment for the same inputs — the equivalence the
 * native test verifies by readback, and assignShaderMirror verifies
 * on CPU against ClusteredLighting.assign.
 *
 * Overflow (lights dropped because a cluster was full) is counted
 * per cluster into a third SSBO instead of being silently lost, so
 * the editor can surface "cluster saturated" exactly like the CPU
 * path's ClusterAssignment.overflowPerCluster.
 *
 * The light records stay in world space (the fragment shader shades
 * in world space); only the assignment transforms to view space.
 */

/** Bindings and push layout of the assignment compute shader. */
public object ClusteredComputeShader {
    public const val LIGHTS_BINDING: Int = 0
    public const val INDICES_BINDING: Int = 1
    public const val OVERFLOW_BINDING: Int = 2
    public const val LOCAL_SIZE: Int = 64

    /** mat4 view + vec4 grid + vec4 depth + vec4 counts. */
    public const val PUSH_CONSTANT_BYTES: Int = 112

    public fun bindings(): List<Pair<Int, DescriptorKind>> =
        listOf(
            LIGHTS_BINDING to DescriptorKind.STORAGE_BUFFER,
            INDICES_BINDING to DescriptorKind.STORAGE_BUFFER,
            OVERFLOW_BINDING to DescriptorKind.STORAGE_BUFFER,
        )

    /** Workgroups for [clusterCount] clusters (one invocation each). */
    public fun dispatchGroups(clusterCount: Int): Int = ComputeDispatch.groups1d(clusterCount, LOCAL_SIZE)

    /**
     * Push constants: view matrix (column-major), grid
     * (tilesX, tilesY, slices, maxPerCluster), depth (near, far,
     * tanHalfFovY, aspect), counts (lightCount, clusterCount,
     * ln(far/near), 0).
     */
    public fun packPushConstants(
        config: ClusterGridConfig,
        fovYRadians: Float,
        aspect: Float,
        viewMatrix: Mat4,
        lightCount: Int,
    ): ByteArray {
        require(aspect > 0f) { "aspect must be positive" }
        require(lightCount >= 0) { "lightCount must be >= 0" }
        val buffer = ByteBuffer.allocate(PUSH_CONSTANT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        for (value in VertexPacking.matrixColumnMajor(viewMatrix)) buffer.putFloat(value)
        buffer.putFloat(config.tilesX.toFloat())
        buffer.putFloat(config.tilesY.toFloat())
        buffer.putFloat(config.depthSlices.toFloat())
        buffer.putFloat(config.maxLightsPerCluster.toFloat())
        buffer.putFloat(config.near)
        buffer.putFloat(config.far)
        buffer.putFloat(tan(fovYRadians * 0.5f))
        buffer.putFloat(aspect)
        buffer.putFloat(lightCount.toFloat())
        buffer.putFloat(config.clusterCount.toFloat())
        buffer.putFloat(ln(config.far / config.near))
        buffer.putFloat(0f)
        return buffer.array()
    }

    /**
     * The assignment module. Mirrors ClusterGrid.clusterAabb +
     * ViewAabb.intersectsSphere + ClusteredLighting.assign exactly:
     * same exponential slice depths, same far-corner AABB, same
     * ascending light order, same cap.
     */
    @Suppress("LongMethod")
    public fun assignment(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val builder = ComputeShaderBuilder(apiVersion, localSizeX = LOCAL_SIZE)
        val lights =
            builder.bufferStructVec4(LIGHTS_BINDING, "clusterLights", fieldCount = 4, ComputeAccess.READ_ONLY)
        val indices = builder.bufferUint(INDICES_BINDING, "clusterIndices", ComputeAccess.WRITE_ONLY)
        val overflow = builder.bufferUint(OVERFLOW_BINDING, "clusterOverflow", ComputeAccess.WRITE_ONLY)
        builder.pushConstants(vec4Count = 3, withMatrix = true)
        val countVar = builder.localVar(builder.uintType)
        val overflowVar = builder.localVar(builder.uintType)
        val lightIndexVar = builder.localVar(builder.uintType)
        val slotVar = builder.localVar(builder.uintType)
        builder.beginBody()
        val cluster = builder.globalIdComponent(0)
        val grid = builder.pushVec4(0)
        val depthParams = builder.pushVec4(1)
        val counts = builder.pushVec4(2)
        val tilesX = builder.floatToUint(builder.extract(grid, 0))
        val tilesY = builder.floatToUint(builder.extract(grid, 1))
        val slices = builder.floatToUint(builder.extract(grid, 2))
        val maxPerCluster = builder.floatToUint(builder.extract(grid, 3))
        val near = builder.extract(depthParams, 0)
        val far = builder.extract(depthParams, 1)
        val tanHalfFovY = builder.extract(depthParams, 2)
        val aspect = builder.extract(depthParams, 3)
        val lightCount = builder.floatToUint(builder.extract(counts, 0))
        val clusterCount = builder.floatToUint(builder.extract(counts, 1))
        builder.ifThen(builder.uLess(cluster, clusterCount)) {
            // Decode tile/slice from the flat cluster index:
            // cluster = (slice * tilesY + tileY) * tilesX + tileX.
            val tileX = builder.uMod(cluster, tilesX)
            val rest = builder.uDiv(cluster, tilesX)
            val tileY = builder.uMod(rest, tilesY)
            val slice = builder.uDiv(rest, tilesY)
            // Exponential slice bounds: near * (far/near)^(s/slices).
            val ratio = builder.fDiv(far, near)
            val slicesFloat = builder.uintToFloat(slices)
            val depthNear =
                builder.fMul(
                    near,
                    builder.pow(ratio, builder.fDiv(builder.uintToFloat(slice), slicesFloat)),
                )
            val depthFar =
                builder.fMul(
                    near,
                    builder.pow(
                        ratio,
                        builder.fDiv(
                            builder.uintToFloat(builder.uAdd(slice, builder.constUint(1))),
                            slicesFloat,
                        ),
                    ),
                )
            val tanHalfFovX = builder.fMul(tanHalfFovY, aspect)
            val tilesXFloat = builder.uintToFloat(tilesX)
            val tilesYFloat = builder.uintToFloat(tilesY)
            val ndcX0 =
                builder.fSub(
                    builder.fMul(builder.fDiv(builder.uintToFloat(tileX), tilesXFloat), builder.constFloat(2f)),
                    builder.constFloat(1f),
                )
            val ndcX1 =
                builder.fSub(
                    builder.fMul(
                        builder.fDiv(
                            builder.uintToFloat(builder.uAdd(tileX, builder.constUint(1))),
                            tilesXFloat,
                        ),
                        builder.constFloat(2f),
                    ),
                    builder.constFloat(1f),
                )
            val ndcY1 =
                builder.fSub(
                    builder.constFloat(1f),
                    builder.fMul(builder.fDiv(builder.uintToFloat(tileY), tilesYFloat), builder.constFloat(2f)),
                )
            val ndcY0 =
                builder.fSub(
                    builder.constFloat(1f),
                    builder.fMul(
                        builder.fDiv(
                            builder.uintToFloat(builder.uAdd(tileY, builder.constUint(1))),
                            tilesYFloat,
                        ),
                        builder.constFloat(2f),
                    ),
                )

            // AABB from the four (ndc, depth) corner combinations,
            // exactly ClusterGrid.clusterAabb's union of corners.
            fun cornerX(
                ndcX: Int,
                depth: Int,
            ): Int = builder.fMul(builder.fMul(ndcX, tanHalfFovX), depth)

            fun cornerY(
                ndcY: Int,
                depth: Int,
            ): Int = builder.fMul(builder.fMul(ndcY, tanHalfFovY), depth)
            val minX =
                builder.fMin(
                    builder.fMin(cornerX(ndcX0, depthNear), cornerX(ndcX0, depthFar)),
                    builder.fMin(cornerX(ndcX1, depthNear), cornerX(ndcX1, depthFar)),
                )
            val maxX =
                builder.fMax(
                    builder.fMax(cornerX(ndcX0, depthNear), cornerX(ndcX0, depthFar)),
                    builder.fMax(cornerX(ndcX1, depthNear), cornerX(ndcX1, depthFar)),
                )
            val minY =
                builder.fMin(
                    builder.fMin(cornerY(ndcY0, depthNear), cornerY(ndcY0, depthFar)),
                    builder.fMin(cornerY(ndcY1, depthNear), cornerY(ndcY1, depthFar)),
                )
            val maxY =
                builder.fMax(
                    builder.fMax(cornerY(ndcY0, depthNear), cornerY(ndcY0, depthFar)),
                    builder.fMax(cornerY(ndcY1, depthNear), cornerY(ndcY1, depthFar)),
                )
            val minZ = builder.fNeg(depthFar)
            val maxZ = builder.fNeg(depthNear)
            val viewMatrix = builder.pushMatrix()
            val stride = builder.uAdd(maxPerCluster, builder.constUint(1))
            val base = builder.uMul(cluster, stride)
            builder.fn.store(countVar, builder.constUint(0))
            builder.fn.store(overflowVar, builder.constUint(0))
            builder.forLoopUint(lightIndexVar, builder.constUint(0), lightCount) { lightIndex ->
                val positionRadius = builder.loadField(lights, lightIndex, 0)
                val worldPos =
                    builder.vec4Of(
                        builder.extract(positionRadius, 0),
                        builder.extract(positionRadius, 1),
                        builder.extract(positionRadius, 2),
                        builder.constFloat(1f),
                    )
                val viewPos =
                    builder.fn.matrixTimesVector(builder.vec4Type, viewMatrix, worldPos)
                val centerX = builder.extract(viewPos, 0)
                val centerY = builder.extract(viewPos, 1)
                val centerZ = builder.extract(viewPos, 2)
                val radius = builder.extract(positionRadius, 3)
                val closestX = builder.fClamp(centerX, minX, maxX)
                val closestY = builder.fClamp(centerY, minY, maxY)
                val closestZ = builder.fClamp(centerZ, minZ, maxZ)
                val dx = builder.fSub(centerX, closestX)
                val dy = builder.fSub(centerY, closestY)
                val dz = builder.fSub(centerZ, closestZ)
                val distanceSquared =
                    builder.fAdd(
                        builder.fAdd(builder.fMul(dx, dx), builder.fMul(dy, dy)),
                        builder.fMul(dz, dz),
                    )
                val intersects =
                    builder.fLessEq(distanceSquared, builder.fMul(radius, radius))
                builder.ifThen(intersects) {
                    val count = builder.fn.load(builder.uintType, countVar)
                    builder.ifElse(builder.uLess(count, maxPerCluster), {
                        val slot =
                            builder.uAdd(builder.uAdd(base, builder.constUint(1)), count)
                        builder.storeElement(indices, slot, lightIndex)
                        builder.fn.store(countVar, builder.uAdd(count, builder.constUint(1)))
                    }, {
                        val dropped = builder.fn.load(builder.uintType, overflowVar)
                        builder.fn.store(overflowVar, builder.uAdd(dropped, builder.constUint(1)))
                    })
                }
            }
            // Zero-fill the unused slots, exactly like the CPU pack
            // (ClusteredLighting.packClusterIndices). The fragment
            // shader loads every slot's index unconditionally and
            // dereferences it into the light SSBO (inactive slots
            // contribute zero through `active`, but the load still
            // happens), so a slot this dispatch does not write must
            // read 0 — never stale or uninitialized buffer contents.
            // The index buffer is host-coherent device memory that
            // nothing zeroes before the first dispatch; leaving the
            // tail unwritten made the first presented frame read a
            // garbage light index and dereference it out of bounds
            // (SIGSEGV in llvmpipe worker threads on lavapipe, where
            // robustBufferAccess is not enabled).
            val assignedCount = builder.fn.load(builder.uintType, countVar)
            builder.forLoopUint(slotVar, assignedCount, maxPerCluster) { slot ->
                builder.storeElement(
                    indices,
                    builder.uAdd(builder.uAdd(base, builder.constUint(1)), slot),
                    builder.constUint(0),
                )
            }
            builder.storeElement(indices, base, assignedCount)
            builder.storeElement(overflow, cluster, builder.fn.load(builder.uintType, overflowVar))
        }
        return builder.finish()
    }
}

/**
 * CPU mirror of the compute shader's algorithm (per cluster, every
 * light, AABB/sphere test), as opposed to ClusteredLighting.assign's
 * per-light tile-window iteration. The two must agree exactly; the
 * test suite checks that on randomized scenes, which is what makes
 * the GPU result trustworthy before a driver ever runs it.
 */
public object ClusteredComputeReference {
    public fun assignShaderMirror(
        grid: ClusterGrid,
        lights: List<ClusterLight>,
        viewMatrix: Mat4,
    ): ClusterAssignment {
        val config = grid.config
        val aabbs = grid.allClusterAabbs()
        val viewCenters = lights.map { viewMatrix.transformPoint(it.position) }
        val perCluster = Array(config.clusterCount) { mutableListOf<Int>() }
        val overflow = IntArray(config.clusterCount)
        for (cluster in 0 until config.clusterCount) {
            val box = aabbs[cluster]
            for (lightIndex in lights.indices) {
                if (!box.intersectsSphere(viewCenters[lightIndex], lights[lightIndex].radius)) {
                    continue
                }
                if (perCluster[cluster].size < config.maxLightsPerCluster) {
                    perCluster[cluster] += lightIndex
                } else {
                    overflow[cluster]++
                }
            }
        }
        val frozen = perCluster.map { it.toIntArray() }
        return ClusterAssignment(
            config = config,
            clusterLights = frozen,
            overflowPerCluster = overflow,
            totalAssignments = frozen.sumOf { it.size },
        )
    }

    /** Structural equality of two assignments (order included). */
    public fun assignmentsEqual(
        first: ClusterAssignment,
        second: ClusterAssignment,
    ): Boolean {
        if (first.config != second.config) return false
        if (!first.overflowPerCluster.contentEquals(second.overflowPerCluster)) return false
        if (first.clusterLights.size != second.clusterLights.size) return false
        return first.clusterLights.indices.all { index ->
            first.clusterLights[index].contentEquals(second.clusterLights[index])
        }
    }

    /** First divergence between two assignments, for diagnostics. */
    public fun firstDivergence(
        first: ClusterAssignment,
        second: ClusterAssignment,
    ): String? {
        if (first.config != second.config) return "config differs: ${first.config} vs ${second.config}"
        for (cluster in first.clusterLights.indices) {
            val a = first.clusterLights[cluster]
            val b =
                second.clusterLights.getOrNull(cluster)
                    ?: return "cluster $cluster missing in second assignment"
            if (!a.contentEquals(b)) {
                return "cluster $cluster lights ${a.toList()} vs ${b.toList()}"
            }
            if (first.overflowPerCluster[cluster] != second.overflowPerCluster[cluster]) {
                return "cluster $cluster overflow ${first.overflowPerCluster[cluster]} " +
                    "vs ${second.overflowPerCluster[cluster]}"
            }
        }
        return null
    }
}

/** Which assignment path a scene renderer is actually using. */
public enum class ClusterAssignmentMode {
    /** Compute shader fills the index SSBO on device. */
    GPU_COMPUTE,

    /** CPU assignment + upload (declared fallback, never silent). */
    CPU_FALLBACK,
}

/**
 * Persistent GPU cluster assigner: one compute pass with a descriptor
 * set per frame slot, plus a per-slot overflow SSBO. The scene's
 * light/index buffers are bound once per slot; each frame records
 * one dispatch + the compute->fragment barrier the opaque pass needs.
 */
public class VulkanClusterAssigner private constructor(
    private val backend: VulkanBackend,
    public val slots: Int,
    public val clusterCount: Int,
    private val pass: VulkanComputePass,
    private val overflowBuffers: List<VulkanBuffer>,
) : AutoCloseable {
    private var closed: Boolean = false
    private val boundSlots: BooleanArray = BooleanArray(slots)

    public var dispatchesRecorded: Long = 0
        private set

    /** Binds the scene buffers for [slot]; call once after creation. */
    public fun bindSlot(
        slot: Int,
        lightsBuffer: VulkanBuffer,
        indicesBuffer: VulkanBuffer,
    ) {
        require(slot in 0 until slots) { "slot $slot out of range" }
        pass.writeBuffer(slot, ClusteredComputeShader.LIGHTS_BINDING, lightsBuffer)
        pass.writeBuffer(slot, ClusteredComputeShader.INDICES_BINDING, indicesBuffer)
        pass.writeBuffer(slot, ClusteredComputeShader.OVERFLOW_BINDING, overflowBuffers[slot])
        boundSlots[slot] = true
    }

    /**
     * Records the assignment dispatch for [slot] and the barrier that
     * makes the index SSBO visible to the fragment shader. The light
     * buffer must already hold this frame's world-space records
     * (host-written before submit; the host->compute barrier is
     * recorded here so the ordering is explicit, not assumed).
     */
    public fun record(
        commandBuffer: VkCommandBuffer,
        slot: Int,
        pushBytes: ByteArray,
        lightsBuffer: VulkanBuffer,
        indicesBuffer: VulkanBuffer,
    ) {
        check(!closed) { "cluster assigner closed" }
        require(slot in 0 until slots) { "slot $slot out of range" }
        check(boundSlots[slot]) { "slot $slot not bound; call bindSlot first" }
        ComputeSync.hostWriteToComputeRead(commandBuffer, lightsBuffer)
        pass.recordDispatch(
            commandBuffer,
            slot,
            groupsX = ClusteredComputeShader.dispatchGroups(clusterCount),
            pushBytes = pushBytes,
        )
        ComputeSync.computeWriteToFragmentRead(commandBuffer, indicesBuffer)
        dispatchesRecorded++
    }

    /** Reads the overflow counters of [slot] (after its fence). */
    public fun readOverflow(slot: Int): IntArray {
        require(slot in 0 until slots) { "slot $slot out of range" }
        val bytes = backend.readBuffer(overflowBuffers[slot], 0, clusterCount * 4)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return IntArray(clusterCount) { buffer.int }
    }

    public fun overflowBuffer(slot: Int): VulkanBuffer {
        require(slot in 0 until slots) { "slot $slot out of range" }
        return overflowBuffers[slot]
    }

    override fun close() {
        if (closed) return
        closed = true
        pass.close()
        overflowBuffers.forEach { backend.destroyBuffer(it) }
    }

    public companion object {
        /**
         * Creates the assigner, or returns null + the exact driver
         * failure (operation + VkResult) when creation is rejected —
         * the only condition under which callers fall back to CPU
         * assignment. Programming errors still throw.
         */
        public fun createOrNull(
            backend: VulkanBackend,
            slots: Int,
            clusterCount: Int,
        ): Pair<VulkanClusterAssigner?, String?> =
            try {
                create(backend, slots, clusterCount) to null
            } catch (failure: VulkanCallException) {
                null to
                    "cluster compute unavailable: ${failure.operation} " +
                    "result=${failure.result} (${VulkanMapping.resultName(failure.result)}) " +
                    "on '${backend.deviceInfo.name}'"
            }

        public fun create(
            backend: VulkanBackend,
            slots: Int,
            clusterCount: Int,
        ): VulkanClusterAssigner {
            require(slots > 0) { "slots must be positive" }
            require(clusterCount > 0) { "clusterCount must be positive" }
            val pass =
                VulkanComputePass.create(
                    backend = backend,
                    label = "cluster-assignment",
                    spirvWords = ClusteredComputeShader.assignment(backend.features.apiVersion),
                    bindings = ClusteredComputeShader.bindings(),
                    pushConstantBytes = ClusteredComputeShader.PUSH_CONSTANT_BYTES,
                    slots = slots,
                )
            val overflowBuffers = mutableListOf<VulkanBuffer>()
            try {
                repeat(slots) { slot ->
                    overflowBuffers +=
                        backend.createBuffer(
                            clusterCount.toLong() * 4L,
                            setOf(BufferUsage.STORAGE, BufferUsage.TRANSFER_SRC),
                            MemoryKind.HOST_COHERENT,
                            "cluster-overflow-$slot",
                        )
                }
            } catch (failure: Throwable) {
                overflowBuffers.forEach { runCatching { backend.destroyBuffer(it) } }
                pass.close()
                throw failure
            }
            return VulkanClusterAssigner(backend, slots, clusterCount, pass, overflowBuffers)
        }
    }
}

/** View-space light centre helper shared by tests and diagnostics. */
public fun clusterLightViewCenter(
    light: ClusterLight,
    viewMatrix: Mat4,
): Vec3 = viewMatrix.transformPoint(light.position)

/** Barrier stage constants for the cluster dispatch, named for tests. */
public object ClusteredComputeBarriers {
    public const val SRC_STAGE: Int = VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
    public const val DST_STAGE: Int = VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT
}
