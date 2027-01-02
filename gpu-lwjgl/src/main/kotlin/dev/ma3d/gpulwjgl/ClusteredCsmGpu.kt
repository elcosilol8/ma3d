package dev.ma3d.gpulwjgl

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec3
import dev.ma3d.renderpbr.CascadeCasterCulling
import dev.ma3d.renderpbr.CascadeCasterPlan
import dev.ma3d.renderpbr.CascadeUpdatePolicy
import dev.ma3d.renderpbr.CascadeUpdateReason
import dev.ma3d.renderpbr.DepthCamera
import dev.ma3d.renderpbr.DepthClusterAssigner
import dev.ma3d.renderpbr.DepthClusterAssignment
import dev.ma3d.renderpbr.DepthClusterGrid
import dev.ma3d.renderpbr.DepthClusterLight
import dev.ma3d.renderpbr.DescriptorKind
import dev.ma3d.renderpbr.ShadowCascade
import dev.ma3d.renderpbr.ShadowCaster
import dev.ma3d.renderpbr.TileDepthBounds
import java.nio.ByteBuffer
import java.nio.ByteOrder

/*
 * Clustered depth tightening + CSM device plans (wave 8).
 *
 * Connects render-pbr's DepthClusteredPost / CascadeShadowDepth CPU
 * definitions to the GPU:
 *  - a tile depth-bounds compute kernel (SPIR-V): one invocation per
 *    tile reduces the depth prepass to min/max linear depth, the
 *    input depth tightening needs;
 *  - a clustered frame plan: assignment with tightening, packed
 *    light/index/bounds buffers with exact byte sizes, dispatch
 *    groups, and measured savings vs the naive superset assignment;
 *  - a CSM frame plan: per-cascade caster lists, cache/update
 *    decisions, atlas viewports, clear-vs-load per cascade and the
 *    std140 uniform block the lit shader reads;
 *  - fallback ladders with stated reasons for both systems.
 *
 * Honest limit: dispatch + readback verification is CI lavapipe work.
 * Unit tests pin SPIR-V structure, packing round-trips and plan math;
 * no real-GPU timing claim is made anywhere in this file.
 */

/** Clustered lighting capability/fallback ladder. */
public enum class ClusteredMode {
    /** Depth-tightened clustered assignment (wave 8). */
    CLUSTERED_DEPTH,

    /** Clustered assignment without depth bounds (wave 7 superset). */
    CLUSTERED,

    /** 2D tiles only, no depth slices. */
    TILED,

    /** Forward with a fixed light cap. */
    FORWARD,
}

public data class ClusteredCapabilities(
    public val computeShaders: Boolean = true,
    public val depthPrepass: Boolean = true,
    public val storageBuffers: Boolean = true,
)

public data class ClusteredModeChoice(
    public val mode: ClusteredMode,
    public val reason: String,
)

public object ClusteredFallback {
    public fun choose(capabilities: ClusteredCapabilities): ClusteredModeChoice =
        when {
            !capabilities.storageBuffers ->
                ClusteredModeChoice(ClusteredMode.FORWARD, "no storage buffers: forward light cap")
            !capabilities.computeShaders ->
                ClusteredModeChoice(ClusteredMode.TILED, "no compute: CPU tiled assignment")
            !capabilities.depthPrepass ->
                ClusteredModeChoice(
                    ClusteredMode.CLUSTERED,
                    "no depth prepass: clustered superset assignment (wave 7 behaviour)",
                )
            else ->
                ClusteredModeChoice(ClusteredMode.CLUSTERED_DEPTH, "depth-tightened clustered assignment")
        }
}

/**
 * Tile depth-bounds kernel. Bindings: 0 depth image (r = depth01),
 * 1 bounds SSBO (vec4 per tile: minDepth, maxDepth, 0, 0; min > max
 * marks an empty/sky tile). Push: width, height, tilesX, tileSize;
 * near, far, reverseZ, 0. One invocation per tile, loops the tile.
 */
public object TileDepthBoundsShader {
    public const val DEPTH_BINDING: Int = 0
    public const val BOUNDS_BINDING: Int = 1
    public const val PUSH_CONSTANT_BYTES: Int = 32

    public fun bindings(): List<Pair<Int, DescriptorKind>> =
        listOf(
            DEPTH_BINDING to DescriptorKind.STORAGE_TEXTURE,
            BOUNDS_BINDING to DescriptorKind.STORAGE_BUFFER,
        )

