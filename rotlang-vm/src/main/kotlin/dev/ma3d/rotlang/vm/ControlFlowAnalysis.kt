package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.RotValue

/*
 * Compiler analyses layered over the existing AST and bytecode, used by
 * tooling and by future optimization passes:
 *
 * - [ControlFlowGraph]: basic blocks, dominators, natural loops and local
 *   liveness for a compiled function (the SSA-like substrate: block
 *   structure plus use/def chains per local slot).
 * - [MatchAnalysis]: exhaustiveness and redundancy of `match` branches.
 *
 * Honest limit: these analyses are available to hosts and tooling but are
 * not yet wired into the default compile pipeline; the existing checker and
 * optimizer keep their behaviour.
 */

/** One basic block: a maximal straight-line instruction range `[start, end)`. */
public data class BasicBlock(
    public val id: Int,
    public val start: Int,
    public val end: Int,
    public val successors: List<Int>,
    public val predecessors: List<Int>,
) {
    public val size: Int
        get() = end - start
}

/** A natural loop found from a back edge: header block plus member blocks. */
public data class NaturalLoop(
    public val header: Int,
    public val blocks: Set<Int>,
)

/**
 * Control-flow graph of one [CompiledFunction]. Jump and handler targets
 * start blocks; instructions after jumps, returns and throws do too.
 * Exception handlers are edges from `SETUP_HANDLER` to the handler block.
 */
