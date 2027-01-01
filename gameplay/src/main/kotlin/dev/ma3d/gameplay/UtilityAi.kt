package dev.ma3d.gameplay

import dev.ma3d.math.Vec2
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/*
 * Utility AI + influence maps: the decision layer above behaviour trees.
 *
 * Behaviour trees answer "how"; utility scoring answers "what now" by
 * rating every candidate action from live considerations (health, distance,
 * ammo, fear, hunger) through response curves, then picking the best with
 * inertia so agents commit instead of dithering every frame. Influence
 * maps give the spatial half: faction presence, danger and desirability
 * propagated over a grid with decay, queried for "safest cell", "hottest
 * front line" or a steering gradient.
 *
 * All scoring is pure and deterministic; ties break by registration order.
 */

/** Response curve mapping a normalised input [0,1] to utility [0,1]. */
public sealed interface ResponseCurve {
    public fun evaluate(input: Float): Float

    public data object Linear : ResponseCurve {
        override fun evaluate(input: Float): Float = input.coerceIn(0f, 1f)
    }

    public data object Inverse : ResponseCurve {
        override fun evaluate(input: Float): Float = 1f - input.coerceIn(0f, 1f)
    }

    /** Power curve: exponent > 1 emphasises high inputs, < 1 low ones. */
    public data class Polynomial(
        public val exponent: Float,
    ) : ResponseCurve {
        init {
            require(exponent > 0f) { "exponent must be > 0" }
        }

        override fun evaluate(input: Float): Float = input.coerceIn(0f, 1f).pow(exponent)
    }

    /** Logistic curve centred at [midpoint] with [steepness]. */
    public data class Logistic(
        public val midpoint: Float = 0.5f,
        public val steepness: Float = 10f,
    ) : ResponseCurve {
        init {
            require(midpoint in 0f..1f && steepness > 0f) { "logistic parameters invalid" }
        }

        override fun evaluate(input: Float): Float {
            val x = input.coerceIn(0f, 1f)
            val raw = 1f / (1f + exp(-steepness * (x - midpoint)))
            val low = 1f / (1f + exp(steepness * midpoint))
            val high = 1f / (1f + exp(-steepness * (1f - midpoint)))
            return ((raw - low) / (high - low)).coerceIn(0f, 1f)
        }
    }

    /** Step: 0 below [threshold], 1 at/above (hard gates as soft scores). */
    public data class Threshold(
        public val threshold: Float,
    ) : ResponseCurve {
        init {
            require(threshold in 0f..1f) { "threshold must be in [0, 1]" }
        }

        override fun evaluate(input: Float): Float = if (input.coerceIn(0f, 1f) >= threshold) 1f else 0f
    }

    /** Bell around [centre]: peaks when the input is "just right". */
    public data class Bell(
        public val centre: Float = 0.5f,
        public val width: Float = 0.25f,
    ) : ResponseCurve {
        init {
            require(centre in 0f..1f && width > 0f) { "bell parameters invalid" }
        }

        override fun evaluate(input: Float): Float {
            val x = input.coerceIn(0f, 1f)
            val z = (x - centre) / width
            return exp(-z * z).coerceIn(0f, 1f)
        }
    }
}

/**
 * One scored input to an action. [input] reads a normalised value from the
 * agent context (a blackboard-style map); [weight] scales its influence.
 */
public data class Consideration(
    public val name: String,
    public val inputKey: String,
    public val curve: ResponseCurve = ResponseCurve.Linear,
    public val weight: Float = 1f,
) {
    init {
        require(name.isNotBlank() && inputKey.isNotBlank()) { "consideration names must not be blank" }
        require(weight.isFinite() && weight > 0f) { "weight must be > 0" }
    }
}

public enum class UtilityCombine {
    /** Product: any zero consideration vetoes the action. */
    PRODUCT,

    /** Weighted average: considerations compensate each other. */
    AVERAGE,

    /** Minimum: the weakest consideration decides. */
    MINIMUM,
}

public data class UtilityAction(
    public val name: String,
    public val considerations: List<Consideration>,
    public val combine: UtilityCombine = UtilityCombine.PRODUCT,
    /** Flat bonus added after combining (personality bias). */
    public val bias: Float = 0f,
    /** Seconds before the action can be chosen again after running. */
    public val cooldownSeconds: Float = 0f,
) {
    init {
        require(name.isNotBlank()) { "action name must not be blank" }
        require(considerations.isNotEmpty()) { "action needs considerations" }
        require(cooldownSeconds >= 0f) { "cooldown must be >= 0" }
    }
}