    public fun packPushConstants(
        width: Int,
        height: Int,
        tilesX: Int,
        tileSize: Int,
        camera: DepthCamera,
    ): ByteArray {
        require(width > 0 && height > 0 && tilesX > 0 && tileSize > 0) { "tile bounds extent must be positive" }
        val buffer = ByteBuffer.allocate(PUSH_CONSTANT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putFloat(width.toFloat())
        buffer.putFloat(height.toFloat())
        buffer.putFloat(tilesX.toFloat())
        buffer.putFloat(tileSize.toFloat())
        buffer.putFloat(camera.near)
        buffer.putFloat(camera.far)
        buffer.putFloat(
            if (camera.convention == dev.ma3d.renderpbr.DepthConvention.REVERSE_Z) 1f else 0f,
        )
        buffer.putFloat(0f)
        return buffer.array()
    }

    @Suppress("LongMethod", "NestedBlockDepth")
    public fun reduce(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val builder = ComputeShaderBuilder(apiVersion, 8, 8)
        val depth = builder.storageImage(DEPTH_BINDING, "depthImage", access = ComputeAccess.READ_ONLY)
        val bounds = builder.bufferVec4(BOUNDS_BINDING, "tileBounds", access = ComputeAccess.WRITE_ONLY)
        builder.pushConstants(vec4Count = 2)
        val minVar = builder.localVar(builder.floatType)
        val maxVar = builder.localVar(builder.floatType)
        val loopY = builder.localVar(builder.uintType)
        val loopX = builder.localVar(builder.uintType)
        builder.beginBody()
        val tileX = builder.globalIdComponent(0)
        val tileY = builder.globalIdComponent(1)
        val extent = builder.pushVec4(0)
        val cameraParams = builder.pushVec4(1)
        val width = builder.floatToUint(builder.extract(extent, 0))
        val height = builder.floatToUint(builder.extract(extent, 1))
        val tilesX = builder.floatToUint(builder.extract(extent, 2))
        val tileSize = builder.floatToUint(builder.extract(extent, 3))
        val near = builder.extract(cameraParams, 0)
        val far = builder.extract(cameraParams, 1)
        val reverseZ = builder.extract(cameraParams, 2)
        val tilesY = builder.uDiv(builder.uAdd(height, builder.uSub(tileSize, builder.constUint(1))), tileSize)
        builder.ifThen(builder.and(builder.uLess(tileX, tilesX), builder.uLess(tileY, tilesY))) {
            builder.fn.store(minVar, builder.constFloat(1e30f))
            builder.fn.store(maxVar, builder.constFloat(-1e30f))
            val originX = builder.uMul(tileX, tileSize)
            val originY = builder.uMul(tileY, tileSize)
            builder.forLoopUint(loopY, builder.constUint(0), tileSize) { dy ->
                builder.forLoopUint(loopX, builder.constUint(0), tileSize) { dx ->
                    val pixelX = builder.uAdd(originX, dx)
                    val pixelY = builder.uAdd(originY, dy)
                    builder.ifThen(
                        builder.and(builder.uLess(pixelX, width), builder.uLess(pixelY, height)),
                    ) {
                        val texel = builder.imageRead(depth, builder.imageCoordinate(pixelX, pixelY))
                        val d = builder.extract(texel, 0)
                        // Linearize, branchless over the convention flag.
                        val ratio = builder.fDiv(near, far)
                        val reverseDistance =
                            builder.fDiv(
                                near,
                                builder.fAdd(
                                    builder.fMul(d, builder.fSub(builder.constFloat(1f), ratio)),
                                    ratio,
                                ),
                            )
                        val ndc = builder.fSub(builder.fMul(d, builder.constFloat(2f)), builder.constFloat(1f))
                        val standardDistance =
                            builder.fDiv(
                                builder.fMul(builder.fMul(builder.constFloat(2f), far), near),
                                builder.fSub(
                                    builder.fAdd(far, near),
                                    builder.fMul(ndc, builder.fSub(far, near)),
                                ),
                            )
                        val isReverse = builder.fGreater(reverseZ, builder.constFloat(0.5f))
                        val distance = builder.selectFloat(isReverse, reverseDistance, standardDistance)
                        val skyReverse = builder.fLessEq(d, builder.constFloat(0.000001f))
                        val skyStandard = builder.fGreaterEq(d, builder.constFloat(0.999999f))
                        val sky =
                            builder.or(
                                builder.and(isReverse, skyReverse),
                                builder.and(builder.not(isReverse), skyStandard),
                            )
                        val currentMin = builder.fn.load(builder.floatType, minVar)
                        val currentMax = builder.fn.load(builder.floatType, maxVar)
                        val newMin = builder.fMin(currentMin, distance)
                        val newMax = builder.fMax(currentMax, distance)
                        builder.fn.store(minVar, builder.selectFloat(sky, currentMin, newMin))
                        builder.fn.store(maxVar, builder.selectFloat(sky, currentMax, newMax))
                    }
                }
            }
            val tileIndex = builder.uAdd(builder.uMul(tileY, tilesX), tileX)
            builder.storeElement(
                bounds,
                tileIndex,
                builder.vec4Of(
                    builder.fn.load(builder.floatType, minVar),
                    builder.fn.load(builder.floatType, maxVar),
                    builder.constFloat(0f),
                    builder.constFloat(0f),
                ),
            )
        }
        return builder.finish()
    }

    public fun dispatchGroups(
        tilesX: Int,
        tilesY: Int,
    ): Pair<Int, Int> = ComputeDispatch.groups2d(tilesX, tilesY, 8, 8)

    /** Bounds buffer bytes for a tile grid (vec4 per tile). */
    public fun boundsBufferBytes(
        tilesX: Int,
        tilesY: Int,
    ): Long = tilesX.toLong() * tilesY * 16
}

/** Packed GPU light: 3 vec4s (position+radius, colour+intensity, cone). */
public object ClusteredLightPacking {
    public const val LIGHT_BYTES: Int = 48

