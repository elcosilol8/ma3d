package dev.ma3d.ecs

import kotlin.reflect.KClass

/**
 * System graph with read/write access declarations.
 *
 * [SystemScheduler] orders by explicit dependencies; this graph additionally
 * derives ordering and parallelism from declared component access: two
 * systems conflict when one writes a component the other reads or writes.
 * From that it computes topological order, parallel batches (systems that
 * may run concurrently), and the conflict report a tools UI needs to explain
 * *why* two systems cannot overlap. Explicit `after`/`before` edges combine
 * with access-derived constraints; cycles are reported with their path.
 */

public enum class AccessKind {
    READ,
    WRITE,
}

public class SystemNode(
    public val name: String,
    public val phase: SystemPhase,
    public val reads: Set<KClass<*>>,
    public val writes: Set<KClass<*>>,
    public val after: Set<String>,
    public val before: Set<String>,
    public val run: (World, Float) -> Unit,
) {
    init {
        require(name.isNotBlank()) { "system name must not be blank" }
    }

    /** Component types this system conflicts on with [other], sorted by name. */
    public fun conflictsWith(other: SystemNode): List<KClass<*>> {
        val mine = writes intersect (other.reads + other.writes)
        val theirs = other.writes intersect (reads + writes)
        return (mine + theirs).sortedBy { it.qualifiedName ?: it.simpleName ?: "" }
    }
}

public class SystemGraphException(
    message: String,
) : Exception(message)

