package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostFunctionDoc
import dev.ma3d.rotlang.HostParameter
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostSignature
import dev.ma3d.rotlang.RotValue
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Gameplay math for Rotlang scripts: the curves designers actually tune —
 * damage falloff, armor mitigation, XP curves, crit/combo scaling, threat,
 * cooldown fractions, weighted table picks and piecewise curve sampling.
 *
 * Every function is pure and total over its documented domain (inputs are
 * clamped rather than producing NaN), because a tuning script must never
 * crash a running game over an out-of-range designer value. Determinism is
 * exact: same inputs, same bits, on every JVM.
 */
public object RotGame {
    /**
     * Damage multiplier by distance: 1 inside [fullDamageRange], linear
     * down to [minMultiplier] at [maxRange], flat beyond. The standard
     * hitscan/projectile falloff curve.
     */
    public fun damageFalloff(
        distance: Double,
        fullDamageRange: Double,
        maxRange: Double,
        minMultiplier: Double,
    ): Double {
        val d = max(0.0, distance)
        val full = max(0.0, fullDamageRange)
        val maxR = max(full, maxRange)
        val floor = minMultiplier.coerceIn(0.0, 1.0)
        if (maxR == full) return if (d < full) 1.0 else floor
        if (d <= full) return 1.0
        if (d >= maxR) return floor
        val t = (d - full) / (maxR - full)
        return 1.0 + (floor - 1.0) * t
    }

    /**
     * Fraction of damage that gets through [armor] points using the
     * diminishing-returns form `k / (k + armor)`: armor = k halves damage,
     * and no finite armor reaches immunity.
     */
    public fun armorMitigation(
        armor: Double,
        constant: Double,
    ): Double {
        val a = max(0.0, armor)
        val k = max(1e-9, constant)
        return k / (k + a)
    }

    /** Damage after armor: `raw * armorMitigation(armor, constant)`. */
    public fun mitigatedDamage(
        rawDamage: Double,
        armor: Double,
        constant: Double,
    ): Double = max(0.0, rawDamage) * armorMitigation(armor, constant)

    /**
     * XP required to go from [level] to level+1:
     * `base * growth^(level-1)`, rounded. Level is clamped to >= 1.
     */
    public fun xpForLevel(
        level: Double,
        base: Double,
        growth: Double,
    ): Double {
        val lvl = max(1.0, level)
        val b = max(0.0, base)
        val g = max(1.0, growth)
        return kotlin.math.round(b * g.pow(lvl - 1.0))
    }

    /** Total XP to reach [level] from level 1 (sum of [xpForLevel]). */
    public fun totalXpForLevel(
        level: Double,
        base: Double,
        growth: Double,
    ): Double {
        val target = max(1, level.toInt())
        var total = 0.0
        for (lvl in 1 until target) {
            total += xpForLevel(lvl.toDouble(), base, growth)
        }
        return total
    }

    /** Level reached with [totalXp] accumulated XP under the same curve. */
    public fun levelForXp(
        totalXp: Double,
        base: Double,
        growth: Double,
        maxLevel: Double,
    ): Double {
        val cap = max(1, maxLevel.toInt())
        var level = 1
        var remaining = max(0.0, totalXp)
        while (level < cap) {
            val needed = xpForLevel(level.toDouble(), base, growth)
            if (remaining < needed) break
            remaining -= needed
            level++
        }
        return level.toDouble()
    }

    /** Expected damage including crit chance: `base * (1 + chance * (mult - 1))`. */
    public fun expectedCritDamage(
        baseDamage: Double,
        critChance: Double,
        critMultiplier: Double,
    ): Double {
        val chance = critChance.coerceIn(0.0, 1.0)
        val mult = max(1.0, critMultiplier)
        return max(0.0, baseDamage) * (1.0 + chance * (mult - 1.0))
    }

    /**
     * Combo multiplier: grows by [perHit] per combo count, capped at
     * [maxMultiplier]. Combo counts below 1 give 1.
     */
    public fun comboMultiplier(
        comboCount: Double,
        perHit: Double,
        maxMultiplier: Double,
    ): Double {
        val count = max(0.0, comboCount)
        val cap = max(1.0, maxMultiplier)
        return min(cap, 1.0 + max(0.0, count - 1.0) * max(0.0, perHit))
    }

    /** Cooldown progress 0..1: 1 means ready. */
    public fun cooldownFraction(
        elapsedTicks: Double,
        cooldownTicks: Double,
    ): Double {
        if (cooldownTicks <= 0.0) return 1.0
        return (elapsedTicks / cooldownTicks).coerceIn(0.0, 1.0)
    }

    /**
     * Threat score for target selection: damage dealt dominates, proximity
     * and low health add. All inputs normalized by the caller.
     */
    public fun threatScore(
        damageDealt: Double,
        proximity01: Double,
        targetHealth01: Double,
    ): Double {
        val proximity = proximity01.coerceIn(0.0, 1.0)
        val health = targetHealth01.coerceIn(0.0, 1.0)
        return max(0.0, damageDealt) + proximity * 25.0 + (1.0 - health) * 15.0
    }

