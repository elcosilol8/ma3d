package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue

/*
 * Runtime observability for Rotlang programs: an instruction profiler and
 * line/branch coverage built on the VM trace hook, a type-feedback /
 * inline-cache model of JIT-style specialization, and a generational
 * garbage-collector simulation over an explicit object graph.
 *
 * Honest limits: profiling and coverage re-run the program once with the
 * trace hook (exact for deterministic scripts; host side effects repeat).
 * The specialization and GC pieces are faithful *models* — they implement
 * the state machines and accounting a real JIT/GC would use, but the VM
 * itself remains a bytecode interpreter with host-managed values.
 */

/** Per-function instruction counts from one profiled run. */
public data class FunctionProfile(
    public val name: String,
    public val calls: Int,
    public val selfInstructions: Long,
    public val totalInstructions: Long,
)

/** Per-source-line instruction counts. */
public data class LineProfile(
    public val functionName: String,
    public val line: Int,
    public val instructions: Long,
)

public data class ProfileReport(
    public val result: VmResult,
    public val output: List<String>,
    public val totalInstructions: Long,
    public val functions: List<FunctionProfile>,
    public val lines: List<LineProfile>,
    public val opCounts: Map<Op, Long>,
    public val foldedStacks: Map<String, Long>,
    public val compileErrors: List<ScriptError> = emptyList(),
) {
    /** Hottest functions first, with self/total instruction counts. */
    public fun render(top: Int = 10): String =
        buildString {
            append("total instructions: ").append(totalInstructions).append('\n')
            for (function in functions.sortedByDescending { it.selfInstructions }.take(top)) {
                append(function.name)
                    .append(" calls=")
                    .append(function.calls)
                    .append(" self=")
                    .append(function.selfInstructions)
                    .append(" total=")
                    .append(function.totalInstructions)
                    .append('\n')
            }
            val hottest = lines.maxByOrNull { it.instructions }
            if (hottest != null) {
                append("hottest line: ")
                    .append(hottest.functionName)
                    .append(':')
                    .append(hottest.line)
                    .append(" (")
                    .append(hottest.instructions)
                    .append(" instructions)")
            }
        }
}

public object RotlangProfiler {
    /**
     * Compiles [source], runs the initializer and calls [function] (when
     * given) under the trace hook, aggregating self/total instructions per
     * function, per line, per opcode and per folded call stack.
     */
    public fun profile(
        source: String,
        host: HostRegistry = HostRegistry(),
        function: String? = null,
        arguments: List<RotValue> = emptyList(),
        limits: VmLimits = VmLimits(),
        compileOptions: CompileOptions = CompileOptions(),
    ): ProfileReport {
        val compiled =
            when (val result = Rotlang.compile(source, host, compileOptions)) {
                is CompileResult.Ok -> result.module
                is CompileResult.Failed ->
                    return ProfileReport(
                        result =
                            VmResult.Err(
                                VmError.NotLoaded(result.errors.firstOrNull()?.message ?: "compile failed"),
                                result.errors.firstOrNull()?.span,
                                0,
                            ),
                        output = emptyList(),
                        totalInstructions = 0,
                        functions = emptyList(),
                        lines = emptyList(),
                        opCounts = emptyMap(),
                        foldedStacks = emptyMap(),
                        compileErrors = result.errors,
                    )
            }
        val collector = Collector()
        val vm = RotVm(host, limits) { event -> collector.onEvent(event) }
        val globals = ScriptGlobals(compiled.globals.size)
        val output = mutableListOf<String>()
        var result = vm.runInitializer(compiled, globals, output)
        if (result is VmResult.Ok && function != null) {
            result = vm.call(compiled, function, arguments, globals, output)
        }
        return collector.report(result, output)
    }

    private class Collector {
        private val selfCounts = mutableMapOf<String, Long>()
        private val totalCounts = mutableMapOf<String, Long>()
        private val callCounts = mutableMapOf<String, Int>()
        private val lineCounts = mutableMapOf<Pair<String, Int>, Long>()
        private val opCounts = mutableMapOf<Op, Long>()
        private val foldedStacks = mutableMapOf<String, Long>()
        private val stack = mutableListOf<String>()
        private var total: Long = 0

