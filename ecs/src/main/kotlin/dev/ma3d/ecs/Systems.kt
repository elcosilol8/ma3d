package dev.ma3d.ecs

/**
 * System scheduling: named systems grouped into phases, ordered by explicit
 * dependencies (topological sort), with fixed-timestep accumulation and
 * per-system enable/disable and timing statistics.
 *
 * Determinism: within a phase, systems without dependencies run in
 * registration order; the topological sort is stable. No wall clock is read
 * for scheduling (timing stats use caller-supplied measurements only when
 * the caller opts in via [SystemScheduler.recordDuration]).
 */

public enum class SystemPhase {
    /** Input sampling, command buffers playback. */
    INPUT,

    /** Fixed-step simulation (physics, gameplay logic). */
    SIMULATION,

    /** Post-simulation: animation, transforms, culling prep. */
    POST_SIMULATION,

    /** Render submission / presentation. */
    PRESENTATION,
}

public class EcsSystem(
    public val name: String,
    public val phase: SystemPhase = SystemPhase.SIMULATION,
    public val dependencies: List<String> = emptyList(),
    public val run: (World, Float) -> Unit,
) {
    public var enabled: Boolean = true

    public var runCount: Long = 0L
        internal set

    /** Accumulated caller-measured duration in nanoseconds. */
    public var totalDurationNanos: Long = 0L
        internal set

    init {
        require(name.isNotBlank()) { "system name must not be blank" }
    }

    public fun averageDurationNanos(): Double = if (runCount == 0L) 0.0 else totalDurationNanos.toDouble() / runCount
}

public class SystemScheduler {
    private val systems: MutableList<EcsSystem> = mutableListOf()
    private var orderedCache: List<EcsSystem>? = null

    public fun register(system: EcsSystem): EcsSystem {
        require(systems.none { it.name == system.name }) {
            "duplicate system name: ${system.name}"
        }
        systems.add(system)
        orderedCache = null
        return system
    }

    public fun register(
        name: String,
        phase: SystemPhase = SystemPhase.SIMULATION,
        dependencies: List<String> = emptyList(),
        run: (World, Float) -> Unit,
    ): EcsSystem = register(EcsSystem(name, phase, dependencies, run))

    public fun unregister(name: String): Boolean {
        val removed = systems.removeAll { it.name == name }
        if (removed) orderedCache = null
        return removed
    }

    public fun system(name: String): EcsSystem =
        systems.firstOrNull { it.name == name }
            ?: throw IllegalArgumentException("unknown system: $name")

    public fun setEnabled(
        name: String,
        enabled: Boolean,
    ) {
        system(name).enabled = enabled
    }

    public fun systemNames(): List<String> = systems.map { it.name }

    /**
     * Execution order: phases in enum order; inside a phase, stable
     * topological order by dependencies (dependencies must be in the same
     * or an earlier phase). Cycles and unknown dependencies are errors.
     */
    public fun executionOrder(): List<EcsSystem> {
        orderedCache?.let { return it }
        val byName = systems.associateBy { it.name }
        for (system in systems) {
            for (dependency in system.dependencies) {
                val dep =
                    byName[dependency]
                        ?: throw IllegalArgumentException(
                            "system '${system.name}' depends on unknown '$dependency'",
                        )
                require(dep.phase.ordinal <= system.phase.ordinal) {
                    "system '${system.name}' (${system.phase}) depends on " +
                        "'$dependency' in later phase ${dep.phase}"
                }
            }
        }
        val result = mutableListOf<EcsSystem>()
        for (phase in SystemPhase.entries) {
            val inPhase = systems.filter { it.phase == phase }
            result.addAll(topologicalSort(inPhase))
        }
        orderedCache = result
        return result
    }