public class ControlFlowGraph private constructor(
    public val functionName: String,
    public val blocks: List<BasicBlock>,
    private val function: CompiledFunction,
) {
    /** Block containing instruction [index], or null when out of range. */
    public fun blockOf(index: Int): BasicBlock? = blocks.firstOrNull { index in it.start until it.end }

    /** Blocks not reachable from the entry block. */
    public fun unreachableBlocks(): List<Int> {
        val reached = mutableSetOf<Int>()
        val work = ArrayDeque<Int>()
        if (blocks.isNotEmpty()) {
            reached += 0
            work.addLast(0)
        }
        while (work.isNotEmpty()) {
            val block = blocks[work.removeFirst()]
            for (successor in block.successors) {
                if (reached.add(successor)) work.addLast(successor)
            }
        }
        return blocks.map { it.id }.filter { it !in reached }
    }

    /**
     * Dominator sets per block (iterative bitset algorithm over reachable
     * blocks). Block A dominates B when every path from entry to B goes
     * through A. Unreachable blocks dominate only themselves.
     */
    public fun dominators(): List<Set<Int>> {
        val count = blocks.size
        val unreachable = unreachableBlocks().toSet()
        val dominators =
            Array(count) { id ->
                if (id == 0 || id in unreachable) {
                    mutableSetOf(id)
                } else {
                    (0 until count).filter { it !in unreachable }.toMutableSet()
                }
            }
        var changed = true
        while (changed) {
            changed = false
            for (block in blocks) {
                if (block.id == 0 || block.id in unreachable) continue
                val reachablePredecessors = block.predecessors.filter { it !in unreachable }
                if (reachablePredecessors.isEmpty()) continue
                var intersection: MutableSet<Int>? = null
                for (predecessor in reachablePredecessors) {
                    intersection =
                        if (intersection == null) {
                            dominators[predecessor].toMutableSet()
                        } else {
                            intersection.intersect(dominators[predecessor]).toMutableSet()
                        }
                }
                val updated = (intersection ?: mutableSetOf()).apply { add(block.id) }
                if (updated != dominators[block.id]) {
                    dominators[block.id] = updated
                    changed = true
                }
            }
        }
        return dominators.map { it.toSet() }
    }

    /** Immediate dominator per block; -1 for entry and unreachable blocks. */
    public fun immediateDominators(): List<Int> {
        val dominators = dominators()
        return blocks.map { block ->
            val strict = dominators[block.id] - block.id
            strict.maxByOrNull { dominators[it].size } ?: -1
        }
    }

    /** Natural loops: one per back edge (edge to a dominating block). */
    @Suppress("CyclomaticComplexMethod", "NestedBlockDepth") // back-edge walk; cf. detekt baseline convention
    public fun naturalLoops(): List<NaturalLoop> {
        val dominators = dominators()
        val loops = mutableListOf<NaturalLoop>()
        for (block in blocks) {
            for (successor in block.successors) {
                if (successor in dominators[block.id]) {
                    val members = mutableSetOf(successor, block.id)
                    val work = ArrayDeque<Int>()
                    if (block.id != successor) work.addLast(block.id)
                    while (work.isNotEmpty()) {
                        val current = work.removeFirst()
                        for (predecessor in blocks[current].predecessors) {
                            if (members.add(predecessor)) work.addLast(predecessor)
                        }
                    }
                    loops += NaturalLoop(successor, members)
                }
            }
        }
        return loops.distinctBy { it.header to it.blocks }
    }

    /**
     * Live local slots at each block entry (backward dataflow). A slot is
     * live when some path from the block reads it before rewriting it.
     * Parameters count as defined at entry.
     */
    public fun liveLocalsAtBlockEntry(): List<Set<Int>> {
        val count = blocks.size
        val liveIn = Array(count) { mutableSetOf<Int>() }
        val liveOut = Array(count) { mutableSetOf<Int>() }
        var changed = true
        while (changed) {
            changed = false
            for (block in blocks.asReversed()) {
                val newOut = mutableSetOf<Int>()
                for (successor in block.successors) newOut += liveIn[successor]
                val newIn = newOut.toMutableSet()
                for (index in block.end - 1 downTo block.start) {
                    val instr = function.code[index]
                    when (instr.op) {
                        Op.STORE_LOCAL -> newIn.remove(instr.operand)
                        Op.LOAD_LOCAL -> newIn.add(instr.operand)
                        else -> Unit
                    }
                }
                if (newIn != liveIn[block.id] || newOut != liveOut[block.id]) {
                    liveIn[block.id] = newIn
                    liveOut[block.id] = newOut
                    changed = true
                }
            }
        }
        return liveIn.map { it.toSet() }
    }

    /** Use/def summary per local slot: instruction indices that read/write it. */
    public fun localUseDef(): Map<Int, Pair<List<Int>, List<Int>>> {
        val uses = mutableMapOf<Int, MutableList<Int>>()
        val defs = mutableMapOf<Int, MutableList<Int>>()
        function.code.forEachIndexed { index, instr ->
            when (instr.op) {
                Op.LOAD_LOCAL -> uses.getOrPut(instr.operand) { mutableListOf() } += index
                Op.STORE_LOCAL -> defs.getOrPut(instr.operand) { mutableListOf() } += index
                else -> Unit
            }
        }
        val slots = uses.keys + defs.keys
        return slots.associateWith { slot ->
            (uses[slot] ?: emptyList()) to (defs[slot] ?: emptyList())
        }
    }

    public companion object {
        @Suppress("CyclomaticComplexMethod") // exhaustive dispatch; cf. detekt baseline entries for Checker
        public fun of(function: CompiledFunction): ControlFlowGraph {
            val code = function.code
            if (code.isEmpty()) return ControlFlowGraph(function.name, emptyList(), function)
            val leaders = sortedSetOf(0)
            code.forEachIndexed { index, instr ->
                when (instr.op) {
                    Op.JUMP, Op.JUMP_IF_FALSE, Op.JUMP_IF_TRUE, Op.SETUP_HANDLER -> {
                        if (instr.operand in code.indices) leaders += instr.operand
                        if (index + 1 in code.indices) leaders += index + 1
                    }
                    Op.RETURN, Op.THROW, Op.TAIL_CALL -> {
                        if (index + 1 in code.indices) leaders += index + 1
                    }
                    else -> Unit
                }
            }
            val starts = leaders.toList()
            val blockIdByStart = starts.withIndex().associate { (id, start) -> start to id }

            fun blockIdOfInstruction(index: Int): Int? = starts.lastOrNull { it <= index }?.let { blockIdByStart[it] }
            val successorSets = Array(starts.size) { sortedSetOf<Int>() }
            starts.forEachIndexed { id, start ->
                val end = starts.getOrNull(id + 1) ?: code.size
                val last = code[end - 1]
                val fallthrough = if (id + 1 < starts.size) id + 1 else null
                when (last.op) {
                    Op.JUMP -> blockIdOfInstruction(last.operand)?.let { successorSets[id] += it }
                    Op.JUMP_IF_FALSE, Op.JUMP_IF_TRUE -> {
                        blockIdOfInstruction(last.operand)?.let { successorSets[id] += it }
                        fallthrough?.let { successorSets[id] += it }
                    }
                    Op.RETURN, Op.THROW, Op.TAIL_CALL -> Unit
                    else -> fallthrough?.let { successorSets[id] += it }
                }
                // Handler edges: SETUP_HANDLER anywhere in the block.
                for (index in start until end) {
                    val instr = code[index]
                    if (instr.op == Op.SETUP_HANDLER) {
                        blockIdOfInstruction(instr.operand)?.let { successorSets[id] += it }
                    }
                }
            }
            val predecessorSets = Array(starts.size) { sortedSetOf<Int>() }
            successorSets.forEachIndexed { id, successors ->
                for (successor in successors) predecessorSets[successor] += id
            }
            val blocks =
                starts.mapIndexed { id, start ->
                    BasicBlock(
                        id = id,
                        start = start,
                        end = starts.getOrNull(id + 1) ?: code.size,
                        successors = successorSets[id].toList(),
                        predecessors = predecessorSets[id].toList(),
                    )
                }
            return ControlFlowGraph(function.name, blocks, function)
        }
    }
}