        fun onEvent(event: TraceEvent) {
            total++
            selfCounts[event.functionName] = (selfCounts[event.functionName] ?: 0) + 1
            opCounts[event.op] = (opCounts[event.op] ?: 0) + 1
            val lineKey = event.functionName to event.span.line
            lineCounts[lineKey] = (lineCounts[lineKey] ?: 0) + 1
            // Reconstruct the call stack from depth transitions
            // (callDepth is the 1-based frame count).
            while (stack.size > event.callDepth) stack.removeAt(stack.lastIndex)
            if (stack.size < event.callDepth) {
                while (stack.size < event.callDepth) stack += event.functionName
                callCounts[event.functionName] = (callCounts[event.functionName] ?: 0) + 1
            } else if (stack.isNotEmpty() && stack.last() != event.functionName) {
                // Tail call or sibling frame at the same depth.
                stack[stack.lastIndex] = event.functionName
                callCounts[event.functionName] = (callCounts[event.functionName] ?: 0) + 1
            }
            for (frame in stack.distinct()) {
                totalCounts[frame] = (totalCounts[frame] ?: 0) + 1
            }
            val folded = stack.joinToString(";")
            foldedStacks[folded] = (foldedStacks[folded] ?: 0) + 1
        }

        fun report(
            result: VmResult,
            output: List<String>,
        ): ProfileReport =
            ProfileReport(
                result = result,
                output = output.toList(),
                totalInstructions = total,
                functions =
                    selfCounts.keys
                        .map { name ->
                            FunctionProfile(
                                name = name,
                                calls = callCounts[name] ?: 0,
                                selfInstructions = selfCounts[name] ?: 0,
                                totalInstructions = totalCounts[name] ?: 0,
                            )
                        }.sortedByDescending { it.selfInstructions },
                lines =
                    lineCounts.entries
                        .map { (key, count) ->
                            LineProfile(key.first, key.second, count)
                        }.sortedByDescending { it.instructions },
                opCounts = opCounts.toMap(),
                foldedStacks = foldedStacks.toMap(),
            )
    }
}

/** Line and branch coverage for one function. */
public data class FunctionCoverage(
    public val name: String,
    public val executableLines: Set<Int>,
    public val coveredLines: Set<Int>,
    public val branchesTotal: Int,
    public val branchesTakenBothWays: Int,
) {
    public val linePercent: Double
        get() =
            if (executableLines.isEmpty()) {
                100.0
            } else {
                coveredLines.size * 100.0 / executableLines.size
            }

    public val uncoveredLines: Set<Int>
        get() = executableLines - coveredLines
}

public data class CoverageReport(
    public val result: VmResult,
    public val output: List<String>,
    public val functions: List<FunctionCoverage>,
    public val compileErrors: List<ScriptError> = emptyList(),
) {
    public val linePercent: Double
        get() {
            val executable = functions.sumOf { it.executableLines.size }
            val covered = functions.sumOf { it.coveredLines.size }
            return if (executable == 0) 100.0 else covered * 100.0 / executable
        }

    public fun render(): String =
        buildString {
            append("line coverage: ").append("%.1f".format(linePercent)).append("%\n")
            for (function in functions) {
                append(function.name)
                    .append(' ')
                    .append("%.1f".format(function.linePercent))
                    .append("% lines")
                if (function.uncoveredLines.isNotEmpty()) {
                    append(" uncovered=").append(function.uncoveredLines.sorted().joinToString(","))
                }
                if (function.branchesTotal > 0) {
                    append(" branches=")
                        .append(function.branchesTakenBothWays)
                        .append('/')
                        .append(function.branchesTotal)
                }
                append('\n')
            }
        }.trimEnd()
}