    /**
     * Spawn budget for a wave: linear growth with a periodic spike every
     * [spikeEvery] waves, capped. Mirrors the arena sample's tuning curve
     * as a reusable primitive.
     */
    public fun waveBudget(
        wave: Double,
        base: Double,
        perWave: Double,
        spikeEvery: Double,
        spikeBonus: Double,
        cap: Double,
    ): Double {
        val w = max(1.0, wave)
        var budget = max(0.0, base) + (w - 1.0) * max(0.0, perWave)
        val every = spikeEvery.toInt()
        if (every > 0 && w.toInt() % every == 0) budget += max(0.0, spikeBonus)
        return min(max(0.0, cap), budget)
    }

    /** Regeneration amount for one tick, suppressed while recently damaged. */
    public fun regenAmount(
        maxHealth: Double,
        fractionPerSecond: Double,
        dtSeconds: Double,
        ticksSinceDamage: Double,
        delayTicks: Double,
    ): Double {
        if (ticksSinceDamage < delayTicks) return 0.0
        return max(0.0, maxHealth) * max(0.0, fractionPerSecond) * max(0.0, dtSeconds)
    }

    /** Knockback impulse magnitude with mass resistance and a cap. */
    public fun knockbackImpulse(
        force: Double,
        targetMass: Double,
        maxImpulse: Double,
    ): Double {
        val mass = max(0.01, targetMass)
        return min(max(0.0, maxImpulse), max(0.0, force) / sqrt(mass))
    }

    /**
     * Deterministic weighted pick: [roll] in [0, 1) selects an index of
     * [weights] proportionally. Negative weights count as zero; an all-zero
     * table picks index 0. The caller supplies the roll from its seeded
     * RNG, keeping this function pure and replay-safe.
     */
    public fun weightedPickIndex(
        weights: List<Double>,
        roll: Double,
    ): Int {
        require(weights.isNotEmpty()) { "weightedPickIndex needs at least one weight" }
        val cleaned = weights.map { max(0.0, it) }
        val total = cleaned.sum()
        if (total <= 0.0) return 0
        var threshold = roll.coerceIn(0.0, 1.0 - 1e-12) * total
        for ((index, weight) in cleaned.withIndex()) {
            threshold -= weight
            if (threshold < 0.0) return index
        }
        return cleaned.size - 1
    }

    /**
     * Piecewise-linear curve sampling: [points] is a flat list
     * `[x0, y0, x1, y1, ...]` with increasing x; outside the range the end
     * values hold. The designer's tuning-curve primitive.
     */
    public fun curveSample(
        points: List<Double>,
        x: Double,
    ): Double {
        require(points.size >= 2 && points.size % 2 == 0) {
            "curveSample points must be x/y pairs"
        }
        val count = points.size / 2
        if (x <= points[0]) return points[1]
        if (x >= points[(count - 1) * 2]) return points[(count - 1) * 2 + 1]
        for (i in 0 until count - 1) {
            val x0 = points[i * 2]
            val y0 = points[i * 2 + 1]
            val x1 = points[(i + 1) * 2]
            val y1 = points[(i + 1) * 2 + 1]
            if (x in x0..x1) {
                if (x1 == x0) return y1
                val t = (x - x0) / (x1 - x0)
                return y0 + (y1 - y0) * t
            }
        }
        return points[(count - 1) * 2 + 1]
    }

    /** Health fraction with a low-health warning threshold helper. */
    public fun healthFraction(
        health: Double,
        maxHealth: Double,
    ): Double {
        if (maxHealth <= 0.0) return 0.0
        return (health / maxHealth).coerceIn(0.0, 1.0)
    }

    /** Score value scaled by accuracy/combo style multipliers, floored. */
    public fun scaledScore(
        baseScore: Double,
        multiplier: Double,
    ): Double = kotlin.math.floor(max(0.0, baseScore) * max(0.0, multiplier))
}