/** Result of analysing one `match`: coverage plus per-branch redundancy. */
public data class MatchReport(
    public val exhaustive: Boolean,
    public val missing: List<String>,
    public val redundantBranches: List<Int>,
)

public object MatchAnalysis {
    /**
     * Analyses branch coverage. Guarded branches never contribute coverage
     * (the guard may fail). When [subjectType] is a union, type patterns must
     * cover every member; when it is Bool, both literals must appear; when
     * it is nullable, a Null pattern plus coverage of the inner type is
     * needed. Integer literal/range patterns are checked for interval gaps
     * only when [subjectType] is Int and no catch-all exists, in which case
     * the uncovered intervals are reported in [MatchReport.missing].
     */
    @Suppress("CyclomaticComplexMethod") // exhaustive dispatch; cf. detekt baseline entries for Checker
    public fun analyze(
        branches: List<Expr.MatchBranch>,
        subjectType: TypeExpr? = null,
    ): MatchReport {
        val redundant = mutableListOf<Int>()
        var catchAllSeen = false
        var boolTrue = false
        var boolFalse = false
        var nullCovered = false
        val coveredTypes = mutableSetOf<String>()
        val intIntervals = mutableListOf<LongRange>()
        branches.forEachIndexed { index, branch ->
            if (catchAllSeen) {
                redundant += index
                return@forEachIndexed
            }
            val pattern = branch.pattern
            val coveredBefore = coverageSnapshot(boolTrue, boolFalse, nullCovered, coveredTypes, intIntervals)
            if (branch.guard == null) {
                collectCoverage(pattern) { kind, value ->
                    when (kind) {
                        "true" -> boolTrue = true
                        "false" -> boolFalse = true
                        "null" -> nullCovered = true
                        "type" -> coveredTypes += value
                        "range" -> intIntervals += value.split(':').let { it[0].toLong()..it[1].toLong() }
                        "catchall" -> catchAllSeen = true
                    }
                }
                val coveredAfter = coverageSnapshot(boolTrue, boolFalse, nullCovered, coveredTypes, intIntervals)
                if (coveredAfter == coveredBefore && !catchAllSeen && pattern !is Pattern.Binding) {
                    redundant += index
                }
            }
        }
        if (catchAllSeen) return MatchReport(true, emptyList(), redundant)
        val missing = mutableListOf<String>()
        when (val type = subjectType) {
            null, TypeExpr.ANY -> missing += "a catch-all branch (_ or a binding)"
            TypeExpr.BOOL -> {
                if ("Bool" !in coveredTypes) {
                    if (!boolTrue) missing += "true"
                    if (!boolFalse) missing += "false"
                }
            }
            is TypeExpr.Nullable -> {
                if (!nullCovered) missing += "null"
                val inner = analyze(branches, type.inner)
                if (!inner.exhaustive) missing += inner.missing
            }
            is TypeExpr.Union -> {
                for (member in type.members) {
                    val memberName = (member as? TypeExpr.Named)?.name ?: member.render()
                    if (memberName !in coveredTypes) missing += memberName
                }
            }
            TypeExpr.INT -> {
                val gaps = if ("Int" in coveredTypes) emptyList() else intervalGaps(intIntervals)
                if (gaps.isNotEmpty()) {
                    missing +=
                        gaps.map { gap ->
                            when {
                                gap.first == Long.MIN_VALUE && gap.last == Long.MAX_VALUE -> "any Int"
                                gap.first == Long.MIN_VALUE -> "Int <= ${gap.last}"
                                gap.last == Long.MAX_VALUE -> "Int >= ${gap.first}"
                                gap.first == gap.last -> "${gap.first}"
                                else -> "${gap.first}..${gap.last}"
                            }
                        }
                }
            }
            is TypeExpr.Named -> {
                if (type.name !in coveredTypes) missing += "a ${type.name} pattern or catch-all"
            }
            else -> missing += "a catch-all branch (_ or a binding)"
        }
        return MatchReport(missing.isEmpty(), missing, redundant)
    }

