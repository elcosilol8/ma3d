package dev.ma3d.core

import dev.ma3d.ecs.Entity
import dev.ma3d.math.Mat4
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3

/**
 * One node in the scene hierarchy. A node optionally references an ECS [Entity];
 * the hierarchy owns structure and transforms, the ECS owns gameplay components.
 *
 * Invariants enforced here: a node has at most one parent, cycles are rejected,
 * and child order is insertion order (deterministic traversal).
 */
public class SceneNode(
    public val name: String,
    public var localTransform: Transform = Transform.IDENTITY,
    public val entity: Entity? = null,
) {
    init {
        require(name.isNotBlank()) { "SceneNode name must not be blank" }
    }

    public var parent: SceneNode? = null
        private set

    private val mutableChildren: MutableList<SceneNode> = mutableListOf()

    public val children: List<SceneNode>
        get() = mutableChildren.toList()

    public fun addChild(child: SceneNode): SceneNode {
        require(child !== this) { "A SceneNode cannot be its own child" }
        require(child.parent == null) { "SceneNode '${child.name}' already has a parent" }
        var cursor: SceneNode? = this
        while (cursor != null) {
            require(cursor !== child) { "Adding '${child.name}' would create a cycle" }
            cursor = cursor.parent
        }
        child.parent = this
        mutableChildren.add(child)
        return child
    }

    public fun removeChild(child: SceneNode): Boolean {
        if (!mutableChildren.remove(child)) return false
        child.parent = null
        return true
    }

    /** Detaches this node from its parent, if any. Returns true if it had a parent. */
    public fun detach(): Boolean = parent?.removeChild(this) ?: false

    public fun isAncestorOf(other: SceneNode): Boolean {
        var cursor: SceneNode? = other.parent
        while (cursor != null) {
            if (cursor === this) return true
            cursor = cursor.parent
        }
        return false
    }

    /** World transform: root-to-node composition of local transforms. */
    public fun worldTransform(): Transform {
        val chain = mutableListOf<SceneNode>()
        var cursor: SceneNode? = this
        while (cursor != null) {
            chain.add(cursor)
            cursor = cursor.parent
        }
        var result = Transform.IDENTITY
        for (node in chain.asReversed()) {
            result = result.compose(node.localTransform)
        }
        return result
    }

    public fun worldMatrix(): Mat4 = worldTransform().toMatrix()

    public fun worldPosition(): Vec3 = worldTransform().position

    /** Depth-first pre-order traversal, children in insertion order. */
    public fun walk(visitor: (SceneNode, Int) -> Unit) {
        fun recurse(
            node: SceneNode,
            depth: Int,
        ) {
            visitor(node, depth)
            for (child in node.mutableChildren) {
                recurse(child, depth + 1)
            }
        }
        recurse(this, 0)
    }

    public fun findByName(name: String): SceneNode? {
        var found: SceneNode? = null
        walk { node, _ ->
            if (found == null && node.name == name) found = node
        }
        return found
    }

    public fun nodeCount(): Int {
        var count = 0
        walk { _, _ -> count++ }
        return count
    }

    override fun toString(): String = "SceneNode($name, children=${mutableChildren.size})"
}

/** A named scene with a single root node. */
public class Scene(
    public val name: String,
) {
    init {
        require(name.isNotBlank()) { "Scene name must not be blank" }
    }

    public val root: SceneNode = SceneNode(name = "Root")

    public fun nodeCount(): Int = root.nodeCount()
}

/**
 * Fixed-timestep simulation clock. Feed it variable frame durations; it emits a
 * whole number of fixed steps and carries the remainder. The step count for a
 * given sequence of frame durations is exact and reproducible.
 */
public class FixedStepClock(
    public val stepSeconds: Double = 1.0 / 60.0,
    public val maxStepsPerFrame: Int = 5,
) {
    init {
        require(stepSeconds > 0.0) { "stepSeconds must be positive" }
        require(maxStepsPerFrame >= 1) { "maxStepsPerFrame must be >= 1" }
    }

    public var tick: Long = 0L
        private set

    public var accumulatorSeconds: Double = 0.0
        private set

    /** Simulated time elapsed, derived from the tick count (never accumulated float error). */
    public val elapsedSeconds: Double
        get() = tick * stepSeconds

    /** Interpolation factor in [0, 1) between the last step and the next. */
    public val alpha: Double
        get() = accumulatorSeconds / stepSeconds

    /**
     * Advances by [frameSeconds] and returns how many fixed steps the caller must
     * run now. Excess time beyond [maxStepsPerFrame] steps is dropped (spiral-of-
     * death guard) and reported through [droppedSeconds] accumulation.
     */
    public var droppedSeconds: Double = 0.0
        private set

    public fun advance(frameSeconds: Double): Int {
        require(frameSeconds >= 0.0) { "frameSeconds must be >= 0" }
        accumulatorSeconds += frameSeconds
        var steps = 0
        while (accumulatorSeconds >= stepSeconds && steps < maxStepsPerFrame) {
            accumulatorSeconds -= stepSeconds
            steps++
            tick++
        }
        if (accumulatorSeconds >= stepSeconds) {
            droppedSeconds += accumulatorSeconds
            accumulatorSeconds = 0.0
        }
        return steps
    }

    /** Advances exactly one fixed step, ignoring the accumulator. */
    public fun stepOnce() {
        tick++
    }

    public fun reset() {
        tick = 0L
        accumulatorSeconds = 0.0
        droppedSeconds = 0.0
    }
}

/**
 * FNV-1a 64-bit state hasher for deterministic simulation fingerprints.
 * Not cryptographic; it exists so two runs can be compared exactly.
 */
public class StateHasher {
    private var hash: Long = OFFSET_BASIS

    public fun addLong(value: Long): StateHasher {
        var v = value
        repeat(8) {
            addByte((v and 0xFF).toInt())
            v = v ushr 8
        }
        return this
    }

    public fun addInt(value: Int): StateHasher = addLong(value.toLong())

    public fun addFloat(value: Float): StateHasher = addInt(value.toRawBits())

    public fun addDouble(value: Double): StateHasher = addLong(value.toRawBits())

    public fun addBoolean(value: Boolean): StateHasher {
        addByte(if (value) 1 else 0)
        return this
    }

    public fun addString(value: String): StateHasher {
        for (byte in value.encodeToByteArray()) {
            addByte(byte.toInt())
        }
        addByte(0)
        return this
    }

    public fun addVec3(value: Vec3): StateHasher {
        addFloat(value.x)
        addFloat(value.y)
        addFloat(value.z)
        return this
    }

    private fun addByte(byte: Int) {
        hash = hash xor (byte and 0xFF).toLong()
        hash *= PRIME
    }

    public fun result(): Long = hash

    /** Lowercase 16-digit hex of [result], stable across runs and platforms. */
    public fun resultHex(): String = hash.toULong().toString(16).padStart(16, '0')

    public companion object {
        private const val OFFSET_BASIS: Long = -3750763034362895579L
        private const val PRIME: Long = 1099511628211L

        public fun hashOf(block: StateHasher.() -> Unit): String = StateHasher().apply(block).resultHex()
    }
}
