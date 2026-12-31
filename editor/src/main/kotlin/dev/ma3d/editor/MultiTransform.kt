package dev.ma3d.editor

import dev.ma3d.core.SceneNode
import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.round

/*
 * Multi-node transform operations over an [EditorSession] selection.
 *
 * The session already moves a whole selection by one delta; real level
 * editing needs the rest of the transform vocabulary applied to many nodes
 * at once, as ONE undoable unit:
 * - rotate / scale about a shared pivot (selection centroid, primary node,
 *   or a caller-supplied world point), so a group orbits/scales together
 *   instead of every node spinning in place,
 * - align and distribute along an axis (the blockout staple),
 * - mirror across a world plane, snap positions to a grid or onto a floor
 *   height, reset transforms,
 * - duplicate arrays (linear, grid, radial) for repeated props.
 *
 * World/local conversion: nodes may sit under transformed parents, so every
 * operation computes the desired WORLD transform and converts back to the
 * node's local space through its parent's world transform. Parents with
 * non-uniform scale make rotation conversion approximate (the engine's
 * [Transform] has no shear); that matches how the rest of the editor treats
 * nested transforms and is documented per function where it matters.
 *
 * Every mutating function returns how many nodes it touched and pushes at
 * most one command, so one Ctrl+Z undoes the whole operation. The scene
 * root is always skipped: its transform is locked by the session.
 */

/** Where a shared-pivot transform pivots. */
public enum class TransformPivot {
    /** Mean of the selected nodes' world positions. */
    CENTROID,

    /** World position of the primary (last) selected node. */
    PRIMARY,

    /** World origin. */
    ORIGIN,
}

/** Which edge of each node's world box an align operation lines up. */
public enum class AlignMode {
    MIN,
    CENTER,
    MAX,
}

/** Axis selector for align/distribute/mirror, in world space. */
public enum class WorldAxis(
    public val vector: Vec3,
) {
    X(Vec3.UNIT_X),
    Y(Vec3.UNIT_Y),
    Z(Vec3.UNIT_Z),
    ;

    /** Component of [value] along this axis. */
    public fun component(value: Vec3): Float =
        when (this) {
            X -> value.x
            Y -> value.y
            Z -> value.z
        }

    /** [value] with the component along this axis replaced by [amount]. */
    public fun withComponent(
        value: Vec3,
        amount: Float,
    ): Vec3 =
        when (this) {
            X -> value.copy(x = amount)
            Y -> value.copy(y = amount)
            Z -> value.copy(z = amount)
        }
}

/**
 * Multi-selection transform operations. Stateless: every function takes the
 * session explicitly so tests (and a future second editor window) never
 * share hidden state.
 */
public object MultiTransform {
    /** Selected non-root nodes, in selection order. */
    public fun targets(session: EditorSession): List<SceneNode> = session.selection.filter { it !== session.scene.root }

    /** World-space pivot point for [pivot] over the current selection. */
    public fun pivotPoint(
        session: EditorSession,
        pivot: TransformPivot,
    ): Vec3 {
        val nodes = targets(session)
        return when (pivot) {
            TransformPivot.ORIGIN -> Vec3.ZERO
            TransformPivot.PRIMARY ->
                session.primarySelection?.worldPosition() ?: Vec3.ZERO
            TransformPivot.CENTROID -> centroid(nodes.map { it.worldPosition() })
        }
    }

    /** Mean of [points]; empty input gives the origin. */
    public fun centroid(points: List<Vec3>): Vec3 {
        if (points.isEmpty()) return Vec3.ZERO
        var sum = Vec3.ZERO
        for (point in points) sum += point
        return sum * (1f / points.size)
    }

    /**
     * Rotates every selected node around [axis] through the pivot by
     * [angleRadians]. Node orientations rotate too, so the group keeps its
     * internal arrangement. Optional angle snapping rounds the angle to a
     * multiple of [angleSnapDegrees] first.
     */
    public fun rotateSelection(
        session: EditorSession,
        axis: Vec3,
        angleRadians: Float,
        pivot: TransformPivot = TransformPivot.CENTROID,
        angleSnapDegrees: Float = 0f,
    ): Int {
        val nodes = targets(session)
        if (nodes.isEmpty() || angleRadians == 0f) return 0
        require(axis.lengthSquared() > 0f) { "rotation axis must not be zero" }
        val snapped = snapAngle(angleRadians, angleSnapDegrees)
        if (snapped == 0f) return 0
        val rotation = Quat.axisAngle(axis.normalized(), snapped)
        val pivotPoint = pivotPoint(session, pivot)
        val commands =
            nodes.map { node ->
                val world = node.worldTransform()
                val rotatedPosition = pivotPoint + rotation.rotate(world.position - pivotPoint)
                val rotatedWorld =
                    world.copy(
                        position = rotatedPosition,
                        rotation = (rotation * world.rotation).normalized(),
                    )
                SetTransformCommand(node, worldToLocal(node, rotatedWorld))
            }
        return execute(session, "Rotate ${nodes.size} nodes", commands)
    }