    private fun coverageSnapshot(
        boolTrue: Boolean,
        boolFalse: Boolean,
        nullCovered: Boolean,
        coveredTypes: Set<String>,
        intIntervals: List<LongRange>,
    ): String =
        "$boolTrue/$boolFalse/$nullCovered/${coveredTypes.sorted()}/" +
            intervalGaps(intIntervals).joinToString(",") { "${it.first}:${it.last}" }

    private fun collectCoverage(
        pattern: Pattern,
        record: (String, String) -> Unit,
    ) {
        when (pattern) {
            is Pattern.Wildcard -> record("catchall", "")
            is Pattern.Binding -> {
                val type = pattern.type
                if (type == null) {
                    record("catchall", "")
                } else {
                    recordType(type, record)
                }
            }
            is Pattern.TypePattern -> recordType(pattern.type, record)
            is Pattern.Literal ->
                when (val value = pattern.value) {
                    is RotValue.BoolValue -> record(if (value.value) "true" else "false", "")
                    RotValue.NullValue -> record("null", "")
                    is RotValue.IntValue -> record("range", "${value.value}:${value.value}")
                    else -> Unit
                }
            is Pattern.Range -> {
                val end = if (pattern.inclusive) pattern.end else pattern.end - 1
                if (pattern.start <= end) record("range", "${pattern.start}:$end")
            }
            is Pattern.Or -> pattern.alternatives.forEach { collectCoverage(it, record) }
        }
    }

    private fun recordType(
        type: TypeExpr,
        record: (String, String) -> Unit,
    ) {
        when (type) {
            TypeExpr.ANY -> record("catchall", "")
            TypeExpr.NULL -> record("null", "")
            is TypeExpr.Named -> record("type", type.name)
            is TypeExpr.Generic -> record("type", type.name)
            is TypeExpr.Nullable -> {
                record("null", "")
                recordType(type.inner, record)
            }
            is TypeExpr.Union -> type.members.forEach { recordType(it, record) }
            else -> Unit
        }
    }

    /** Uncovered intervals of the full Long range given covered [intervals]. */
    public fun intervalGaps(intervals: List<LongRange>): List<LongRange> {
        if (intervals.isEmpty()) return listOf(Long.MIN_VALUE..Long.MAX_VALUE)
        val sorted = intervals.sortedBy { it.first }
        val gaps = mutableListOf<LongRange>()
        var coveredUpTo: Long? = null
        for (interval in sorted) {
            val current = coveredUpTo
            if (current == null) {
                if (interval.first > Long.MIN_VALUE) gaps += Long.MIN_VALUE until interval.first
                coveredUpTo = interval.last
            } else if (interval.first > current + 1 && current < Long.MAX_VALUE) {
                gaps += (current + 1) until interval.first
                coveredUpTo = maxOf(current, interval.last)
            } else {
                coveredUpTo = maxOf(current, interval.last)
            }
            if (coveredUpTo == Long.MAX_VALUE) return gaps
        }
        val last = coveredUpTo
        if (last != null && last < Long.MAX_VALUE) gaps += (last + 1)..Long.MAX_VALUE
        return gaps
    }
}

/** One SSA value: a local [slot] at a specific [version] (`param`, `i<index>` or `phi<block>`). */
public data class SsaValue(
    public val slot: Int,
    public val version: String,
) {
    override fun toString(): String = "x$slot@$version"
}

/** A phi node merging [inputs] (predecessor block id to value) into [result]. */
public data class SsaPhi(
    public val blockId: Int,
    public val result: SsaValue,
    public val inputs: Map<Int, SsaValue>,
)

/** One instruction annotated with the SSA values it reads and defines. */
public data class SsaInstruction(
    public val blockId: Int,
    public val instructionIndex: Int,
    public val op: Op,
    public val uses: List<SsaValue>,
    public val definition: SsaValue?,
)

/**
 * SSA-like renaming of local slots over a [ControlFlowGraph]: every store
 * defines a fresh version, every load reads the version reaching it, and
 * blocks where predecessors disagree get phi nodes. This is the form a
 * future register allocator or scalar-replacement pass would consume; the
 * VM itself still executes the original bytecode.
 */