public object RotlangCoverage {
    /**
     * Runs [source] (initializer plus optional [function] call) and reports
     * which executable lines ran and which conditional branches were taken
     * both ways. Executable lines come from instruction spans, so comments
     * and blank lines never count against coverage.
     */
    public fun measure(
        source: String,
        host: HostRegistry = HostRegistry(),
        function: String? = null,
        arguments: List<RotValue> = emptyList(),
        limits: VmLimits = VmLimits(),
        compileOptions: CompileOptions = CompileOptions(),
    ): CoverageReport {
        val compiled =
            when (val result = Rotlang.compile(source, host, compileOptions)) {
                is CompileResult.Ok -> result.module
                is CompileResult.Failed ->
                    return CoverageReport(
                        result =
                            VmResult.Err(
                                VmError.NotLoaded(result.errors.firstOrNull()?.message ?: "compile failed"),
                                result.errors.firstOrNull()?.span,
                                0,
                            ),
                        output = emptyList(),
                        functions = emptyList(),
                        compileErrors = result.errors,
                    )
            }
        val allFunctions = listOf(compiled.initializer) + compiled.functions
        val byName = allFunctions.associateBy { it.name }
        val coveredLines = mutableMapOf<String, MutableSet<Int>>()
        val branchOutcomes = mutableMapOf<Pair<String, Int>, MutableSet<Boolean>>()
        var previous: TraceEvent? = null
        val vm =
            RotVm(host, limits) { event ->
                coveredLines.getOrPut(event.functionName) { mutableSetOf() } += event.span.line
                val prev = previous
                if (prev != null && prev.functionName == event.functionName) {
                    val prevInstr = byName[prev.functionName]?.code?.getOrNull(prev.instructionIndex)
                    if (prevInstr != null &&
                        (prevInstr.op == Op.JUMP_IF_FALSE || prevInstr.op == Op.JUMP_IF_TRUE)
                    ) {
                        val taken = event.instructionIndex == prevInstr.operand
                        branchOutcomes.getOrPut(prev.functionName to prev.instructionIndex) { mutableSetOf() } += taken
                    }
                }
                previous = event
            }
        val globals = ScriptGlobals(compiled.globals.size)
        val output = mutableListOf<String>()
        var result = vm.runInitializer(compiled, globals, output)
        if (result is VmResult.Ok && function != null) {
            result = vm.call(compiled, function, arguments, globals, output)
        }
        val functions =
            allFunctions.map { compiledFunction ->
                val executable = compiledFunction.code.map { it.span.line }.toSet()
                val branches =
                    compiledFunction.code
                        .withIndex()
                        .filter { it.value.op == Op.JUMP_IF_FALSE || it.value.op == Op.JUMP_IF_TRUE }
                FunctionCoverage(
                    name = compiledFunction.name,
                    executableLines = executable,
                    coveredLines =
                        (coveredLines[compiledFunction.name] ?: emptySet())
                            .intersect(executable),
                    branchesTotal = branches.size,
                    branchesTakenBothWays =
                        branches.count { branch ->
                            (branchOutcomes[compiledFunction.name to branch.index]?.size ?: 0) == 2
                        },
                )
            }
        return CoverageReport(result, output.toList(), functions)
    }
}

/** Inline-cache state of one call/field site, as a JIT would track it. */
public enum class InlineCacheState {
    UNINITIALIZED,
    MONOMORPHIC,
    POLYMORPHIC,
    MEGAMORPHIC,
}

/** A specialization decision for one site: guard type plus fast-path name. */
public data class SpecializationPlan(
    public val site: String,
    public val guardType: String?,
    public val fastPath: String,
    public val state: InlineCacheState,
    public val observations: Int,
    public val deoptimizations: Int,
)

/**
 * Type-feedback collector and specialization planner. Feed it receiver
 * values (or type names) per site; it tracks monomorphic/polymorphic/
 * megamorphic state, decides when a site is hot and stable enough to
 * specialize, and counts deoptimizations when a guard later fails.
 */