    /**
     * Scales the selection about the pivot: positions move away from (or
     * towards) the pivot by [factors] per world axis and each node's own
     * scale multiplies by the same factors. Factors must be positive;
     * mirroring is [mirrorSelection]'s job, not a negative scale.
     */
    public fun scaleSelection(
        session: EditorSession,
        factors: Vec3,
        pivot: TransformPivot = TransformPivot.CENTROID,
    ): Int {
        val nodes = targets(session)
        if (nodes.isEmpty()) return 0
        require(factors.x > 0f && factors.y > 0f && factors.z > 0f) {
            "scale factors must be positive, was $factors"
        }
        if (factors == Vec3.ONE) return 0
        val pivotPoint = pivotPoint(session, pivot)
        val commands =
            nodes.map { node ->
                val world = node.worldTransform()
                val offset = world.position - pivotPoint
                val scaledOffset =
                    Vec3(offset.x * factors.x, offset.y * factors.y, offset.z * factors.z)
                val scaledWorld =
                    world.copy(
                        position = pivotPoint + scaledOffset,
                        scale =
                            Vec3(
                                world.scale.x * factors.x,
                                world.scale.y * factors.y,
                                world.scale.z * factors.z,
                            ),
                    )
                SetTransformCommand(node, worldToLocal(node, scaledWorld))
            }
        return execute(session, "Scale ${nodes.size} nodes", commands)
    }

    /**
     * Applies a full gizmo-style drag to the whole selection: translate by
     * [delta] (masked to [axis] unless FREE), rotate around the pivot, or
     * scale about the pivot, according to [mode]. This is what the GUI
     * viewport calls when several nodes are selected and the user drags the
     * gizmo; [startTransforms] are the local transforms captured when the
     * drag began, so previewing is idempotent and the commit is one command
     * computed from the drag start, not from accumulated previews.
     */
    public fun gizmoDragSelection(
        session: EditorSession,
        nodes: List<SceneNode>,
        startTransforms: List<Transform>,
        mode: GizmoMode,
        axis: GizmoAxis,
        delta: Vec3,
        pivotWorld: Vec3,
        snapStep: Float = 0f,
        angleSnapDegrees: Float = 0f,
    ): Int {
        require(nodes.size == startTransforms.size) {
            "nodes (${nodes.size}) and startTransforms (${startTransforms.size}) differ"
        }
        val usable =
            nodes.zip(startTransforms).filter { (node, _) -> node !== session.scene.root }
        if (usable.isEmpty()) return 0
        val commands =
            usable.map { (node, start) ->
                val parentWorld = node.parent?.worldTransform() ?: Transform.IDENTITY
                val startWorld = parentWorld.compose(start)
                val draggedWorld =
                    when (mode) {
                        GizmoMode.TRANSLATE -> {
                            val masked = maskDelta(delta, axis)
                            val moved = startWorld.position + masked
                            startWorld.copy(
                                position = if (snapStep > 0f) snapVector(moved, snapStep) else moved,
                            )
                        }
                        GizmoMode.ROTATE -> {
                            val axisVector = axisVector(axis)
                            val rawAngle = axisComponent(delta, axis)
                            val angle = snapAngle(rawAngle, angleSnapDegrees)
                            val rotation = Quat.axisAngle(axisVector, angle)
                            startWorld.copy(
                                position = pivotWorld + rotation.rotate(startWorld.position - pivotWorld),
                                rotation = (rotation * startWorld.rotation).normalized(),
                            )
                        }
                        GizmoMode.SCALE -> {
                            val factors = scaleFactors(delta, axis)
                            val offset = startWorld.position - pivotWorld
                            startWorld.copy(
                                position =
                                    pivotWorld +
                                        Vec3(
                                            offset.x * factors.x,
                                            offset.y * factors.y,
                                            offset.z * factors.z,
                                        ),
                                scale =
                                    Vec3(
                                        (startWorld.scale.x * factors.x).coerceAtLeast(MIN_SCALE),
                                        (startWorld.scale.y * factors.y).coerceAtLeast(MIN_SCALE),
                                        (startWorld.scale.z * factors.z).coerceAtLeast(MIN_SCALE),
                                    ),
                            )
                        }
                    }
                SetTransformCommand(node, worldToLocal(node, draggedWorld))
            }
        val label =
            when (mode) {
                GizmoMode.TRANSLATE -> "Move ${usable.size} nodes"
                GizmoMode.ROTATE -> "Rotate ${usable.size} nodes"
                GizmoMode.SCALE -> "Scale ${usable.size} nodes"
            }
        return execute(session, label, commands)
    }