    private fun topologicalSort(inPhase: List<EcsSystem>): List<EcsSystem> {
        val namesInPhase = inPhase.map { it.name }.toSet()
        val visited = mutableSetOf<String>()
        val visiting = mutableSetOf<String>()
        val result = mutableListOf<EcsSystem>()
        val byName = inPhase.associateBy { it.name }

        fun visit(system: EcsSystem) {
            if (system.name in visited) return
            check(system.name !in visiting) {
                "dependency cycle involving system '${system.name}'"
            }
            visiting.add(system.name)
            for (dependency in system.dependencies) {
                if (dependency in namesInPhase) {
                    visit(byName.getValue(dependency))
                }
            }
            visiting.remove(system.name)
            visited.add(system.name)
            result.add(system)
        }
        for (system in inPhase) visit(system)
        return result
    }

    /** Runs every enabled system once, in execution order. */
    public fun run(
        world: World,
        dt: Float,
    ) {
        require(dt.isFinite() && dt >= 0f) { "dt must be >= 0, got $dt" }
        for (system in executionOrder()) {
            if (!system.enabled) continue
            system.run(world, dt)
            system.runCount++
        }
    }

    /** Runs only one phase (e.g. fixed-step simulation inside an accumulator). */
    public fun runPhase(
        world: World,
        phase: SystemPhase,
        dt: Float,
    ) {
        require(dt.isFinite() && dt >= 0f) { "dt must be >= 0, got $dt" }
        for (system in executionOrder()) {
            if (system.phase != phase || !system.enabled) continue
            system.run(world, dt)
            system.runCount++
        }
    }

    public fun recordDuration(
        systemName: String,
        durationNanos: Long,
    ) {
        require(durationNanos >= 0) { "duration must be >= 0" }
        system(systemName).totalDurationNanos += durationNanos
    }

    /** Human-readable schedule for tools/logs. */
    public fun describe(): String =
        executionOrder().joinToString("\n") { system ->
            val deps =
                if (system.dependencies.isEmpty()) {
                    ""
                } else {
                    " after ${system.dependencies.joinToString(", ")}"
                }
            "${system.phase}: ${system.name}$deps" +
                if (system.enabled) "" else " (disabled)"
        }
}

/**
 * Fixed-timestep driver: accumulates frame dt and runs the simulation phase
 * in fixed steps, with a spiral-of-death cap. Interpolation alpha is
 * exposed for render smoothing.
 */
public class FixedStepDriver(
    public val scheduler: SystemScheduler,
    public val fixedDt: Float = 1f / 60f,
    public val maxStepsPerFrame: Int = 5,
) {
    private var accumulator: Float = 0f

    public var totalSteps: Long = 0L
        private set

    public var droppedTime: Float = 0f
        private set

    init {
        require(fixedDt.isFinite() && fixedDt > 0f) { "fixedDt must be > 0, got $fixedDt" }
        require(maxStepsPerFrame > 0) { "maxStepsPerFrame must be > 0" }
    }

    /** Interpolation factor in [0, 1) toward the next fixed step. */
    public val alpha: Float get() = accumulator / fixedDt

    /**
     * Advances by [frameDt]: INPUT once, SIMULATION per fixed step,
     * POST_SIMULATION and PRESENTATION once. Returns fixed steps run.
     */
    public fun advance(
        world: World,
        frameDt: Float,
    ): Int {
        require(frameDt.isFinite() && frameDt >= 0f) {
            "frameDt must be >= 0, got $frameDt"
        }
        scheduler.runPhase(world, SystemPhase.INPUT, frameDt)
        accumulator += frameDt
        var steps = 0
        while (accumulator >= fixedDt - EPSILON && steps < maxStepsPerFrame) {
            scheduler.runPhase(world, SystemPhase.SIMULATION, fixedDt)
            accumulator -= fixedDt
            steps++
            totalSteps++
        }
        if (accumulator < 0f) accumulator = 0f
        if (steps == maxStepsPerFrame && accumulator >= fixedDt) {
            droppedTime += accumulator
            accumulator = 0f
        }
        scheduler.runPhase(world, SystemPhase.POST_SIMULATION, frameDt)
        scheduler.runPhase(world, SystemPhase.PRESENTATION, frameDt)
        return steps
    }

    public fun reset() {
        accumulator = 0f
        totalSteps = 0
        droppedTime = 0f
    }

    private companion object {
        private const val EPSILON: Float = 1e-6f
    }
}