internal fun registerGameLib(registry: HostRegistry): List<HostFunctionDoc> {
    val docs = mutableListOf<HostFunctionDoc>()

    fun floatFn(
        name: String,
        params: List<String>,
        summary: String,
        body: (List<Double>) -> Double,
    ) {
        registry.register(
            HostSignature(name, params.map { HostParameter(it, "Float") }, "Float"),
        ) { args ->
            RotValue.FloatValue(
                body(
                    args.map {
                        when (it) {
                            is RotValue.FloatValue -> it.value
                            is RotValue.IntValue -> it.value.toDouble()
                            else -> throw IllegalArgumentException("expected a number")
                        }
                    },
                ),
            )
        }
        docs +=
            HostFunctionDoc(
                name,
                "game",
                summary,
                "$name(${params.joinToString(", ") { "$it: Float" }}) -> Float",
            )
    }

    fun numberList(value: RotValue): List<Double> {
        val list =
            value as? RotValue.ListValue
                ?: throw IllegalArgumentException("expected a list of numbers")
        return list.values.map {
            when (it) {
                is RotValue.FloatValue -> it.value
                is RotValue.IntValue -> it.value.toDouble()
                else -> throw IllegalArgumentException("expected a list of numbers")
            }
        }
    }

    floatFn(
        "damageFalloff",
        listOf("distance", "fullRange", "maxRange", "minMultiplier"),
        "Damage multiplier by distance with linear falloff",
    ) { RotGame.damageFalloff(it[0], it[1], it[2], it[3]) }
    floatFn("armorMitigation", listOf("armor", "constant"), "Fraction of damage through armor") {
        RotGame.armorMitigation(it[0], it[1])
    }
    floatFn(
        "mitigatedDamage",
        listOf("rawDamage", "armor", "constant"),
        "Damage after armor mitigation",
    ) { RotGame.mitigatedDamage(it[0], it[1], it[2]) }
    floatFn("xpForLevel", listOf("level", "base", "growth"), "XP to advance from a level") {
        RotGame.xpForLevel(it[0], it[1], it[2])
    }
    floatFn("totalXpForLevel", listOf("level", "base", "growth"), "Total XP to reach a level") {
        RotGame.totalXpForLevel(it[0], it[1], it[2])
    }
    floatFn(
        "levelForXp",
        listOf("totalXp", "base", "growth", "maxLevel"),
        "Level reached with accumulated XP",
    ) { RotGame.levelForXp(it[0], it[1], it[2], it[3]) }
    floatFn(
        "expectedCritDamage",
        listOf("baseDamage", "critChance", "critMultiplier"),
        "Expected damage including crits",
    ) { RotGame.expectedCritDamage(it[0], it[1], it[2]) }
    floatFn(
        "comboMultiplier",
        listOf("comboCount", "perHit", "maxMultiplier"),
        "Combo damage/score multiplier",
    ) { RotGame.comboMultiplier(it[0], it[1], it[2]) }
    floatFn(
        "cooldownFraction",
        listOf("elapsedTicks", "cooldownTicks"),
        "Cooldown progress 0..1 (1 = ready)",
    ) { RotGame.cooldownFraction(it[0], it[1]) }
    floatFn(
        "threatScore",
        listOf("damageDealt", "proximity01", "targetHealth01"),
        "AI threat score for target selection",
    ) { RotGame.threatScore(it[0], it[1], it[2]) }
    floatFn(
        "waveBudget",
        listOf("wave", "base", "perWave", "spikeEvery", "spikeBonus", "cap"),
        "Spawn budget for a wave with periodic spikes",
    ) { RotGame.waveBudget(it[0], it[1], it[2], it[3], it[4], it[5]) }
    floatFn(
        "regenAmount",
        listOf("maxHealth", "fractionPerSecond", "dtSeconds", "ticksSinceDamage", "delayTicks"),
        "Health regenerated this tick",
    ) { RotGame.regenAmount(it[0], it[1], it[2], it[3], it[4]) }
    floatFn(
        "knockbackImpulse",
        listOf("force", "targetMass", "maxImpulse"),
        "Knockback impulse with mass resistance",
    ) { RotGame.knockbackImpulse(it[0], it[1], it[2]) }
    floatFn("healthFraction", listOf("health", "maxHealth"), "Health fraction 0..1") {
        RotGame.healthFraction(it[0], it[1])
    }
    floatFn("scaledScore", listOf("baseScore", "multiplier"), "Floored scaled score") {
        RotGame.scaledScore(it[0], it[1])
    }

    registry.register(
        HostSignature(
            "weightedPickIndex",
            listOf(HostParameter("weights", "List"), HostParameter("roll", "Float")),
            "Int",
        ),
    ) { args ->
        val roll =
            when (val value = args[1]) {
                is RotValue.FloatValue -> value.value
                is RotValue.IntValue -> value.value.toDouble()
                else -> throw IllegalArgumentException("roll must be a number")
            }
        RotValue.IntValue(RotGame.weightedPickIndex(numberList(args[0]), roll).toLong())
    }
    docs +=
        HostFunctionDoc(
            "weightedPickIndex",
            "game",
            "Deterministic weighted table pick from a caller-supplied roll",
            "weightedPickIndex(weights: List, roll: Float) -> Int",
        )

    registry.register(
        HostSignature(
            "curveSample",
            listOf(HostParameter("points", "List"), HostParameter("x", "Float")),
            "Float",
        ),
    ) { args ->
        val x =
            when (val value = args[1]) {
                is RotValue.FloatValue -> value.value
                is RotValue.IntValue -> value.value.toDouble()
                else -> throw IllegalArgumentException("x must be a number")
            }
        RotValue.FloatValue(RotGame.curveSample(numberList(args[0]), x))
    }
    docs +=
        HostFunctionDoc(
            "curveSample",
            "game",
            "Piecewise-linear tuning curve sample from flat x/y pairs",
            "curveSample(points: List, x: Float) -> Float",
        )
    return docs
}