    /**
     * Lines the selection up along [axis]: every node's world box [mode]
     * edge moves to the corresponding edge of the selection's combined box
     * (for CENTER, to the combined centre). Node sizes come from their
     * world scale (unit cube), matching the viewport's wireframe boxes.
     */
    public fun alignSelection(
        session: EditorSession,
        axis: WorldAxis,
        mode: AlignMode,
    ): Int {
        val nodes = targets(session)
        if (nodes.size < 2) return 0
        val boxes = nodes.map { node -> worldBox(node) }
        val combinedMin = boxes.minOf { axis.component(it.first) }
        val combinedMax = boxes.maxOf { axis.component(it.second) }
        val target =
            when (mode) {
                AlignMode.MIN -> combinedMin
                AlignMode.MAX -> combinedMax
                AlignMode.CENTER -> (combinedMin + combinedMax) * 0.5f
            }
        val commands = mutableListOf<EditorCommand>()
        for ((index, node) in nodes.withIndex()) {
            val (min, max) = boxes[index]
            val current =
                when (mode) {
                    AlignMode.MIN -> axis.component(min)
                    AlignMode.MAX -> axis.component(max)
                    AlignMode.CENTER -> (axis.component(min) + axis.component(max)) * 0.5f
                }
            val shift = target - current
            if (abs(shift) < EPSILON) continue
            val world = node.worldTransform()
            val moved =
                world.copy(position = axis.withComponent(world.position, axis.component(world.position) + shift))
            commands += SetTransformCommand(node, worldToLocal(node, moved))
        }
        if (commands.isEmpty()) return 0
        return execute(session, "Align ${commands.size} nodes ${axis.name}", commands)
    }

    /**
     * Spaces the selection evenly along [axis] between the outermost node
     * centres (which stay put). Needs at least three nodes; with two there
     * is nothing to distribute.
     */
    public fun distributeSelection(
        session: EditorSession,
        axis: WorldAxis,
    ): Int {
        val nodes = targets(session)
        if (nodes.size < 3) return 0
        val sorted = nodes.sortedBy { axis.component(it.worldPosition()) }
        val first = axis.component(sorted.first().worldPosition())
        val last = axis.component(sorted.last().worldPosition())
        if (abs(last - first) < EPSILON) return 0
        val step = (last - first) / (sorted.size - 1)
        val commands = mutableListOf<EditorCommand>()
        for ((index, node) in sorted.withIndex()) {
            if (index == 0 || index == sorted.lastIndex) continue
            val world = node.worldTransform()
            val target = first + step * index
            if (abs(axis.component(world.position) - target) < EPSILON) continue
            val moved = world.copy(position = axis.withComponent(world.position, target))
            commands += SetTransformCommand(node, worldToLocal(node, moved))
        }
        if (commands.isEmpty()) return 0
        return execute(session, "Distribute ${sorted.size} nodes ${axis.name}", commands)
    }

    /**
     * Mirrors the selection across the world plane perpendicular to [axis]
     * at [planeOffset] along that axis. Positions reflect; orientations
     * reflect through the same plane (a mirrored rotation), and scales are
     * kept positive so winding flips are the renderer's material-side
     * concern, exactly like Unreal's mirror tool.
     */
    public fun mirrorSelection(
        session: EditorSession,
        axis: WorldAxis,
        planeOffset: Float = 0f,
    ): Int {
        val nodes = targets(session)
        if (nodes.isEmpty()) return 0
        val commands =
            nodes.map { node ->
                val world = node.worldTransform()
                val reflected = 2f * planeOffset - axis.component(world.position)
                val mirrored =
                    world.copy(
                        position = axis.withComponent(world.position, reflected),
                        rotation = mirrorRotation(world.rotation, axis),
                    )
                SetTransformCommand(node, worldToLocal(node, mirrored))
            }
        return execute(session, "Mirror ${nodes.size} nodes ${axis.name}", commands)
    }