public class TypeFeedback(
    public val hotThreshold: Int = 30,
    public val polymorphicLimit: Int = 4,
) {
    private class Site {
        val typeCounts: MutableMap<String, Int> = mutableMapOf()
        var total: Int = 0
        var specializedGuard: String? = null
        var deoptimizations: Int = 0
    }

    private val sites: MutableMap<String, Site> = mutableMapOf()

    public fun record(
        site: String,
        value: RotValue,
    ) {
        recordType(site, value.typeName)
    }

    public fun recordType(
        site: String,
        typeName: String,
    ) {
        val entry = sites.getOrPut(site) { Site() }
        entry.typeCounts[typeName] = (entry.typeCounts[typeName] ?: 0) + 1
        entry.total++
        val guard = entry.specializedGuard
        if (guard != null && guard != typeName) {
            entry.deoptimizations++
            entry.specializedGuard = null
        }
    }

    public fun stateOf(site: String): InlineCacheState {
        val entry = sites[site] ?: return InlineCacheState.UNINITIALIZED
        return when {
            entry.total == 0 -> InlineCacheState.UNINITIALIZED
            entry.typeCounts.size == 1 -> InlineCacheState.MONOMORPHIC
            entry.typeCounts.size <= polymorphicLimit -> InlineCacheState.POLYMORPHIC
            else -> InlineCacheState.MEGAMORPHIC
        }
    }

    public fun observations(site: String): Int = sites[site]?.total ?: 0

    public fun dominantType(site: String): String? = sites[site]?.typeCounts?.maxByOrNull { it.value }?.key

    /**
     * Plans specialization for [site]: a monomorphic hot site gets a type
     * guard and a fast path; polymorphic sites get a small dispatch table;
     * megamorphic or cold sites stay generic. Planning a monomorphic site
     * arms its guard, so later mismatches count as deoptimizations.
     */
    public fun plan(site: String): SpecializationPlan {
        val entry = sites[site]
        val state = stateOf(site)
        val total = entry?.total ?: 0
        val plan =
            when {
                entry == null || total < hotThreshold ->
                    SpecializationPlan(site, null, "generic", state, total, entry?.deoptimizations ?: 0)
                state == InlineCacheState.MONOMORPHIC -> {
                    val guard = entry.typeCounts.keys.single()
                    entry.specializedGuard = guard
                    SpecializationPlan(site, guard, "guarded-$guard", state, total, entry.deoptimizations)
                }
                state == InlineCacheState.POLYMORPHIC -> {
                    val types =
                        entry.typeCounts.keys
                            .sorted()
                            .joinToString("|")
                    SpecializationPlan(site, types, "dispatch-table", state, total, entry.deoptimizations)
                }
                else ->
                    SpecializationPlan(site, null, "generic-megamorphic", state, total, entry.deoptimizations)
            }
        return plan
    }

    public fun plans(): List<SpecializationPlan> = sites.keys.sorted().map { plan(it) }

    public fun totalDeoptimizations(): Int = sites.values.sumOf { it.deoptimizations }
}

/** One simulated heap object. [references] are object ids it points to. */
public data class HeapObject(
    public val id: Int,
    public val sizeBytes: Int,
    public val references: MutableSet<Int> = mutableSetOf(),
    public var generation: Int = 0,
    public var age: Int = 0,
)

public data class GcStats(
    public val minorCollections: Int,
    public val majorCollections: Int,
    public val objectsAllocated: Int,
    public val objectsCollected: Int,
    public val bytesCollected: Long,
    public val objectsPromoted: Int,
    public val liveObjects: Int,
    public val youngObjects: Int,
    public val oldObjects: Int,
    public val liveBytes: Long,
)

/**
 * Generational GC simulation: a young generation collected by minor GCs
 * (survivors age and promote to the old generation), a remembered set fed
 * by a write barrier for old-to-young pointers, and mark-sweep major GCs.
 * Roots are explicit. This models the accounting a real collector would
 * report for script value graphs; it does not manage JVM memory.
 */
