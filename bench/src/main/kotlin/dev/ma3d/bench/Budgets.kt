package dev.ma3d.bench

import kotlin.math.max
import kotlin.math.min

/**
 * Per-system frame budgets and their enforcement.
 *
 * A budget caps three kinds of cost for one system: simulated/measured time,
 * per-frame counters (draw calls, script calls, replicated entities) and
 * gauges (alive entities, voices). [BudgetEnforcer.check] evaluates a
 * finished [FrameSnapshot]; [BudgetEnforcer.admit] and
 * [BudgetEnforcer.timeSliceDivisor] are the in-frame enforcement hooks a
 * simulation calls *before* spending, so enforcement is deterministic
 * clamping and time-slicing, not after-the-fact complaining.
 *
 * Policies: [BudgetPolicy.REPORT] only records violations (tools, CI),
 * [BudgetPolicy.FAIL_FAST] throws on the first violation (tests that pin a
 * performance contract), [BudgetPolicy.DEGRADE] additionally produces
 * [Degradation] directives the game applies next frame (spawn fewer, update
 * animation at half rate, replicate fewer entities).
 */

public enum class BudgetKind { TIME, COUNTER, GAUGE }

public enum class BudgetPolicy { REPORT, FAIL_FAST, DEGRADE }

public data class SystemBudget(
    public val system: String,
    public val maxMillisPerFrame: Double = Double.POSITIVE_INFINITY,
    public val counterLimits: Map<String, Long> = emptyMap(),
    public val gaugeLimits: Map<String, Long> = emptyMap(),
) {
    init {
        require(system.isNotBlank()) { "budget system must not be blank" }
        require(maxMillisPerFrame > 0.0) { "maxMillisPerFrame must be > 0" }
        require(counterLimits.values.all { it >= 0L }) { "counter limits must be >= 0" }
        require(gaugeLimits.values.all { it >= 0L }) { "gauge limits must be >= 0" }
    }

    public val maxNanosPerFrame: Long
        get() =
            if (maxMillisPerFrame.isInfinite()) {
                Long.MAX_VALUE
            } else {
                (maxMillisPerFrame * 1_000_000.0).toLong()
            }

    public companion object {
        /** Convenience for the common entity + draw-call shaped budget. */
        public fun of(
            system: String,
            maxMillis: Double,
            maxEntities: Long? = null,
            maxDrawCalls: Long? = null,
        ): SystemBudget {
            val counters = mutableMapOf<String, Long>()
            if (maxDrawCalls != null) counters[COUNTER_DRAW_CALLS] = maxDrawCalls
            val gauges = mutableMapOf<String, Long>()
            if (maxEntities != null) gauges[GAUGE_ENTITIES] = maxEntities
            return SystemBudget(system, maxMillis, counters, gauges)
        }

        public const val COUNTER_DRAW_CALLS: String = "drawCalls"
        public const val COUNTER_ENTITIES_PROCESSED: String = "entitiesProcessed"
        public const val GAUGE_ENTITIES: String = "entities"
    }
}

public data class BudgetViolation(
    public val frameIndex: Long,
    public val system: String,
    public val kind: BudgetKind,
    /** Counter/gauge name, or "time" for [BudgetKind.TIME]. */
    public val metric: String,
    public val observed: Long,
    public val limit: Long,
) {
    /** How far over the limit, as a ratio: 1.5 means 50% over. */
    public val ratio: Double
        get() = if (limit <= 0L) Double.POSITIVE_INFINITY else observed.toDouble() / limit

    public val excess: Long get() = max(0L, observed - limit)

    public fun toLine(): String =
        "frame=$frameIndex system=$system $kind $metric observed=$observed limit=$limit " +
            "ratio=${String.format(java.util.Locale.ROOT, "%.2f", ratio)}"
}

public class BudgetExceededException(
    public val violation: BudgetViolation,
) : IllegalStateException("budget exceeded: ${violation.toLine()}")

/**
 * A directive to shed load next frame. [scale] in (0, 1] multiplies the
 * system's workload (spawn rate, update rate, replication count); it is
 * derived from the worst violation ratio so worse overruns degrade harder,
 * and it recovers gradually via [BudgetEnforcer.recoveryScale].
 */