    /** Snaps every selected node's world position to a [step] grid. */
    public fun snapSelectionToGrid(
        session: EditorSession,
        step: Float,
    ): Int {
        require(step > 0f) { "snap step must be positive" }
        val nodes = targets(session)
        if (nodes.isEmpty()) return 0
        val commands = mutableListOf<EditorCommand>()
        for (node in nodes) {
            val world = node.worldTransform()
            val snapped = snapVector(world.position, step)
            if (snapped == world.position) continue
            commands += SetTransformCommand(node, worldToLocal(node, world.copy(position = snapped)))
        }
        if (commands.isEmpty()) return 0
        return execute(session, "Snap ${commands.size} nodes to grid", commands)
    }

    /**
     * Drops every selected node so its world box bottom sits at [floorY]
     * (the "End key" ground-snap of level editors).
     */
    public fun dropSelectionToFloor(
        session: EditorSession,
        floorY: Float = 0f,
    ): Int {
        val nodes = targets(session)
        if (nodes.isEmpty()) return 0
        val commands = mutableListOf<EditorCommand>()
        for (node in nodes) {
            val (min, _) = worldBox(node)
            val shift = floorY - min.y
            if (abs(shift) < EPSILON) continue
            val world = node.worldTransform()
            val moved = world.copy(position = world.position.copy(y = world.position.y + shift))
            commands += SetTransformCommand(node, worldToLocal(node, moved))
        }
        if (commands.isEmpty()) return 0
        return execute(session, "Drop ${commands.size} nodes to floor", commands)
    }

    /** Resets every selected node's local transform to identity, one command. */
    public fun resetSelectionTransforms(session: EditorSession): Int {
        val nodes = targets(session).filter { it.localTransform != Transform.IDENTITY }
        if (nodes.isEmpty()) return 0
        val commands = nodes.map { node -> SetTransformCommand(node, Transform.IDENTITY) }
        return execute(session, "Reset ${nodes.size} transforms", commands)
    }

    /**
     * Duplicates the primary selection [count] times along [step] (world
     * offset per copy), selecting the copies. One undo removes every copy.
     * Returns the created nodes in creation order.
     */
    public fun duplicateLinearArray(
        session: EditorSession,
        count: Int,
        step: Vec3,
    ): List<SceneNode> {
        require(count >= 1) { "array count must be >= 1" }
        val source = session.primarySelection
        if (source == null || source === session.scene.root) return emptyList()
        val parent = source.parent ?: return emptyList()
        val created = mutableListOf<SceneNode>()
        val commands = mutableListOf<EditorCommand>()
        for (i in 1..count) {
            val clone = cloneWithUniqueNames(session, source, created)
            val world = source.worldTransform()
            val offsetWorld = world.copy(position = world.position + step * i.toFloat())
            clone.localTransform = worldToLocalUnder(parent, offsetWorld)
            commands += AddNodeCommand(parent, clone)
            created += clone
        }
        session.commands.execute(CompositeCommand("Array x$count of '${source.name}'", commands))
        session.selectNodes(created)
        return created
    }

    /**
     * Duplicates the primary selection into a [columns] x [rows] grid on the
     * XZ plane with [spacing] between copies (the original occupies the
     * origin cell and is not duplicated). Copies become the selection.
     */
    public fun duplicateGridArray(
        session: EditorSession,
        columns: Int,
        rows: Int,
        spacing: Vec3,
    ): List<SceneNode> {
        require(columns >= 1 && rows >= 1) { "grid dimensions must be >= 1" }
        require(columns * rows > 1) { "grid needs at least two cells" }
        val source = session.primarySelection
        if (source == null || source === session.scene.root) return emptyList()
        val parent = source.parent ?: return emptyList()
        val created = mutableListOf<SceneNode>()
        val commands = mutableListOf<EditorCommand>()
        for (row in 0 until rows) {
            for (column in 0 until columns) {
                if (row == 0 && column == 0) continue
                val clone = cloneWithUniqueNames(session, source, created)
                val world = source.worldTransform()
                val offset =
                    Vec3(spacing.x * column, spacing.y * row, spacing.z * row)
                clone.localTransform =
                    worldToLocalUnder(parent, world.copy(position = world.position + offset))
                commands += AddNodeCommand(parent, clone)
                created += clone
            }
        }
        session.commands.execute(
            CompositeCommand("Grid array ${columns}x$rows of '${source.name}'", commands),
        )
        session.selectNodes(created)
        return created
    }