    public fun pack(
        lights: List<DepthClusterLight>,
        colors: List<Vec3> = lights.map { Vec3.ONE },
    ): ByteArray {
        require(colors.size == lights.size) { "colors must match lights" }
        val buffer = ByteBuffer.allocate(lights.size * LIGHT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        for (index in lights.indices) {
            val light = lights[index]
            buffer.putFloat(light.viewPosition.x)
            buffer.putFloat(light.viewPosition.y)
            buffer.putFloat(light.viewPosition.z)
            buffer.putFloat(light.radius)
            buffer.putFloat(colors[index].x)
            buffer.putFloat(colors[index].y)
            buffer.putFloat(colors[index].z)
            buffer.putFloat(light.intensity)
            val cone = light.coneDirection ?: Vec3.ZERO
            buffer.putFloat(cone.x)
            buffer.putFloat(cone.y)
            buffer.putFloat(cone.z)
            buffer.putFloat(light.coneCos)
        }
        return buffer.array()
    }

    public fun unpackPositionRadius(
        bytes: ByteArray,
        index: Int,
    ): Pair<Vec3, Float> {
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val offset = index * LIGHT_BYTES
        return Vec3(
            buffer.getFloat(offset),
            buffer.getFloat(offset + 4),
            buffer.getFloat(offset + 8),
        ) to buffer.getFloat(offset + 12)
    }
}

/** One frame of clustered lighting, fully planned and packed. */
public class ClusteredFramePlan(
    public val mode: ClusteredMode,
    public val assignment: DepthClusterAssignment,
    public val lightBuffer: ByteArray,
    public val indexBuffer: IntArray,
    public val boundsBufferBytes: Long,
    /** Fraction of naive assignments removed by depth tightening. */
    public val tighteningSavings: Float,
) {
    public val totalBufferBytes: Long
        get() = lightBuffer.size + indexBuffer.size * 4L + boundsBufferBytes

    public fun describe(): String =
        "clusteredFrame mode=$mode ${assignment.describe()} savings=${"%.3f".format(tighteningSavings)} " +
            "buffers=${totalBufferBytes}B"
}

public object ClusteredFramePlanner {
    /**
     * Plans from a depth prepass. In CLUSTERED mode (no prepass) the
     * bounds are skipped and savings report 0 — the wave-7 superset,
     * labelled as such.
     */
    @Suppress("LongParameterList")
    public fun plan(
        lights: List<DepthClusterLight>,
        depth01: FloatArray,
        width: Int,
        height: Int,
        camera: DepthCamera,
        grid: DepthClusterGrid = DepthClusterGrid(),
        capabilities: ClusteredCapabilities = ClusteredCapabilities(),
        maxLightsPerCluster: Int = 64,
    ): ClusteredFramePlan {
        val choice = ClusteredFallback.choose(capabilities)
        val tileSizeX = (width + grid.tilesX - 1) / grid.tilesX
        val tileSizeY = (height + grid.tilesY - 1) / grid.tilesY
        val bounds =
            if (choice.mode == ClusteredMode.CLUSTERED_DEPTH) {
                // TileDepthBounds uses square tiles; use the larger axis
                // size and require the grid to match what it produces.
                val tileSize = maxOf(tileSizeX, tileSizeY)
                val built = TileDepthBounds.build(depth01, width, height, camera, tileSize)
                require(built.tilesX == grid.tilesX && built.tilesY == grid.tilesY) {
                    "extent ${width}x$height with tile $tileSize gives ${built.tilesX}x${built.tilesY} tiles, " +
                        "grid wants ${grid.tilesX}x${grid.tilesY}; choose a matching grid"
                }
                built
            } else {
                null
            }
        val assignment = DepthClusterAssigner.assign(lights, grid, camera, bounds, maxLightsPerCluster)
        val savings =
            if (bounds != null) {
                DepthClusterAssigner.tighteningSavings(lights, grid, camera, bounds, maxLightsPerCluster)
            } else {
                0f
            }
        return ClusteredFramePlan(
            mode = choice.mode,
            assignment = assignment,
            lightBuffer = ClusteredLightPacking.pack(lights),
            indexBuffer = DepthClusterAssigner.packIndexBuffer(assignment),
            boundsBufferBytes =
                if (bounds != null) {
                    TileDepthBoundsShader.boundsBufferBytes(grid.tilesX, grid.tilesY)
                } else {
                    0
                },
            tighteningSavings = savings,
        )
    }
}

/** Per-cascade render decision for one frame. */
public data class CascadeFrameDecision(
    public val cascadeIndex: Int,
    public val reason: CascadeUpdateReason,
    /** True = clear + redraw; false = keep cached depth (load). */
    public val redraw: Boolean,
    public val casterIds: List<Int>,
    /** Atlas viewport: x, y, width, height in texels. */
    public val viewport: IntArray,
) {
    override fun equals(other: Any?): Boolean =
        other is CascadeFrameDecision &&
            cascadeIndex == other.cascadeIndex &&
            reason == other.reason &&
            redraw == other.redraw &&
            casterIds == other.casterIds &&
            viewport.contentEquals(other.viewport)

    override fun hashCode(): Int = 31 * (31 * cascadeIndex + reason.hashCode()) + viewport.contentHashCode()
}

/** One frame of CSM: decisions + packed uniforms + accounting. */
public class CsmFramePlan(
    public val decisions: List<CascadeFrameDecision>,
    public val casterPlan: CascadeCasterPlan,
    public val uniformBlock: ByteArray,
    public val atlasSize: Int,
) {
    public val redrawCount: Int
        get() = decisions.count { it.redraw }

    public val totalCasterDraws: Int
        get() = decisions.filter { it.redraw }.sumOf { it.casterIds.size }

    public fun describe(): String =
        "csmFrame cascades=${decisions.size} redraw=$redrawCount casterDraws=$totalCasterDraws " +
            "atlas=${atlasSize}x$atlasSize ${casterPlan.describe()}"
}

/**
 * std140 cascade uniform block: viewProjection[4] (column-major),
 * splits vec4, atlasRects[4] vec4, params vec4. Matches CascadeGlsl.
 */
public object CascadeUniformPacking {
    public const val MAX_CASCADES: Int = 4
    public const val BLOCK_BYTES: Int = MAX_CASCADES * 64 + 16 + MAX_CASCADES * 16 + 16

