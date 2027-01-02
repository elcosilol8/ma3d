package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues

/**
 * Analysis over a recorded [RotlangDebugSession] run: what changed between
 * two stops, how one variable evolved, where time concentrated, and where
 * two runs of supposedly deterministic code first diverge.
 *
 * Rotlang is deterministic and sandboxed, so a recording is exact and two
 * recordings of the same program with the same inputs must agree step for
 * step. [firstDivergence] turns that guarantee into a debugging tool for
 * replays and lockstep networking: feed it the local run and the remote
 * run, and it points at the first step whose function, line or visible
 * state differs, with the exact variable diff. That is the difference
 * between "the replay desynced somewhere in 40,000 ticks" and "hp diverged
 * at tick step 12,483 in applyDamage".
 */
public object RotlangDebugAnalysis {
    /** One variable whose value differs between two stops. */
    public data class VariableChange(
        public val name: String,
        /** Value before, or null when the variable appeared. */
        public val before: RotValue?,
        /** Value after, or null when the variable disappeared. */
        public val after: RotValue?,
        public val isGlobal: Boolean,
    ) {
        override fun toString(): String {
            val scope = if (isGlobal) "global" else "local"
            return when {
                before == null -> "$scope $name = ${RotValues.debug(after!!)} (new)"
                after == null -> "$scope $name removed (was ${RotValues.debug(before)})"
                else -> "$scope $name: ${RotValues.debug(before)} -> ${RotValues.debug(after)}"
            }
        }
    }

    /** Everything that changed between two stops. */
    public data class StopDiff(
        public val fromIndex: Int,
        public val toIndex: Int,
        public val changes: List<VariableChange>,
        public val instructionsBetween: Long,
    ) {
        public val isEmpty: Boolean
            get() = changes.isEmpty()

        public fun render(): String =
            if (changes.isEmpty()) {
                "no visible state changed between steps $fromIndex and $toIndex"
            } else {
                changes.joinToString("\n") { it.toString() }
            }
    }

    /** Diffs visible locals and globals between two stops. */
    public fun diff(
        from: RotlangDebugSession.Stop,
        to: RotlangDebugSession.Stop,
    ): StopDiff {
        val changes = mutableListOf<VariableChange>()
        changes += diffScope(from.locals, to.locals, isGlobal = false)
        changes += diffScope(from.globals, to.globals, isGlobal = true)
        return StopDiff(
            fromIndex = from.index,
            toIndex = to.index,
            changes = changes.sortedWith(compareBy({ it.isGlobal }, { it.name })),
            instructionsBetween = to.instructionsExecuted - from.instructionsExecuted,
        )
    }

    private fun diffScope(
        before: Map<String, RotValue>,
        after: Map<String, RotValue>,
        isGlobal: Boolean,
    ): List<VariableChange> {
        val changes = mutableListOf<VariableChange>()
        for (name in (before.keys + after.keys).sorted()) {
            val old = before[name]
            val new = after[name]
            val equal =
                when {
                    old == null || new == null -> old == new
                    else -> RotValues.deepEquals(old, new)
                }
            if (!equal) changes += VariableChange(name, old, new, isGlobal)
        }
        return changes
    }

    /** One observed value of a watched variable at one step. */
    public data class WatchPoint(
        public val stepIndex: Int,
        public val functionName: String,
        public val line: Int,
        public val value: RotValue?,
    )

    /**
     * Timeline of [name] over the recording: one point per step where the
     * visible value changed (locals shadow globals, as in the debugger).
     * The first point is the first observation, even when it is null.
     */
    public fun watchTimeline(
        run: RotlangDebugSession.RunResult,
        name: String,
    ): List<WatchPoint> {
        val points = mutableListOf<WatchPoint>()
        var previous: RotValue? = null
        var seen = false
        for (step in run.steps) {
            val value = step.locals[name] ?: step.globals[name]
            val changed =
                !seen ||
                    when {
                        previous == null || value == null -> previous != value
                        else -> !RotValues.deepEquals(previous, value)
                    }
            if (changed) {
                points += WatchPoint(step.index, step.functionName, step.line, value)
                previous = value
                seen = true
            }
        }
        return points
    }

    /** Steps recorded per source line, hottest first. */
    public fun hotLines(run: RotlangDebugSession.RunResult): List<Pair<Int, Int>> =
        run.steps
            .groupingBy { it.line }
            .eachCount()
            .entries
            .sortedWith(compareByDescending<Map.Entry<Int, Int>> { it.value }.thenBy { it.key })
            .map { it.key to it.value }