public class SystemGraph private constructor(
    public val systems: List<SystemNode>,
) {
    private val byName: Map<String, SystemNode> = systems.associateBy { it.name }
    private val edges: Map<String, Set<String>> = computeEdges()

    public fun system(name: String): SystemNode = byName[name] ?: throw IllegalArgumentException("unknown system $name")

    /** Direct successors: systems that must run after [name]. */
    public fun successorsOf(name: String): List<String> = (edges[name] ?: throw IllegalArgumentException("unknown system $name")).sorted()

    /**
     * Deterministic execution order: phases in enum order; within a phase,
     * topological order over explicit + access-derived edges, ties broken by
     * registration order. Access edges only order systems that would
     * otherwise be unordered, preserving registration intent.
     */
    public fun executionOrder(): List<SystemNode> {
        val result = mutableListOf<SystemNode>()
        for (phase in SystemPhase.entries) {
            val inPhase = systems.filter { it.phase == phase }
            result.addAll(topological(inPhase))
        }
        return result
    }

    /**
     * Parallel batches within each phase: batch k contains systems whose
     * predecessors all lie in earlier batches. Systems inside a batch have
     * no ordering constraints between them and may run concurrently.
     */
    public fun parallelBatches(): List<List<SystemNode>> {
        val batches = mutableListOf<List<SystemNode>>()
        for (phase in SystemPhase.entries) {
            val inPhase = systems.filter { it.phase == phase }
            if (inPhase.isEmpty()) continue
            val names = inPhase.map { it.name }.toSet()
            val level = mutableMapOf<String, Int>()
            for (node in topological(inPhase)) {
                val predecessors = inPhase.filter { node.name in edges.getValue(it.name) && it.name in names }
                level[node.name] =
                    if (predecessors.isEmpty()) {
                        0
                    } else {
                        predecessors.maxOf { level.getValue(it.name) } + 1
                    }
            }
            val maxLevel = level.values.max()
            for (batchLevel in 0..maxLevel) {
                batches.add(inPhase.filter { level[it.name] == batchLevel })
            }
        }
        return batches
    }

    /** Every conflicting pair with the component types they conflict on. */
    public fun conflictReport(): List<Triple<String, String, List<KClass<*>>>> {
        val report = mutableListOf<Triple<String, String, List<KClass<*>>>>()
        for (i in systems.indices) {
            for (j in i + 1 until systems.size) {
                val conflicts = systems[i].conflictsWith(systems[j])
                if (conflicts.isNotEmpty()) {
                    report.add(Triple(systems[i].name, systems[j].name, conflicts))
                }
            }
        }
        return report
    }

    /** Runs every system in [executionOrder]; returns names in run order. */
    public fun run(
        world: World,
        deltaSeconds: Float,
        enabled: (String) -> Boolean = { true },
    ): List<String> {
        val ran = mutableListOf<String>()
        for (node in executionOrder()) {
            if (!enabled(node.name)) continue
            node.run(world, deltaSeconds)
            ran.add(node.name)
        }
        return ran
    }

    /**
     * Runs batch by batch; inside a batch, systems run through [batchRunner]
     * (the caller supplies parallelism, e.g. a job graph). Batches are a
     * barrier: batch k+1 starts only after batch k fully finished.
     */
    public fun runBatched(
        world: World,
        deltaSeconds: Float,
        batchRunner: (List<SystemNode>, (SystemNode) -> Unit) -> Unit,
    ): List<String> {
        val ran = mutableListOf<String>()
        for (batch in parallelBatches()) {
            batchRunner(batch) { node ->
                node.run(world, deltaSeconds)
                synchronized(ran) { ran.add(node.name) }
            }
        }
        return ran
    }

    private fun computeEdges(): Map<String, Set<String>> {
        val result = systems.associate { it.name to mutableSetOf<String>() }
        // Explicit edges.
        for (node in systems) {
            for (dependency in node.after) {
                val dep =
                    byName[dependency]
                        ?: throw SystemGraphException("system '${node.name}' is after unknown '$dependency'")
                require(dep.phase.ordinal <= node.phase.ordinal) {
                    "system '${node.name}' (${node.phase}) is after '$dependency' in later phase ${dep.phase}"
                }
                result.getValue(dependency).add(node.name)
            }
            for (successor in node.before) {
                byName[successor]
                    ?: throw SystemGraphException("system '${node.name}' is before unknown '$successor'")
                result.getValue(node.name).add(successor)
            }
        }
        // Access-derived edges within a phase, in registration order: a later
        // system that conflicts with an earlier one runs after it, unless an
        // explicit path already orders them the other way.
        for (phase in SystemPhase.entries) {
            val inPhase = systems.filter { it.phase == phase }
            for (i in inPhase.indices) {
                for (j in i + 1 until inPhase.size) {
                    val earlier = inPhase[i]
                    val later = inPhase[j]
                    if (earlier.conflictsWith(later).isEmpty()) continue
                    if (reaches(result, later.name, earlier.name)) continue
                    result.getValue(earlier.name).add(later.name)
                }
            }
        }
        findCycle(result)?.let { cycle ->
            throw SystemGraphException("system graph cycle: ${cycle.joinToString(" -> ")}")
        }
        return result
    }

    private fun reaches(
        edges: Map<String, Set<String>>,
        from: String,
        target: String,
    ): Boolean {
        val seen = mutableSetOf<String>()
        val stack = ArrayDeque<String>()
        stack.add(from)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            if (current == target) return true
            if (seen.add(current)) stack.addAll(edges[current].orEmpty())
        }
        return false
    }

    private fun findCycle(edges: Map<String, Set<String>>): List<String>? {
        val state = mutableMapOf<String, Int>()
        val stack = mutableListOf<String>()

        fun visit(name: String): List<String>? {
            state[name] = 1
            stack.add(name)
            for (next in edges[name].orEmpty().sorted()) {
                when (state[next] ?: 0) {
                    1 -> return stack.subList(stack.indexOf(next), stack.size).toList() + next
                    0 -> visit(next)?.let { return it }
                }
            }
            stack.removeAt(stack.size - 1)
            state[name] = 2
            return null
        }
        for (node in systems) {
            if ((state[node.name] ?: 0) == 0) {
                visit(node.name)?.let { return it }
            }
        }
        return null
    }

    private fun topological(inPhase: List<SystemNode>): List<SystemNode> {
        val names = inPhase.map { it.name }.toSet()
        val registrationIndex = inPhase.withIndex().associate { it.value.name to it.index }
        val inDegree = inPhase.associate { it.name to 0 }.toMutableMap()
        for (node in inPhase) {
            for (successor in edges.getValue(node.name)) {
                if (successor in names) inDegree[successor] = inDegree.getValue(successor) + 1
            }
        }
        val ready = inPhase.filter { inDegree[it.name] == 0 }.toMutableList()
        val order = mutableListOf<SystemNode>()
        while (ready.isNotEmpty()) {
            ready.sortBy { registrationIndex.getValue(it.name) }
            val next = ready.removeAt(0)
            order.add(next)
            for (successor in edges.getValue(next.name)) {
                if (successor !in names) continue
                val degree = inDegree.getValue(successor) - 1
                inDegree[successor] = degree
                if (degree == 0) ready.add(byName.getValue(successor))
            }
        }
        check(order.size == inPhase.size) { "system graph cycle in phase" }
        return order
    }

    public class Builder {
        private val systems: MutableList<SystemNode> = mutableListOf()

        public fun add(
            name: String,
            phase: SystemPhase = SystemPhase.SIMULATION,
            reads: Set<KClass<*>> = emptySet(),
            writes: Set<KClass<*>> = emptySet(),
            after: Set<String> = emptySet(),
            before: Set<String> = emptySet(),
            run: (World, Float) -> Unit,
        ): Builder {
            systems.add(SystemNode(name, phase, reads, writes, after, before, run))
            return this
        }

        public fun build(): SystemGraph {
            val names = systems.map { it.name }
            require(names.size == names.toSet().size) { "duplicate system names" }
            return SystemGraph(systems.toList())
        }
    }

    public companion object {
        public fun builder(): Builder = Builder()
    }
}
