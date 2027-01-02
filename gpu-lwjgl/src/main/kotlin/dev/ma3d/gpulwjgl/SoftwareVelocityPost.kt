package dev.ma3d.gpulwjgl

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec3
import dev.ma3d.math.Vec4
import dev.ma3d.renderpbr.ObjectAwareTaaResolver
import dev.ma3d.renderpbr.ObjectMotionState
import dev.ma3d.renderpbr.TaaRejectionStats
import dev.ma3d.renderpbr.VelocityBuffer
import dev.ma3d.renderpbr.VelocityProjection
import dev.ma3d.renderpbr.VelocityTriangle

/*
 * CPU reference of the wave-9 velocity wiring: scene triangles ->
 * VelocityBuffer (render-pbr rasterizer) -> tile dilation ->
 * object-aware TAA resolve over HDR frames.
 *
 * This is the oracle the GPU prepass is checked against (same
 * tracker states, same UV convention, same reactive rules) and the
 * headless fallback when no device exists: a software frame still
 * gets object-velocity TAA instead of camera-only ghosting. It is
 * deliberately not a second renderer — colour comes from whoever
 * produced the HDR frame (software PBR, GL capture, tests).
 */

/** Builds velocity triangles for a scene from tracker motion states. */
public object SceneVelocityTriangles {
    /**
     * One [VelocityTriangle] per mesh triangle. [states] must be the
     * tracker output for [scene] (objectId = instance index + 1);
     * view-projections are GL-style (camera.viewProjection), matching
     * VelocityProjection's UV convention.
     */
    public fun build(
        scene: PbrScene,
        states: List<ObjectMotionState>,
        currentViewProjection: Mat4,
        previousViewProjection: Mat4,
    ): List<VelocityTriangle> {
        val byId = states.associateBy { it.objectId }
        val triangles = mutableListOf<VelocityTriangle>()
        scene.instances.forEachIndexed { index, instance ->
            val state = byId[index + 1] ?: return@forEachIndexed
            val mesh = instance.mesh
            var cursor = 0
            while (cursor < mesh.indices.size) {
                val clipPositions = Array(3) { Vec4(0f, 0f, 0f, 1f) }
                val velocities = Array(3) { dev.ma3d.math.Vec2.ZERO }
                for (corner in 0..2) {
                    val local = mesh.vertices[mesh.indices[cursor + corner]].position
                    val motion =
                        VelocityProjection.rigidVertexMotion(
                            localPosition = local,
                            state = state,
                            currentViewProjection = currentViewProjection,
                            previousViewProjection = previousViewProjection,
                        )
                    clipPositions[corner] =
                        VelocityProjection.clipPosition(
                            currentViewProjection,
                            state.currentModel.transformPoint(local),
                        )
                    velocities[corner] =
                        if (motion.valid && state.historyValid) {
                            motion.velocityUv
                        } else {
                            dev.ma3d.math.Vec2.ZERO
                        }
                }
                triangles +=
                    VelocityTriangle(
                        clipPositions = clipPositions,
                        velocities = velocities,
                        objectId = state.objectId,
                        reactive = state.effectiveReactive(),
                    )
                cursor += 3
            }
        }
        return triangles
    }

    /** Triangle count a scene will produce (capacity planning). */
    public fun triangleCount(scene: PbrScene): Int = scene.totalTriangles
}

/** One software velocity frame: buffer + accounting. */
public class SoftwareVelocityFrame(
    public val buffer: VelocityBuffer,
    public val dilated: VelocityBuffer,
    public val trianglesRasterized: Int,
    public val pixelsWritten: Int,
) {
    public fun describe(): String =
        "softwareVelocity ${buffer.width}x${buffer.height} triangles=$trianglesRasterized " +
            "written=$pixelsWritten coverage=${"%.3f".format(buffer.coveredFraction())} " +
            "meanSpeedPx=${"%.3f".format(buffer.meanSpeedPixels())}"
}

/**
 * Stateful software velocity + TAA: feed HDR frames with their
 * scenes, get temporally resolved HDR back. Mirrors the presenter
 * contract (tracker, previous VP, dilation, reactive, camera cut).
 */
public class SoftwareVelocityPost(
    public val width: Int,
    public val height: Int,
    historyWeight: Float = TaaSettings.HISTORY_WEIGHT,
    public val dilationEnabled: Boolean = true,
) {
    init {
        require(width > 0 && height > 0) { "extent must be positive" }
    }

    private val stateTracker = dev.ma3d.renderpbr.ObjectVelocityTracker()
    private val resolver = ObjectAwareTaaResolver(width, height, historyWeight)
    private var previousViewProjection: Mat4? = null

    public var framesProcessed: Long = 0
        private set

    public var lastFrame: SoftwareVelocityFrame? = null
        private set

    public val lastRejectionStats: TaaRejectionStats?
        get() = resolver.lastStats

    public fun notifyCameraCut() {
        stateTracker.notifyCameraCut()
        resolver.reset()
        previousViewProjection = null
    }

    public fun reset() {
        stateTracker.reset()
        resolver.reset()
        previousViewProjection = null
        framesProcessed = 0
    }

    /**
     * Resolves [current] (HDR, extent-sized) against history using
     * object velocity rasterized from [scene]. The scene camera
     * defines both view-projections; aspect comes from the extent.
     */
    public fun process(
        current: HdrImage,
        scene: PbrScene,
    ): HdrImage {
        require(current.width == width && current.height == height) {
            "HDR extent ${current.width}x${current.height} != post extent ${width}x$height"
        }
        val aspect = width.toFloat() / height.toFloat()
        val currentViewProjection = scene.camera.viewProjection(aspect)
        val previous = previousViewProjection ?: currentViewProjection
        val poses =
            scene.instances.mapIndexed { index, instance ->
                dev.ma3d.renderpbr.ObjectPose(
                    objectId = index + 1,
                    model = instance.modelMatrix,
                    kind = instance.velocityKind,
                    reactive = instance.reactive,
                )
            }
        val states = stateTracker.update(poses)
        val triangles =
            SceneVelocityTriangles.build(
                scene = scene,
                states = states,
                currentViewProjection = currentViewProjection,
                previousViewProjection = previous,
            )
        val buffer = VelocityBuffer(width, height)
        val written = buffer.rasterize(triangles)
        val dilated = if (dilationEnabled) buffer.dilateByTiles() else buffer
        val frame =
            SoftwareVelocityFrame(
                buffer = buffer,
                dilated = dilated,
                trianglesRasterized = triangles.size,
                pixelsWritten = written,
            )
        lastFrame = frame
        val currentColors =
            Array(width * height) { index ->
                Vec3(
                    current.pixels[index * 4],
                    current.pixels[index * 4 + 1],
                    current.pixels[index * 4 + 2],
                )
            }
        val resolved = resolver.resolve(currentColors, dilated)
        val out = HdrImage(width, height)
        for (index in resolved.indices) {
            out.pixels[index * 4] = resolved[index].x
            out.pixels[index * 4 + 1] = resolved[index].y
            out.pixels[index * 4 + 2] = resolved[index].z
            out.pixels[index * 4 + 3] = current.pixels[index * 4 + 3]
        }
        previousViewProjection = currentViewProjection
        framesProcessed++
        return out
    }

    public fun describe(): String =
        "softwareVelocityPost ${width}x$height frames=$framesProcessed " +
            "dilation=$dilationEnabled tracker=${stateTracker.lastStats?.describe() ?: "idle"} " +
            (lastFrame?.describe() ?: "no frame yet") + " " +
            (lastRejectionStats?.describe() ?: "taa idle")
}