    /**
     * Duplicates the primary selection [count] times around [axis] through
     * [center], evenly spaced over [totalAngleRadians] (a full turn by
     * default; the original is one of the spokes and is not duplicated).
     * Copies rotate to face around the ring like the original does.
     */
    public fun duplicateRadialArray(
        session: EditorSession,
        count: Int,
        center: Vec3,
        axis: Vec3 = Vec3.UP,
        totalAngleRadians: Float = (2.0 * kotlin.math.PI).toFloat(),
    ): List<SceneNode> {
        require(count >= 2) { "radial array needs at least 2 spokes" }
        require(axis.lengthSquared() > 0f) { "radial axis must not be zero" }
        val source = session.primarySelection
        if (source == null || source === session.scene.root) return emptyList()
        val parent = source.parent ?: return emptyList()
        val fullTurn = abs(abs(totalAngleRadians) - (2.0 * kotlin.math.PI).toFloat()) < 0.001f
        val divisor = if (fullTurn) count else count - 1
        val created = mutableListOf<SceneNode>()
        val commands = mutableListOf<EditorCommand>()
        for (i in 1 until count) {
            val angle = totalAngleRadians * i / divisor
            val rotation = Quat.axisAngle(axis.normalized(), angle)
            val clone = cloneWithUniqueNames(session, source, created)
            val world = source.worldTransform()
            val rotated =
                world.copy(
                    position = center + rotation.rotate(world.position - center),
                    rotation = (rotation * world.rotation).normalized(),
                )
            clone.localTransform = worldToLocalUnder(parent, rotated)
            commands += AddNodeCommand(parent, clone)
            created += clone
        }
        session.commands.execute(CompositeCommand("Radial array x$count of '${source.name}'", commands))
        session.selectNodes(created)
        return created
    }

    /** World axis-aligned box of [node]'s unit cube under its world transform. */
    public fun worldBox(node: SceneNode): Pair<Vec3, Vec3> {
        val world = node.worldTransform()
        var min = Vec3(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY)
        var max = Vec3(Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY)
        for (corner in CUBE_CORNERS) {
            val point = world.transformPoint(corner)
            min = min.componentMin(point)
            max = max.componentMax(point)
        }
        return min to max
    }

    /** Combined world box of [nodes]; null for an empty list. */
    public fun combinedWorldBox(nodes: List<SceneNode>): Pair<Vec3, Vec3>? {
        if (nodes.isEmpty()) return null
        var min = Vec3(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY)
        var max = Vec3(Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY)
        for (node in nodes) {
            val (nodeMin, nodeMax) = worldBox(node)
            min = min.componentMin(nodeMin)
            max = max.componentMax(nodeMax)
        }
        return min to max
    }

    /**
     * Converts a desired world transform into [node]'s local transform.
     * Exact for unscaled/uniformly-scaled parents; with non-uniform parent
     * scale the rotation part is the closest shear-free approximation.
     */
    public fun worldToLocal(
        node: SceneNode,
        world: Transform,
    ): Transform {
        val parent = node.parent ?: return world
        return worldToLocalUnder(parent, world)
    }

    /** [worldToLocal] against an explicit [parent] (used before attaching). */
    public fun worldToLocalUnder(
        parent: SceneNode,
        world: Transform,
    ): Transform {
        val parentWorld = parent.worldTransform()
        val inverseRotation = parentWorld.rotation.inverse()
        val relative = world.position - parentWorld.position
        val unrotated = inverseRotation.rotate(relative)
        val localPosition =
            Vec3(
                unrotated.x / safeScale(parentWorld.scale.x),
                unrotated.y / safeScale(parentWorld.scale.y),
                unrotated.z / safeScale(parentWorld.scale.z),
            )
        val localRotation = (inverseRotation * world.rotation).normalized()
        val localScale =
            Vec3(
                world.scale.x / safeScale(parentWorld.scale.x),
                world.scale.y / safeScale(parentWorld.scale.y),
                world.scale.z / safeScale(parentWorld.scale.z),
            )
        return Transform(localPosition, localRotation, localScale)
    }