public class RotHeapSim(
    public val promotionAge: Int = 2,
) {
    private val objects: MutableMap<Int, HeapObject> = mutableMapOf()
    private val roots: MutableSet<Int> = mutableSetOf()
    private val rememberedSet: MutableSet<Int> = mutableSetOf()
    private var nextId: Int = 1
    private var minorCollections: Int = 0
    private var majorCollections: Int = 0
    private var allocated: Int = 0
    private var collected: Int = 0
    private var bytesCollected: Long = 0
    private var promoted: Int = 0

    public fun allocate(
        sizeBytes: Int = 32,
        references: Set<Int> = emptySet(),
    ): Int {
        require(sizeBytes > 0) { "Object size must be positive" }
        val id = nextId++
        objects[id] = HeapObject(id, sizeBytes, references.toMutableSet())
        allocated++
        return id
    }

    /**
     * Allocates a [RotValue] tree as heap objects (containers reference
     * their children) and returns the root object id. Scalars are one
     * object each; shared subvalues are duplicated, as in the value model.
     */
    public fun allocateValue(value: RotValue): Int =
        when (value) {
            is RotValue.ListValue -> {
                val children = value.values.map { allocateValue(it) }
                allocate(32 + children.size * 8, children.toSet())
            }
            is RotValue.MapValue -> {
                val children = value.entries.values.map { allocateValue(it) }
                allocate(48 + children.size * 16, children.toSet())
            }
            is RotValue.FunctionValue -> {
                val children = value.captures.map { allocateValue(it) }
                allocate(40 + children.size * 8, children.toSet())
            }
            is RotValue.StringValue -> allocate(24 + value.value.length * 2)
            else -> allocate(16)
        }

    public fun addRoot(id: Int) {
        require(id in objects) { "Unknown object $id" }
        roots += id
    }

    public fun removeRoot(id: Int) {
        roots -= id
    }

    public fun roots(): Set<Int> = roots.toSet()

    public fun objectOrNull(id: Int): HeapObject? = objects[id]

    public fun liveObjectIds(): Set<Int> = objects.keys.toSet()

    /** Stores a reference, applying the write barrier for old-to-young edges. */
    public fun storeReference(
        fromId: Int,
        toId: Int,
    ) {
        val from = objects[fromId] ?: throw IllegalArgumentException("Unknown object $fromId")
        val to = objects[toId] ?: throw IllegalArgumentException("Unknown object $toId")
        from.references += toId
        if (from.generation > 0 && to.generation == 0) rememberedSet += fromId
    }

    public fun rememberedSetSize(): Int = rememberedSet.size

    /**
     * Minor collection: marks young objects reachable from roots and from
     * the remembered set, collects the rest, ages survivors and promotes
     * those reaching [promotionAge]. Old objects are never collected here.
     */
    public fun minorGc(): GcStats {
        minorCollections++
        val liveYoung = mutableSetOf<Int>()
        val work = ArrayDeque<Int>()

        fun seed(id: Int) {
            val obj = objects[id] ?: return
            if (obj.generation == 0 && liveYoung.add(id)) work.addLast(id)
        }
        roots.forEach { seed(it) }
        for (oldId in rememberedSet) {
            objects[oldId]?.references?.forEach { seed(it) }
        }
        while (work.isNotEmpty()) {
            val current = objects[work.removeFirst()] ?: continue
            current.references.forEach { seed(it) }
        }
        val dead = objects.values.filter { it.generation == 0 && it.id !in liveYoung }
        for (obj in dead) {
            objects.remove(obj.id)
            collected++
            bytesCollected += obj.sizeBytes
        }
        for (id in liveYoung) {
            val obj = objects[id] ?: continue
            obj.age++
            if (obj.age >= promotionAge) {
                obj.generation = 1
                promoted++
            }
        }
        rememberedSet.removeAll { oldId ->
            val obj = objects[oldId]
            obj == null || obj.references.none { ref -> objects[ref]?.generation == 0 }
        }
        return stats()
    }

    /** Major collection: full mark from roots, sweep everything unreachable. */
    public fun majorGc(): GcStats {
        majorCollections++
        val live = mutableSetOf<Int>()
        val work = ArrayDeque<Int>()
        for (root in roots) {
            if (root in objects && live.add(root)) work.addLast(root)
        }
        while (work.isNotEmpty()) {
            val current = objects[work.removeFirst()] ?: continue
            for (reference in current.references) {
                if (reference in objects && live.add(reference)) work.addLast(reference)
            }
        }
        val dead = objects.keys.filter { it !in live }
        for (id in dead) {
            val obj = objects.remove(id) ?: continue
            collected++
            bytesCollected += obj.sizeBytes
        }
        rememberedSet.retainAll(live)
        return stats()
    }

    public fun stats(): GcStats =
        GcStats(
            minorCollections = minorCollections,
            majorCollections = majorCollections,
            objectsAllocated = allocated,
            objectsCollected = collected,
            bytesCollected = bytesCollected,
            objectsPromoted = promoted,
            liveObjects = objects.size,
            youngObjects = objects.values.count { it.generation == 0 },
            oldObjects = objects.values.count { it.generation > 0 },
            liveBytes = objects.values.sumOf { it.sizeBytes.toLong() },
        )
}