public data class SsaForm(
    public val functionName: String,
    public val phis: List<SsaPhi>,
    public val instructions: List<SsaInstruction>,
) {
    /** All definitions of [slot], in program order. */
    public fun definitionsOf(slot: Int): List<SsaValue> =
        phis.filter { it.result.slot == slot }.map { it.result } +
            instructions.mapNotNull { it.definition }.filter { it.slot == slot }

    /** Human-readable listing grouped by block, phis first. */
    public fun render(): String =
        buildString {
            val blockIds = (phis.map { it.blockId } + instructions.map { it.blockId }).distinct().sorted()
            for (blockId in blockIds) {
                append("block ").append(blockId).append(":\n")
                for (phi in phis.filter { it.blockId == blockId }) {
                    append("  ").append(phi.result).append(" = phi(")
                    append(
                        phi.inputs.entries
                            .sortedBy { it.key }
                            .joinToString(", ") { (pred, value) -> "b$pred: $value" },
                    )
                    append(")\n")
                }
                for (instruction in instructions.filter { it.blockId == blockId }) {
                    append("  ").append(instruction.instructionIndex).append(": ")
                    instruction.definition?.let { append(it).append(" = ") }
                    append(instruction.op.name)
                    if (instruction.uses.isNotEmpty()) {
                        append(" ").append(instruction.uses.joinToString(", "))
                    }
                    append("\n")
                }
            }
        }
}

public object SsaBuilder {
    public fun build(function: CompiledFunction): SsaForm {
        val graph = ControlFlowGraph.of(function)
        if (graph.blocks.isEmpty()) return SsaForm(function.name, emptyList(), emptyList())
        val parameterSlots = function.parameterTypes.indices.toSet()
        // entryVersions[block][slot] and exitVersions[block][slot]
        var entryVersions: List<Map<Int, SsaValue>> = graph.blocks.map { emptyMap() }
        var exitVersions: List<Map<Int, SsaValue>> = graph.blocks.map { emptyMap() }
        var phis: List<SsaPhi> = emptyList()
        var instructions: List<SsaInstruction> = emptyList()
        // Iterate to a fixpoint so loop-carried versions stabilise.
        repeat(graph.blocks.size + 2) {
            val newPhis = mutableListOf<SsaPhi>()
            val newInstructions = mutableListOf<SsaInstruction>()
            val newEntry = MutableList<Map<Int, SsaValue>>(graph.blocks.size) { emptyMap() }
            val newExit = MutableList<Map<Int, SsaValue>>(graph.blocks.size) { emptyMap() }
            for (block in graph.blocks) {
                val current = mutableMapOf<Int, SsaValue>()
                if (block.id == 0) {
                    for (slot in parameterSlots) current[slot] = SsaValue(slot, "param")
                }
                val slots = block.predecessors.flatMap { exitVersions[it].keys }.toSet()
                for (slot in slots) {
                    val inputs =
                        block.predecessors
                            .mapNotNull { predecessor ->
                                exitVersions[predecessor][slot]?.let { predecessor to it }
                            }.toMap()
                    val distinct = inputs.values.distinct()
                    when {
                        distinct.size == 1 -> current[slot] = distinct.single()
                        distinct.size > 1 -> {
                            val phiValue = SsaValue(slot, "phi${block.id}")
                            newPhis += SsaPhi(block.id, phiValue, inputs)
                            current[slot] = phiValue
                        }
                    }
                }
                newEntry[block.id] = current.toMap()
                for (index in block.start until block.end) {
                    val instr = function.code[index]
                    when (instr.op) {
                        Op.LOAD_LOCAL -> {
                            val value = current[instr.operand] ?: SsaValue(instr.operand, "undef")
                            newInstructions += SsaInstruction(block.id, index, instr.op, listOf(value), null)
                        }
                        Op.STORE_LOCAL -> {
                            val value = SsaValue(instr.operand, "i$index")
                            newInstructions += SsaInstruction(block.id, index, instr.op, emptyList(), value)
                            current[instr.operand] = value
                        }
                        else ->
                            newInstructions += SsaInstruction(block.id, index, instr.op, emptyList(), null)
                    }
                }
                newExit[block.id] = current.toMap()
            }
            val stable = newEntry == entryVersions && newExit == exitVersions
            entryVersions = newEntry
            exitVersions = newExit
            phis = newPhis
            instructions = newInstructions
            if (stable) return SsaForm(function.name, phis, instructions)
        }
        return SsaForm(function.name, phis, instructions)
    }
}