public data class Degradation(
    public val system: String,
    public val scale: Double,
    public val reason: BudgetViolation,
) {
    init {
        require(scale > 0.0 && scale <= 1.0) { "degradation scale must be in (0, 1], got $scale" }
    }
}

/** Outcome of checking one frame against every budget. */
public data class BudgetReport(
    public val frameIndex: Long,
    public val violations: List<BudgetViolation>,
    public val degradations: List<Degradation>,
) {
    public val withinBudget: Boolean get() = violations.isEmpty()

    public fun worstRatio(): Double = violations.maxOfOrNull { it.ratio } ?: 1.0

    public fun toLine(): String =
        if (withinBudget) {
            "frame=$frameIndex budgets ok"
        } else {
            "frame=$frameIndex violations=${violations.size} worstRatio=" +
                String.format(java.util.Locale.ROOT, "%.2f", worstRatio())
        }
}

public class BudgetEnforcer(
    budgets: List<SystemBudget>,
    public val policy: BudgetPolicy = BudgetPolicy.DEGRADE,
    /** Frames a system must stay within budget before its scale recovers. */
    public val recoveryFrames: Int = 30,
) {
    init {
        require(budgets.map { it.system }.distinct().size == budgets.size) {
            "duplicate budget for a system"
        }
        require(recoveryFrames > 0) { "recoveryFrames must be positive" }
    }

    private val budgetsBySystem: Map<String, SystemBudget> = budgets.associateBy { it.system }
    private val scales: MutableMap<String, Double> = mutableMapOf()
    private val cleanStreaks: MutableMap<String, Int> = mutableMapOf()
    private val violationHistory: MutableList<BudgetViolation> = mutableListOf()

    public var framesChecked: Long = 0L
        private set

    public var framesOverBudget: Long = 0L
        private set

    public fun budget(system: String): SystemBudget? = budgetsBySystem[system]

    public fun systems(): List<String> = budgetsBySystem.keys.sorted()

    /**
     * Current workload scale for [system]: 1.0 normally, lower while the
     * system is degraded. Games multiply spawn/update counts by this.
     */
    public fun scaleFor(system: String): Double = scales[system] ?: 1.0

    public fun isDegraded(system: String): Boolean = scaleFor(system) < 1.0

    /**
     * In-frame admission control: how many of [requested] units of work
     * [system] may start given [alreadyAdmitted] this frame and its counter
     * limit for [counter]. Deterministic clamping, never negative.
     */
    public fun admit(
        system: String,
        counter: String,
        requested: Int,
        alreadyAdmitted: Int = 0,
    ): Int {
        require(requested >= 0 && alreadyAdmitted >= 0) { "admission counts must be >= 0" }
        val limit = budgetsBySystem[system]?.counterLimits?.get(counter) ?: return requested
        val scaledLimit = (limit * scaleFor(system)).toLong()
        val remaining = scaledLimit - alreadyAdmitted
        if (remaining <= 0L) return 0
        return min(requested.toLong(), remaining).toInt()
    }

    /**
     * Gauge admission: may [system] grow its [gauge] to [proposedValue]?
     * Used for entity caps: spawning stops at the budget instead of
     * discovering the overrun after the frame.
     */
    public fun admitGauge(
        system: String,
        gauge: String,
        proposedValue: Long,
    ): Boolean {
        val limit = budgetsBySystem[system]?.gaugeLimits?.get(gauge) ?: return true
        return proposedValue <= (limit * scaleFor(system)).toLong().coerceAtLeast(1L)
    }

    /**
     * Time-slicing divisor for [system] on [frameIndex]: 1 when healthy,
     * 2/3/4... while degraded, so a system can update every Nth frame (or
     * 1/Nth of its entities per frame) in a deterministic rotation.
     */
    public fun timeSliceDivisor(system: String): Int {
        val scale = scaleFor(system)
        if (scale >= 1.0) return 1
        return max(2, (1.0 / scale).toInt().coerceAtMost(8))
    }

    /** True when [system] should run its sliced work on [frameIndex]. */
    public fun shouldRunSliced(
        system: String,
        frameIndex: Long,
        sliceOffset: Int = 0,
    ): Boolean {
        val divisor = timeSliceDivisor(system)
        if (divisor == 1) return true
        return (frameIndex + sliceOffset) % divisor == 0L
    }

    /**
     * Evaluates [frame] against every budget, updates degradation scales
     * and recovery streaks, and returns the report. Under
     * [BudgetPolicy.FAIL_FAST] the first violation throws instead.
     */
    public fun check(frame: FrameSnapshot): BudgetReport {
        framesChecked++
        val violations = mutableListOf<BudgetViolation>()
        for (sample in frame.systems) {
            val budget = budgetsBySystem[sample.system] ?: continue
            if (sample.nanos > budget.maxNanosPerFrame) {
                violations.add(
                    BudgetViolation(
                        frame.frameIndex,
                        sample.system,
                        BudgetKind.TIME,
                        "time",
                        sample.nanos,
                        budget.maxNanosPerFrame,
                    ),
                )
            }
            for ((counter, limit) in budget.counterLimits.toSortedMap()) {
                val observed = sample.counters[counter] ?: 0L
                if (observed > limit) {
                    violations.add(
                        BudgetViolation(frame.frameIndex, sample.system, BudgetKind.COUNTER, counter, observed, limit),
                    )
                }
            }
            for ((gauge, limit) in budget.gaugeLimits.toSortedMap()) {
                val observed = sample.gauges[gauge] ?: continue
                if (observed > limit) {
                    violations.add(
                        BudgetViolation(frame.frameIndex, sample.system, BudgetKind.GAUGE, gauge, observed, limit),
                    )
                }
            }
        }
        if (violations.isNotEmpty()) {
            framesOverBudget++
            violationHistory.addAll(violations)
            if (policy == BudgetPolicy.FAIL_FAST) {
                throw BudgetExceededException(violations.first())
            }
        }
        val degradations = updateScales(violations)
        return BudgetReport(frame.frameIndex, violations, degradations)
    }

    private fun updateScales(violations: List<BudgetViolation>): List<Degradation> {
        if (policy != BudgetPolicy.DEGRADE) return emptyList()
        val degradations = mutableListOf<Degradation>()
        val violatedSystems = violations.map { it.system }.toSet()
        for (system in budgetsBySystem.keys) {
            if (system in violatedSystems) {
                val worst = violations.filter { it.system == system }.maxByOrNull { it.ratio }!!
                // Scale so the same workload would just fit, floored at 0.25
                // so a system never fully starves from one spike.
                val target = (1.0 / worst.ratio).coerceIn(0.25, 1.0)
                val current = scaleFor(system)
                val next = min(current, target)
                scales[system] = next
                cleanStreaks[system] = 0
                degradations.add(Degradation(system, next, worst))
            } else if (isDegraded(system)) {
                val streak = (cleanStreaks[system] ?: 0) + 1
                cleanStreaks[system] = streak
                if (streak >= recoveryFrames) {
                    // Recover one step per clean window, not all at once:
                    // jumping straight back re-triggers the overrun.
                    val recovered = min(1.0, scaleFor(system) * 1.5)
                    if (recovered >= 1.0) {
                        scales.remove(system)
                    } else {
                        scales[system] = recovered
                    }
                    cleanStreaks[system] = 0
                }
            }
        }
        return degradations.sortedBy { it.system }
    }

    /** Scale a system would recover to after a clean window (diagnostics). */
    public fun recoveryScale(system: String): Double = min(1.0, scaleFor(system) * 1.5)

    public fun violations(): List<BudgetViolation> = violationHistory.toList()

    public fun violationCount(system: String): Int = violationHistory.count { it.system == system }

    public fun worstViolation(): BudgetViolation? = violationHistory.maxByOrNull { it.ratio }

    public fun report(): String {
        val lines = mutableListOf<String>()
        lines.add(
            "budgets framesChecked=$framesChecked framesOverBudget=$framesOverBudget " +
                "violations=${violationHistory.size} policy=$policy",
        )
        for (system in systems()) {
            val budget = budgetsBySystem.getValue(system)
            lines.add(
                "  $system maxMillis=${budget.maxMillisPerFrame} scale=" +
                    String.format(java.util.Locale.ROOT, "%.2f", scaleFor(system)) +
                    " violations=${violationCount(system)}",
            )
        }
        worstViolation()?.let { lines.add("  worst: ${it.toLine()}") }
        return lines.joinToString("\n")
    }

    public fun reset() {
        scales.clear()
        cleanStreaks.clear()
        violationHistory.clear()
        framesChecked = 0L
        framesOverBudget = 0L
    }
}