    /** Steps recorded per function, hottest first. */
    public fun hotFunctions(run: RotlangDebugSession.RunResult): List<Pair<String, Int>> =
        run.steps
            .groupingBy { it.functionName }
            .eachCount()
            .entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { it.key to it.value }

    /** Breakpoint hits per line over the recording. */
    public fun breakpointHits(run: RotlangDebugSession.RunResult): Map<Int, Int> =
        run.stops
            .filter { it.isBreakpoint }
            .groupingBy { it.line }
            .eachCount()

    /**
     * Approximate call stack at [stop], reconstructed from the recording:
     * walking backwards, each strictly shallower depth contributes the
     * function that was executing there. Exact for the recorded path,
     * which is the only path a deterministic run can take.
     */
    public fun callStack(
        run: RotlangDebugSession.RunResult,
        stop: RotlangDebugSession.Stop,
    ): List<String> {
        val frames = mutableListOf(stop.functionName)
        var depth = stop.callDepth
        var index = stop.index - 1
        while (index >= 0 && depth > 0) {
            val step = run.steps.getOrNull(index) ?: break
            if (step.callDepth < depth) {
                frames += step.functionName
                depth = step.callDepth
            }
            index -= 1
        }
        return frames.reversed()
    }

    /** Where two recordings first disagree. */
    public data class Divergence(
        public val stepIndex: Int,
        public val left: RotlangDebugSession.Stop?,
        public val right: RotlangDebugSession.Stop?,
        public val reason: String,
        public val diff: StopDiff?,
    ) {
        public fun render(): String {
            val out = StringBuilder("runs diverge at step $stepIndex: $reason")
            if (diff != null && !diff.isEmpty) out.append('\n').append(diff.render())
            return out.toString()
        }
    }

    /**
     * First step where [left] and [right] disagree on function, line, call
     * depth or visible state; null when the recordings agree everywhere
     * (including length). This is the replay/lockstep desync finder.
     */
    public fun firstDivergence(
        left: RotlangDebugSession.RunResult,
        right: RotlangDebugSession.RunResult,
    ): Divergence? {
        val common = minOf(left.steps.size, right.steps.size)
        for (index in 0 until common) {
            val a = left.steps[index]
            val b = right.steps[index]
            val reason =
                when {
                    a.functionName != b.functionName ->
                        "function '${a.functionName}' vs '${b.functionName}'"
                    a.line != b.line -> "line ${a.line} vs ${b.line} in ${a.functionName}"
                    a.callDepth != b.callDepth -> "call depth ${a.callDepth} vs ${b.callDepth}"
                    else -> null
                }
            val stateDiff = diff(a, b)
            if (reason != null || !stateDiff.isEmpty) {
                return Divergence(
                    stepIndex = index,
                    left = a,
                    right = b,
                    reason = reason ?: "visible state differs in ${a.functionName} at line ${a.line}",
                    diff = stateDiff,
                )
            }
        }
        if (left.steps.size != right.steps.size) {
            return Divergence(
                stepIndex = common,
                left = left.steps.getOrNull(common),
                right = right.steps.getOrNull(common),
                reason =
                    "one run ended after $common steps " +
                        "(${left.steps.size} vs ${right.steps.size} recorded)",
                diff = null,
            )
        }
        return null
    }

    /** Summary of a recording for logs and the Studio debugger panel. */
    public data class Summary(
        public val steps: Int,
        public val breakpointStops: Int,
        public val maxCallDepth: Int,
        public val functionsVisited: List<String>,
        public val globalsTouched: List<String>,
        public val finishedOk: Boolean,
    ) {
        public fun render(): String =
            "$steps step(s), $breakpointStops breakpoint stop(s), max depth $maxCallDepth, " +
                "functions ${functionsVisited.joinToString(", ")}, " +
                "globals ${globalsTouched.joinToString(", ")}, " +
                if (finishedOk) "finished ok" else "finished with an error"
    }

    public fun summarize(run: RotlangDebugSession.RunResult): Summary {
        val firstGlobals = run.steps.firstOrNull()?.globals ?: emptyMap()
        val touched = sortedSetOf<String>()
        for (step in run.steps) {
            for ((name, value) in step.globals) {
                val initial = firstGlobals[name]
                if (initial == null || !RotValues.deepEquals(initial, value)) touched += name
            }
        }
        return Summary(
            steps = run.steps.size,
            breakpointStops = run.stops.count { it.isBreakpoint },
            maxCallDepth = run.steps.maxOfOrNull { it.callDepth } ?: 0,
            functionsVisited = run.steps.map { it.functionName }.distinct(),
            globalsTouched = touched.toList(),
            finishedOk = run.result is VmResult.Ok && run.compileErrors.isEmpty(),
        )
    }
}
