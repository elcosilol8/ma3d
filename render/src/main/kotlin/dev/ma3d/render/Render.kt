package dev.ma3d.render

import dev.ma3d.core.Scene
import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec3

/** Linear-space RGBA color, components nominally in [0, 1]. */
public data class Color(
    public val r: Float,
    public val g: Float,
    public val b: Float,
    public val a: Float = 1f,
) {
    public fun clamped(): Color =
        Color(
            r.coerceIn(0f, 1f),
            g.coerceIn(0f, 1f),
            b.coerceIn(0f, 1f),
            a.coerceIn(0f, 1f),
        )

    public fun lerp(
        other: Color,
        t: Float,
    ): Color =
        Color(
            r + (other.r - r) * t,
            g + (other.g - g) * t,
            b + (other.b - b) * t,
            a + (other.a - a) * t,
        )

    public companion object {
        public val BLACK: Color = Color(0f, 0f, 0f)
        public val WHITE: Color = Color(1f, 1f, 1f)
        public val RED: Color = Color(1f, 0f, 0f)
        public val GREEN: Color = Color(0f, 1f, 0f)
        public val BLUE: Color = Color(0f, 0f, 1f)
        public val TRANSPARENT: Color = Color(0f, 0f, 0f, 0f)
    }
}

/** Opaque mesh handle. Phase 0 has no GPU resources; ids name future cooked meshes. */
public data class MeshId(
    public val value: Long,
) {
    init {
        require(value >= 0L) { "MeshId must be >= 0" }
    }
}

/** Opaque material handle, same contract status as [MeshId]. */
public data class MaterialId(
    public val value: Long,
) {
    init {
        require(value >= 0L) { "MaterialId must be >= 0" }
    }
}

/** One recorded draw. [modelMatrix] is the full world transform of the drawable. */
public data class DrawCommand(
    public val mesh: MeshId,
    public val material: MaterialId,
    public val modelMatrix: Mat4,
    public val tint: Color = Color.WHITE,
    public val sortKey: Int = 0,
)

/** Camera description frozen for Phase 0 submission. */
public data class Camera(
    public val position: Vec3,
    public val viewMatrix: Mat4,
    public val projectionMatrix: Mat4,
) {
    public fun viewProjection(): Mat4 = projectionMatrix * viewMatrix
}

/**
 * An ordered, immutable list of draw commands for one frame.
 * Ordering contract: commands are stored in submission order; [sorted] returns a
 * copy ordered by (sortKey, submission index), which is stable and deterministic.
 */
public class DrawList(
    commands: List<DrawCommand>,
) {
    public val commands: List<DrawCommand> = commands.toList()

    public val size: Int
        get() = commands.size

    public fun sorted(): DrawList =
        DrawList(
            commands
                .withIndex()
                .sortedWith(compareBy({ it.value.sortKey }, { it.index }))
                .map { it.value },
        )

    public fun isEmpty(): Boolean = commands.isEmpty()
}

/** Mutable builder used by extraction code; [build] freezes the result. */
public class DrawListBuilder {
    private val commands: MutableList<DrawCommand> = mutableListOf()

    public fun add(command: DrawCommand): DrawListBuilder {
        commands.add(command)
        return this
    }

    public fun add(
        mesh: MeshId,
        material: MaterialId,
        modelMatrix: Mat4,
        tint: Color = Color.WHITE,
        sortKey: Int = 0,
    ): DrawListBuilder = add(DrawCommand(mesh, material, modelMatrix, tint, sortKey))

    public val size: Int
        get() = commands.size

    public fun build(): DrawList = DrawList(commands)
}

/** A complete frame submission: camera, clear color and draws. */
public data class FrameSubmission(
    public val frameIndex: Long,
    public val camera: Camera,
    public val clearColor: Color,
    public val drawList: DrawList,
)

/**
 * Render backend contract. Phase 0 ships only [HeadlessRenderer]; a Vulkan/OpenGL
 * backend implements this same interface in Phase 1+ and is declared absent here.
 */
public interface RenderBackend {
    public val name: String

    public fun submit(frame: FrameSubmission)
}

/**
 * Backend that records submissions instead of touching a GPU. This is a real,
 * complete implementation of the recording contract used by tests and the
 * headless sample; it does not pretend to rasterize anything.
 */
public class HeadlessRenderer : RenderBackend {
    override val name: String = "headless-recording"

    private val mutableFrames: MutableList<FrameSubmission> = mutableListOf()

    public val frames: List<FrameSubmission>
        get() = mutableFrames.toList()

    public val submittedFrameCount: Int
        get() = mutableFrames.size

    public val totalDrawCommands: Int
        get() = mutableFrames.sumOf { it.drawList.size }

    public fun lastFrame(): FrameSubmission? = mutableFrames.lastOrNull()

    override fun submit(frame: FrameSubmission) {
        mutableFrames.add(frame)
    }

    public fun clear() {
        mutableFrames.clear()
    }
}

/**
 * Extracts draw commands from a scene: every node whose name carries a
 * `mesh:<id>` marker in [meshByNodeName] produces one command with its world
 * matrix. Traversal order is the scene's deterministic pre-order.
 */
public object SceneExtractor {
    public fun extract(
        scene: Scene,
        meshByNodeName: Map<String, MeshId>,
        material: MaterialId = MaterialId(0),
        tint: Color = Color.WHITE,
    ): DrawList {
        val builder = DrawListBuilder()
        scene.root.walk { node, _ ->
            val mesh = meshByNodeName[node.name]
            if (mesh != null) {
                builder.add(
                    mesh = mesh,
                    material = material,
                    modelMatrix = node.worldMatrix(),
                    tint = tint,
                )
            }
        }
        return builder.build()
    }
}