/** A breakpoint that only stops when [condition] evaluates true at the stop. */
public data class ConditionalBreakpoint(
    public val line: Int,
    public val condition: String,
) {
    init {
        require(line >= 1) { "Breakpoint line is 1-based" }
        require(condition.isNotBlank()) { "Condition must not be blank" }
    }
}

/**
 * Navigation over a recorded debug run: step into/over/out by call depth,
 * and conditional-breakpoint filtering using the session's own expression
 * evaluator, so conditions see the stop's locals and globals.
 */
public object RotlangDebugNavigation {
    /** Next recorded step regardless of depth (step into). */
    public fun stepInto(
        run: RotlangDebugSession.RunResult,
        current: RotlangDebugSession.Stop,
    ): RotlangDebugSession.Stop? = run.steps.getOrNull(current.index + 1)

    /** Next step at the same or shallower depth (step over calls). */
    public fun stepOver(
        run: RotlangDebugSession.RunResult,
        current: RotlangDebugSession.Stop,
    ): RotlangDebugSession.Stop? = run.steps.drop(current.index + 1).firstOrNull { it.callDepth <= current.callDepth }

    /** Next step at a strictly shallower depth (step out of the current call). */
    public fun stepOut(
        run: RotlangDebugSession.RunResult,
        current: RotlangDebugSession.Stop,
    ): RotlangDebugSession.Stop? = run.steps.drop(current.index + 1).firstOrNull { it.callDepth < current.callDepth }

    /** Previous step at the same or shallower depth. */
    public fun stepBackOver(
        run: RotlangDebugSession.RunResult,
        current: RotlangDebugSession.Stop,
    ): RotlangDebugSession.Stop? = run.steps.take(current.index).lastOrNull { it.callDepth <= current.callDepth }

    /**
     * Stops where any conditional breakpoint's line matches and its
     * condition holds. Conditions that fail to evaluate never stop, and
     * their errors are collected in the second component.
     */
    public fun conditionalStops(
        session: RotlangDebugSession,
        run: RotlangDebugSession.RunResult,
        breakpoints: List<ConditionalBreakpoint>,
    ): Pair<List<RotlangDebugSession.Stop>, List<String>> {
        val stops = mutableListOf<RotlangDebugSession.Stop>()
        val errors = mutableListOf<String>()
        for (step in run.steps) {
            for (breakpoint in breakpoints) {
                if (step.line != breakpoint.line) continue
                when (val result = session.evaluate(breakpoint.condition, step)) {
                    is RotlangDebugSession.RotResult2.Ok -> {
                        val value = result.value
                        if (value is RotValue.BoolValue && value.value) {
                            stops += step
                        } else if (value !is RotValue.BoolValue) {
                            errors += "Condition '${breakpoint.condition}' at line " +
                                "${breakpoint.line} is not Bool"
                        }
                    }
                    is RotlangDebugSession.RotResult2.Err ->
                        errors += "Condition '${breakpoint.condition}' at line " +
                            "${breakpoint.line}: ${result.message}"
                }
            }
        }
        return stops.distinctBy { it.index } to errors.distinct()
    }

    /** First conditional stop strictly after [current], for "continue". */
    public fun continueToConditional(
        session: RotlangDebugSession,
        run: RotlangDebugSession.RunResult,
        breakpoints: List<ConditionalBreakpoint>,
        current: RotlangDebugSession.Stop,
    ): RotlangDebugSession.Stop? = conditionalStops(session, run, breakpoints).first.firstOrNull { it.index > current.index }
}