    private fun execute(
        session: EditorSession,
        label: String,
        commands: List<EditorCommand>,
    ): Int {
        if (commands.isEmpty()) return 0
        if (commands.size == 1) {
            session.commands.execute(commands.single())
        } else {
            session.commands.execute(CompositeCommand(label, commands))
        }
        return commands.size
    }

    private fun cloneWithUniqueNames(
        session: EditorSession,
        source: SceneNode,
        alreadyCreated: List<SceneNode>,
    ): SceneNode {
        val existing = mutableSetOf<String>()
        session.scene.root.walk { node, _ -> existing.add(node.name) }
        for (created in alreadyCreated) {
            created.walk { node, _ -> existing.add(node.name) }
        }
        return Prefab(source.name, source).instantiateClone(existing)
    }

    private fun maskDelta(
        delta: Vec3,
        axis: GizmoAxis,
    ): Vec3 =
        when (axis) {
            GizmoAxis.X -> Vec3(delta.x, 0f, 0f)
            GizmoAxis.Y -> Vec3(0f, delta.y, 0f)
            GizmoAxis.Z -> Vec3(0f, 0f, delta.z)
            GizmoAxis.FREE -> delta
        }

    private fun axisVector(axis: GizmoAxis): Vec3 =
        when (axis) {
            GizmoAxis.X -> Vec3.UNIT_X
            GizmoAxis.Y, GizmoAxis.FREE -> Vec3.UP
            GizmoAxis.Z -> Vec3.UNIT_Z
        }

    private fun axisComponent(
        delta: Vec3,
        axis: GizmoAxis,
    ): Float =
        when (axis) {
            GizmoAxis.X -> delta.x
            GizmoAxis.Y, GizmoAxis.FREE -> delta.y
            GizmoAxis.Z -> delta.z
        }

    private fun scaleFactors(
        delta: Vec3,
        axis: GizmoAxis,
    ): Vec3 =
        Vec3(
            1f + if (axis == GizmoAxis.X || axis == GizmoAxis.FREE) delta.x else 0f,
            1f + if (axis == GizmoAxis.Y || axis == GizmoAxis.FREE) delta.y else 0f,
            1f + if (axis == GizmoAxis.Z || axis == GizmoAxis.FREE) delta.z else 0f,
        ).let { factors ->
            Vec3(
                factors.x.coerceAtLeast(MIN_SCALE),
                factors.y.coerceAtLeast(MIN_SCALE),
                factors.z.coerceAtLeast(MIN_SCALE),
            )
        }

    private fun snapAngle(
        angleRadians: Float,
        snapDegrees: Float,
    ): Float {
        if (snapDegrees <= 0f) return angleRadians
        val step = snapDegrees * (kotlin.math.PI.toFloat() / 180f)
        return round(angleRadians / step) * step
    }

    private fun snapVector(
        value: Vec3,
        step: Float,
    ): Vec3 =
        Vec3(
            round(value.x / step) * step,
            round(value.y / step) * step,
            round(value.z / step) * step,
        )

    /**
     * Reflects a rotation through the plane perpendicular to [axis]:
     * conjugating by the reflection flips the two quaternion components
     * tangent to the plane and keeps the normal component and w.
     */
    private fun mirrorRotation(
        rotation: Quat,
        axis: WorldAxis,
    ): Quat =
        when (axis) {
            WorldAxis.X -> Quat(rotation.x, -rotation.y, -rotation.z, rotation.w)
            WorldAxis.Y -> Quat(-rotation.x, rotation.y, -rotation.z, rotation.w)
            WorldAxis.Z -> Quat(-rotation.x, -rotation.y, rotation.z, rotation.w)
        }.normalized()

    private fun safeScale(value: Float): Float = if (abs(value) < EPSILON) 1f else value

    private const val EPSILON: Float = 1e-6f
    private const val MIN_SCALE: Float = 0.001f

    private val CUBE_CORNERS: List<Vec3> =
        listOf(
            Vec3(-0.5f, -0.5f, -0.5f),
            Vec3(0.5f, -0.5f, -0.5f),
            Vec3(0.5f, 0.5f, -0.5f),
            Vec3(-0.5f, 0.5f, -0.5f),
            Vec3(-0.5f, -0.5f, 0.5f),
            Vec3(0.5f, -0.5f, 0.5f),
            Vec3(0.5f, 0.5f, 0.5f),
            Vec3(-0.5f, 0.5f, 0.5f),
        )
}