    public fun pack(
        cascades: List<ShadowCascade>,
        atlasRects: List<FloatArray>,
        bias: Float = 0.0005f,
        normalOffset: Float = 0.02f,
        lightSizeUv: Float = 0.02f,
        blendFraction: Float = 0.1f,
    ): ByteArray {
        require(cascades.size in 1..MAX_CASCADES) { "cascade count must be in 1..$MAX_CASCADES" }
        require(atlasRects.size == cascades.size) { "atlas rects must match cascades" }
        val buffer = ByteBuffer.allocate(BLOCK_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until MAX_CASCADES) {
            val matrix = cascades.getOrElse(i) { cascades.last() }.viewProjection
            VelocityUniformPacking.packMatrixColumnMajor(buffer, matrix)
        }
        for (i in 0 until MAX_CASCADES) {
            buffer.putFloat(cascades.getOrElse(i) { cascades.last() }.splitFar)
        }
        for (i in 0 until MAX_CASCADES) {
            val rect = atlasRects.getOrElse(i) { atlasRects.last() }
            require(rect.size == 4) { "atlas rect needs 4 components" }
            rect.forEach { buffer.putFloat(it) }
        }
        buffer.putFloat(bias)
        buffer.putFloat(normalOffset)
        buffer.putFloat(lightSizeUv)
        buffer.putFloat(blendFraction)
        return buffer.array()
    }