public data class ScoredAction(
    public val action: UtilityAction,
    public val score: Float,
    /** Per-consideration curved values, for debug overlays. */
    public val considerationScores: List<Pair<String, Float>>,
)

public object UtilityScoring {
    /**
     * Scores [action] against [context] (missing keys read as 0).
     * Product combination applies the standard compensation factor so
     * actions with more considerations are not unfairly penalised:
     * score = product ^ (1/n) adjusted back toward the product.
     */
    public fun score(
        action: UtilityAction,
        context: Map<String, Float>,
    ): ScoredAction {
        val parts =
            action.considerations.map { consideration ->
                val raw = (context[consideration.inputKey] ?: 0f).coerceIn(0f, 1f)
                consideration.name to consideration.curve.evaluate(raw)
            }
        val combined =
            when (action.combine) {
                UtilityCombine.PRODUCT -> {
                    var product = 1f
                    for ((index, part) in parts.withIndex()) {
                        product *= part.second.pow(action.considerations[index].weight)
                    }
                    val n = parts.size.toFloat()
                    if (product <= 0f) {
                        0f
                    } else {
                        // Compensation: blend product toward its geometric mean.
                        val geometricMean = product.pow(1f / n)
                        product + (1f - product) * (geometricMean - product) * (1f - 1f / n)
                    }
                }
                UtilityCombine.AVERAGE -> {
                    var weighted = 0f
                    var totalWeight = 0f
                    for ((index, part) in parts.withIndex()) {
                        weighted += part.second * action.considerations[index].weight
                        totalWeight += action.considerations[index].weight
                    }
                    if (totalWeight > 0f) weighted / totalWeight else 0f
                }
                UtilityCombine.MINIMUM -> parts.minOf { it.second }
            }
        return ScoredAction(action, (combined + action.bias).coerceIn(0f, 1f), parts)
    }

    public fun rank(
        actions: List<UtilityAction>,
        context: Map<String, Float>,
    ): List<ScoredAction> =
        actions
            .mapIndexed { index, action -> index to score(action, context) }
            .sortedWith(compareByDescending<Pair<Int, ScoredAction>> { it.second.score }.thenBy { it.first })
            .map { it.second }
}

/**
 * Stateful decider with commitment: the current action keeps a score bonus
 * ([inertia]) and must be beaten by [switchMargin], and decisions are
 * re-evaluated at most every [decisionIntervalSeconds]. Cooldowns prevent
 * spammy repeats (grenade, heal, bark).
 */
public class UtilityDecider(
    actions: List<UtilityAction>,
    public val inertia: Float = 0.12f,
    public val switchMargin: Float = 0.05f,
    public val decisionIntervalSeconds: Float = 0.25f,
) {
    private val actions: List<UtilityAction> = actions.toList()
    private val cooldownUntil = HashMap<String, Float>()
    private var time: Float = 0f
    private var nextDecisionAt: Float = 0f

    public var currentAction: UtilityAction? = null
        private set

    public var lastRanking: List<ScoredAction> = emptyList()
        private set

    public var switchCount: Int = 0
        private set

    init {
        require(actions.isNotEmpty()) { "decider needs actions" }
        require(actions.map { it.name }.distinct().size == actions.size) { "duplicate action name" }
        require(inertia >= 0f && switchMargin >= 0f && decisionIntervalSeconds > 0f) {
            "decider parameters invalid"
        }
    }

    /** Marks [actionName] as just executed, starting its cooldown. */
    public fun notifyExecuted(actionName: String) {
        val action = actions.firstOrNull { it.name == actionName } ?: return
        if (action.cooldownSeconds > 0f) {
            cooldownUntil[actionName] = time + action.cooldownSeconds
        }
    }

    public fun isOnCooldown(actionName: String): Boolean = (cooldownUntil[actionName] ?: Float.NEGATIVE_INFINITY) > time

    /**
     * Advances time and returns the action to run now (may be unchanged).
     * Between decision ticks the current action is returned as-is.
     */
    public fun decide(
        dt: Float,
        context: Map<String, Float>,
    ): UtilityAction {
        require(dt >= 0f) { "dt must be >= 0" }
        time += dt
        val current = currentAction
        if (current != null && time < nextDecisionAt && !isOnCooldown(current.name)) {
            return current
        }
        nextDecisionAt = time + decisionIntervalSeconds
        val available = actions.filter { !isOnCooldown(it.name) }
        val pool = if (available.isEmpty()) actions else available
        val ranking = UtilityScoring.rank(pool, context)
        lastRanking = ranking
        val best = ranking.first()
        if (current == null) {
            currentAction = best.action
            return best.action
        }
        val currentScore =
            ranking.firstOrNull { it.action.name == current.name }?.score
        val effectiveCurrent = (currentScore ?: 0f) + inertia
        if (best.action.name != current.name && best.score > effectiveCurrent + switchMargin) {
            currentAction = best.action
            switchCount++
            return best.action
        }
        return current
    }

    public fun reset() {
        currentAction = null
        cooldownUntil.clear()
        time = 0f
        nextDecisionAt = 0f
        switchCount = 0
    }
}

/**
 * Influence map over a grid: sources deposit influence that propagates to
 * neighbours with per-step decay; multiple layers (danger, faction control,
 * loot desirability) combine by weight. Queries find peaks, safest cells
 * and gradients for steering.
 */
public class InfluenceMap(
    public val width: Int,
    public val height: Int,
    public val decayPerStep: Float = 0.85f,
    public val propagationSteps: Int = 8,
) {
    private val layers = LinkedHashMap<String, FloatArray>()
    private val layerWeights = HashMap<String, Float>()

    init {
        require(width > 0 && height > 0) { "map dimensions must be > 0" }
        require(decayPerStep in 0f..1f) { "decay must be in [0, 1]" }
        require(propagationSteps >= 0) { "propagationSteps must be >= 0" }
    }

    private fun index(cell: GridCell): Int = cell.y * width + cell.x

    public fun layerNames(): List<String> = layers.keys.sorted()

    private fun layer(name: String): FloatArray = layers.getOrPut(name) { FloatArray(width * height) }

    public fun setLayerWeight(
        name: String,
        weight: Float,
    ) {
        require(weight.isFinite()) { "weight must be finite" }
        layer(name)
        layerWeights[name] = weight
    }

    /** Deposits [amount] at [cell] in [layerName] (before propagation). */
    public fun deposit(
        layerName: String,
        cell: GridCell,
        amount: Float,
    ) {
        require(cell.x in 0 until width && cell.y in 0 until height) { "cell out of bounds: $cell" }
        require(amount.isFinite()) { "amount must be finite" }
        layer(layerName)[index(cell)] += amount
    }

    public fun clear(layerName: String? = null) {
        if (layerName == null) {
            for (values in layers.values) values.fill(0f)
        } else {
            layers[layerName]?.fill(0f)
        }
    }

    /**
     * Propagates every layer: each step, a cell keeps the max of its value
     * and decayed neighbour values (flood-fill influence, order-free).
     */
    public fun propagate() {
        for (values in layers.values) {
            repeat(propagationSteps) {
                val next = values.copyOf()
                for (y in 0 until height) {
                    for (x in 0 until width) {
                        val i = y * width + x
                        var best = values[i]
                        if (x > 0) best = max(best, values[i - 1] * decayPerStep)
                        if (x < width - 1) best = max(best, values[i + 1] * decayPerStep)
                        if (y > 0) best = max(best, values[i - width] * decayPerStep)
                        if (y < height - 1) best = max(best, values[i + width] * decayPerStep)
                        next[i] = best
                    }
                }
                next.copyInto(values)
            }
        }
    }

    public fun valueAt(
        layerName: String,
        cell: GridCell,
    ): Float {
        if (cell.x !in 0 until width || cell.y !in 0 until height) return 0f
        return layers[layerName]?.get(index(cell)) ?: 0f
    }

    /** Weighted sum across layers at [cell]. */
    public fun combinedAt(cell: GridCell): Float {
        var sum = 0f
        for ((name, values) in layers) {
            if (cell.x in 0 until width && cell.y in 0 until height) {
                sum += values[index(cell)] * (layerWeights[name] ?: 1f)
            }
        }
        return sum
    }

    /** Cell with the highest combined influence (first in scan order). */
    public fun peakCell(): Pair<GridCell, Float> {
        var bestCell = GridCell(0, 0)
        var bestValue = Float.NEGATIVE_INFINITY
        for (y in 0 until height) {
            for (x in 0 until width) {
                val cell = GridCell(x, y)
                val value = combinedAt(cell)
                if (value > bestValue) {
                    bestValue = value
                    bestCell = cell
                }
            }
        }
        return bestCell to bestValue
    }

    /** Walkable cell with the lowest combined influence (safest spot). */
    public fun safestCell(grid: GridMap): Pair<GridCell, Float>? {
        var bestCell: GridCell? = null
        var bestValue = Float.POSITIVE_INFINITY
        for (y in 0 until min(height, grid.height)) {
            for (x in 0 until min(width, grid.width)) {
                val cell = GridCell(x, y)
                if (!grid.isWalkable(cell)) continue
                val value = combinedAt(cell)
                if (value < bestValue) {
                    bestValue = value
                    bestCell = cell
                }
            }
        }
        return bestCell?.let { it to bestValue }
    }

    /** Gradient of combined influence at [cell] (steer downhill to flee). */
    public fun gradientAt(cell: GridCell): Vec2 {
        val dx =
            combinedAt(GridCell(cell.x + 1, cell.y)) - combinedAt(GridCell(cell.x - 1, cell.y))
        val dy =
            combinedAt(GridCell(cell.x, cell.y + 1)) - combinedAt(GridCell(cell.x, cell.y - 1))
        return Vec2(dx * 0.5f, dy * 0.5f)
    }

    /** Front line: cells where two layers are near-equal and both strong. */
    public fun contestedCells(
        layerA: String,
        layerB: String,
        minStrength: Float,
        tolerance: Float = 0.15f,
    ): List<GridCell> {
        val result = mutableListOf<GridCell>()
        for (y in 0 until height) {
            for (x in 0 until width) {
                val cell = GridCell(x, y)
                val a = valueAt(layerA, cell)
                val b = valueAt(layerB, cell)
                if (a >= minStrength && b >= minStrength && abs(a - b) <= tolerance * max(a, b)) {
                    result.add(cell)
                }
            }
        }
        return result
    }
}