    public fun unpackViewProjection(
        bytes: ByteArray,
        cascadeIndex: Int,
    ): Mat4 = VelocityUniformPacking.unpackMatrixColumnMajor(bytes, cascadeIndex * 64)

    public fun unpackSplits(bytes: ByteArray): FloatArray {
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(MAX_CASCADES) { buffer.getFloat(MAX_CASCADES * 64 + it * 4) }
    }
}

/** Builds CSM frame plans from fitted cascades + casters + cache policy. */
public class CsmFramePlanner(
    public val atlasSize: Int = 4096,
    cascadeCount: Int = 4,
) {
    init {
        require(atlasSize > 0 && atlasSize % 2 == 0) { "atlas size must be positive and even" }
    }

    public val updatePolicy: CascadeUpdatePolicy = CascadeUpdatePolicy(cascadeCount)

    /** Atlas rect (offsetX, offsetY, scaleX, scaleY in UV) per cascade: 2x2 grid. */
    public fun atlasRectUv(cascadeIndex: Int): FloatArray {
        val col = cascadeIndex % 2
        val row = cascadeIndex / 2
        return floatArrayOf(col * 0.5f, row * 0.5f, 0.5f, 0.5f)
    }

    public fun viewportTexels(cascadeIndex: Int): IntArray {
        val half = atlasSize / 2
        return intArrayOf((cascadeIndex % 2) * half, (cascadeIndex / 2) * half, half, half)
    }

    @Suppress("LongParameterList")
    public fun plan(
        cascades: List<ShadowCascade>,
        casters: List<ShadowCaster>,
        cascadeCenters: List<Vec3>,
        lightDirection: Vec3,
        sweepDistance: Float = 50f,
    ): CsmFramePlan {
        require(cascades.size == cascadeCenters.size) { "centers must match cascades" }
        val casterPlan = CascadeCasterCulling.plan(casters, cascades, lightDirection, sweepDistance)
        val dynamicIds = casters.filter { it.dynamic }.map { it.casterId }.toSet()
        val decisions =
            cascades.mapIndexed { index, cascade ->
                val casterIds = casterPlan.castersPerCascade[index]
                val reason =
                    updatePolicy.decide(
                        index = index,
                        center = cascadeCenters[index],
                        lightDirection = lightDirection,
                        texelWorldSize = cascade.texelWorldSize,
                        hasDynamicCaster = casterIds.any { it in dynamicIds },
                    )
                CascadeFrameDecision(
                    cascadeIndex = index,
                    reason = reason,
                    redraw = reason != CascadeUpdateReason.CACHED,
                    casterIds = casterIds,
                    viewport = viewportTexels(index),
                )
            }
        val uniformBlock =
            CascadeUniformPacking.pack(cascades, cascades.indices.map { atlasRectUv(it) })
        return CsmFramePlan(decisions, casterPlan, uniformBlock, atlasSize)
    }
}

/** GLSL clustered shading with depth-tightened bounds lookup. */
public object ClusteredDepthGlsl {
    public fun shadingSnippet(
        tilesX: Int,
        tilesY: Int,
        slices: Int,
    ): String =
        """
        // Ma3d clustered shading, depth-tightened (wave 8)
        layout(set = 1, binding = 0, std430) readonly buffer ClusterLights {
            vec4 positionRadius[];
        } clusterLights;
        layout(set = 1, binding = 1, std430) readonly buffer ClusterIndices {
            uint indices[];
        } clusterIndices;
        layout(set = 1, binding = 2, std430) readonly buffer TileBounds {
            vec2 bounds[]; // minDepth, maxDepth; min > max = sky tile
        } tileBounds;

        uint clusterIndexFor(vec2 uv, float viewDepth, float nearPlane, float farPlane) {
            uvec2 tile = uvec2(uv * vec2($tilesX.0, $tilesY.0));
            float fraction = log(viewDepth / nearPlane) / log(farPlane / nearPlane);
            uint slice = uint(clamp(fraction, 0.0, 0.999) * $slices.0);
            return (slice * $tilesY}u + tile.y) * $tilesX}u + tile.x;
        }

        bool tileIsSky(vec2 uv) {
            uvec2 tile = uvec2(uv * vec2($tilesX.0, $tilesY.0));
            vec2 bounds = tileBounds.bounds[tile.y * $tilesX}u + tile.x];
            return bounds.x > bounds.y;
        }
        """.trimIndent() + "\n"
}