/**
 * Scent/trail perception: agents leave decaying scent deposits; trackers
 * follow the gradient uphill. Complements sight/hearing in [Perception]
 * for creatures that hunt by smell and for search behaviour after losing
 * visual contact.
 */
public class ScentTrail(
    public val width: Int,
    public val height: Int,
    public val decayPerSecond: Float = 0.08f,
) {
    private val deposits = FloatArray(width * height)
    private val depositAge = FloatArray(width * height) { Float.POSITIVE_INFINITY }

    init {
        require(width > 0 && height > 0) { "trail dimensions must be > 0" }
        require(decayPerSecond >= 0f) { "decay must be >= 0" }
    }

    private fun index(cell: GridCell): Int = cell.y * width + cell.x

    private fun inBounds(cell: GridCell): Boolean = cell.x in 0 until width && cell.y in 0 until height

    public fun deposit(
        cell: GridCell,
        strength: Float = 1f,
    ) {
        if (!inBounds(cell)) return
        val i = index(cell)
        deposits[i] = max(deposits[i], strength)
        depositAge[i] = 0f
    }

    public fun update(dt: Float) {
        require(dt >= 0f) { "dt must be >= 0" }
        val factor = exp(-decayPerSecond * dt)
        for (i in deposits.indices) {
            deposits[i] *= factor
            if (deposits[i] < 1e-4f) deposits[i] = 0f
            if (depositAge[i].isFinite()) depositAge[i] += dt
        }
    }

    public fun strengthAt(cell: GridCell): Float = if (inBounds(cell)) deposits[index(cell)] else 0f

    public fun ageAt(cell: GridCell): Float = if (inBounds(cell)) depositAge[index(cell)] else Float.POSITIVE_INFINITY

    /**
     * Next cell a tracker at [cell] should move to: the strongest scented
     * neighbour (freshest on ties), or null when the trail is cold.
     */
    public fun followStep(
        cell: GridCell,
        minStrength: Float = 0.02f,
    ): GridCell? {
        var best: GridCell? = null
        var bestStrength = minStrength
        var bestAge = Float.POSITIVE_INFINITY
        for (dy in -1..1) {
            for (dx in -1..1) {
                if (dx == 0 && dy == 0) continue
                val neighbour = GridCell(cell.x + dx, cell.y + dy)
                val strength = strengthAt(neighbour)
                val age = ageAt(neighbour)
                if (strength > bestStrength || (strength == bestStrength && age < bestAge)) {
                    if (strength >= minStrength) {
                        best = neighbour
                        bestStrength = strength
                        bestAge = age
                    }
                }
            }
        }
        return best
    }

    /** Freshest deposit cell overall (where the quarry most recently was). */
    public fun freshestCell(): GridCell? {
        var best: GridCell? = null
        var bestAge = Float.POSITIVE_INFINITY
        var bestStrength = 0f
        for (y in 0 until height) {
            for (x in 0 until width) {
                val cell = GridCell(x, y)
                val strength = strengthAt(cell)
                val age = ageAt(cell)
                if (strength > 0f &&
                    (age < bestAge || (age == bestAge && strength > bestStrength))
                ) {
                    bestAge = age
                    bestStrength = strength
                    best = cell
                }
            }
        }
        return best
    }
}
