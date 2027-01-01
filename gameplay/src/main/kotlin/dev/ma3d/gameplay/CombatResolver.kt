package dev.ma3d.gameplay

import kotlin.math.max
import kotlin.math.min

// Combat resolution: the deterministic pipeline between "attacker swings"
// and "defender loses health".
//
// Stages, in order: hit table (miss / dodge / parry / block / glance /
// critical / normal, one seeded roll), damage scaling (execute bonus,
// vulnerability), mitigation via [Resistances], absorb shields (pools with
// their own expiry and type filters), health, lifesteal, threat generation
// and a combat log entry. Every random decision draws from the caller's
// [DeterministicRng], so a fight replays identically from its seed -- the
// same requirement rollback netcode puts on physics.
//
// Also here: a threat table with decay and target-switch hysteresis (the
// MMO aggro model), and diminishing returns for crowd control so chain-stun
// locks are impossible by construction.

/** Outcome of the hit-table roll. */
public enum class HitOutcome {
    MISS,
    DODGE,
    PARRY,
    BLOCK,
    GLANCE,
    CRITICAL,
    NORMAL,
}

/**
 * Attacker/defender combat ratings as fractions in [0, 1]. The hit table is
 * single-roll (classic MMO): outcomes are laid out in priority order and one
 * uniform roll selects among them; critical chance only applies to the
 * remaining probability mass, exactly like the table it models.
 */
public data class CombatRatings(
    public val missChance: Float = 0.05f,
    public val dodgeChance: Float = 0.05f,
    public val parryChance: Float = 0.05f,
    public val blockChance: Float = 0.05f,
    /** Fraction of damage removed when blocked. */
    public val blockReduction: Float = 0.3f,
    public val glanceChance: Float = 0f,
    /** Fraction of damage removed on a glancing blow. */
    public val glanceReduction: Float = 0.25f,
    public val criticalChance: Float = 0.15f,
    /** Critical damage multiplier (1.5 = +50%). */
    public val criticalMultiplier: Float = 1.5f,
) {
    init {
        for (chance in listOf(missChance, dodgeChance, parryChance, blockChance, glanceChance, criticalChance)) {
            require(chance in 0f..1f) { "combat chances must be in [0,1]" }
        }
        require(blockReduction in 0f..1f && glanceReduction in 0f..1f) { "reductions must be in [0,1]" }
        require(criticalMultiplier >= 1f) { "criticalMultiplier must be >= 1" }
    }

    /** Probability the attack connects at all (not miss/dodge/parry). */
    public fun connectChance(): Float = max(0f, 1f - missChance - dodgeChance - parryChance)

    /** Expected damage multiplier over the whole table (theorycrafting). */
    public fun expectedMultiplier(): Float {
        var remaining = 1f
        var expected = 0f

        fun consume(
            chance: Float,
            multiplier: Float,
        ) {
            val slice = min(chance, remaining)
            expected += slice * multiplier
            remaining -= slice
        }
        consume(missChance, 0f)
        consume(dodgeChance, 0f)
        consume(parryChance, 0f)
        consume(blockChance, 1f - blockReduction)
        consume(glanceChance, 1f - glanceReduction)
        consume(criticalChance, criticalMultiplier)
        expected += remaining * 1f
        return expected
    }
}

/** One absorb shield pool on a defender. */
public class AbsorbShield(
    public val id: String,
    amount: Float,
    public val expiresAtSeconds: Float = Float.POSITIVE_INFINITY,
    /** Damage types this shield absorbs; empty means all. */
    public val absorbsTypes: Set<DamageType> = emptySet(),
    public val sourceId: Int = -1,
) {
    public var remaining: Float = amount
        internal set

    init {
        require(id.isNotBlank()) { "shield id must not be blank" }
        require(amount > 0f) { "shield amount must be positive" }
    }

    public fun absorbs(type: DamageType): Boolean = absorbsTypes.isEmpty() || type in absorbsTypes

    public fun isExpired(nowSeconds: Float): Boolean = remaining <= 0f || nowSeconds >= expiresAtSeconds
}

/** Mutable combat state of one entity (health, shields, vulnerability). */
public class CombatEntity(
    public val id: Int,
    public val maxHealth: Float,
    health: Float = maxHealth,
    public val resistances: Resistances = Resistances(),
    public val ratings: CombatRatings = CombatRatings(),
) {
    public var health: Float = health.coerceIn(0f, maxHealth)
        internal set

    /** Damage-taken multiplier from debuffs (1 = normal, 1.2 = +20% taken). */
    public var vulnerabilityMultiplier: Float = 1f

    /** Fraction of damage dealt returned as healing to this combatant. */
    public var lifestealFraction: Float = 0f

    private val shields: MutableList<AbsorbShield> = mutableListOf()

    init {
        require(maxHealth > 0f) { "maxHealth must be positive" }
    }

    public val isAlive: Boolean
        get() = health > 0f

    public val healthFraction: Float
        get() = health / maxHealth

    public fun shields(): List<AbsorbShield> = shields.toList()

    public fun totalShield(): Float = shields.sumOf { it.remaining.toDouble() }.toFloat()

    /** Effective health including shields (UI bars, execute thresholds). */
    public fun effectiveHealth(): Float = health + totalShield()

    public fun addShield(shield: AbsorbShield) {
        shields.removeAll { it.id == shield.id }
        shields.add(shield)
    }

    /** Removes expired/depleted shields; returns how many were removed. */
    public fun pruneShields(nowSeconds: Float): Int {
        val before = shields.size
        shields.removeAll { it.isExpired(nowSeconds) }
        return before - shields.size
    }

    /**
     * Absorbs up to [amount] of [type] damage through shields, oldest first.
     * Returns the amount that passed through to health.
     */
    public fun absorbThroughShields(
        amount: Float,
        type: DamageType,
        nowSeconds: Float,
    ): Float {
        pruneShields(nowSeconds)
        var remaining = amount
        for (shield in shields) {
            if (remaining <= 0f) break
            if (!shield.absorbs(type)) continue
            val absorbed = min(shield.remaining, remaining)
            shield.remaining -= absorbed
            remaining -= absorbed
        }
        pruneShields(nowSeconds)
        return remaining
    }

    /** Heals, clamped to max health; returns the amount actually healed. */
    public fun heal(amount: Float): Float {
        require(amount >= 0f) { "heal amount must be >= 0" }
        if (!isAlive) return 0f
        val healed = min(amount, maxHealth - health)
        health += healed
        return healed
    }

    internal fun applyHealthDamage(amount: Float): Float {
        val dealt = min(amount, health)
        health -= dealt
        return dealt
    }

    /** Revives to a fraction of max health (respawn, resurrection). */
    public fun revive(healthFraction: Float = 0.5f) {
        require(healthFraction in 0f..1f) { "healthFraction must be in [0,1]" }
        health = maxHealth * healthFraction
        shields.clear()
    }
}

/** Full record of one resolved attack. */
public data class CombatEvent(
    public val tick: Long,
    public val attackerId: Int,
    public val defenderId: Int,
    public val outcome: HitOutcome,
    public val damageType: DamageType,
    /** Damage before mitigation (after hit-table scaling). */
    public val rawDamage: Float,
    /** Damage after resistances/armour. */
    public val mitigatedDamage: Float,
    /** Amount soaked by shields. */
    public val absorbedDamage: Float,
    /** Amount that actually removed health. */
    public val healthDamage: Float,
    public val defenderHealthAfter: Float,
    public val killed: Boolean,
    public val lifestealHealing: Float,
    public val threatGenerated: Float,
)

/** An attack request. */
public data class AttackRequest(
    public val baseDamage: Float,
    public val damageType: DamageType = DamageType.PHYSICAL,
    /** Extra damage fraction when the target is below [executeThreshold]. */
    public val executeBonusFraction: Float = 0f,
    public val executeThreshold: Float = 0.25f,
    /** Threat multiplier (tank stance 3x, stealth opener 0.5x). */
    public val threatMultiplier: Float = 1f,
    /** Flat threat added regardless of damage (taunts). */
    public val flatThreat: Float = 0f,
    /** Skip the hit table (damage-over-time ticks, environmental damage). */
    public val unavoidable: Boolean = false,
) {
    init {
        require(baseDamage.isFinite() && baseDamage >= 0f) { "baseDamage must be >= 0" }
        require(executeThreshold in 0f..1f) { "executeThreshold must be in [0,1]" }
        require(threatMultiplier >= 0f) { "threatMultiplier must be >= 0" }
    }
}

/**
 * The resolver. Stateless apart from the combat log; all randomness comes
 * from the caller's RNG so fights are reproducible.
 */
public class CombatResolver(
    public val logCapacity: Int = 512,
) {
    private val log: ArrayDeque<CombatEvent> = ArrayDeque()

    public fun combatLog(): List<CombatEvent> = log.toList()

    public fun clearLog() {
        log.clear()
    }

    /** Single-roll hit table. */
    public fun rollHitTable(
        ratings: CombatRatings,
        rng: DeterministicRng,
    ): HitOutcome {
        var roll = rng.nextFloat()

        fun consume(chance: Float): Boolean {
            if (roll < chance) return true
            roll -= chance
            return false
        }
        return when {
            consume(ratings.missChance) -> HitOutcome.MISS
            consume(ratings.dodgeChance) -> HitOutcome.DODGE
            consume(ratings.parryChance) -> HitOutcome.PARRY
            consume(ratings.blockChance) -> HitOutcome.BLOCK
            consume(ratings.glanceChance) -> HitOutcome.GLANCE
            consume(ratings.criticalChance) -> HitOutcome.CRITICAL
            else -> HitOutcome.NORMAL
        }
    }

    /**
     * Resolves one attack from [attacker] to [defender] at simulation time
     * [nowSeconds] / [tick]. Mutates defender health/shields and attacker
     * health (lifesteal); returns the full event for UI, threat and logs.
     */
    public fun resolve(
        attacker: CombatEntity,
        defender: CombatEntity,
        request: AttackRequest,
        rng: DeterministicRng,
        tick: Long = 0L,
        nowSeconds: Float = 0f,
    ): CombatEvent {
        val outcome =
            if (request.unavoidable) {
                HitOutcome.NORMAL
            } else {
                rollHitTable(defender.ratings, rng)
            }
        val hitMultiplier =
            when (outcome) {
                HitOutcome.MISS, HitOutcome.DODGE, HitOutcome.PARRY -> 0f
                HitOutcome.BLOCK -> 1f - defender.ratings.blockReduction
                HitOutcome.GLANCE -> 1f - defender.ratings.glanceReduction
                HitOutcome.CRITICAL -> defender.ratings.criticalMultiplier
                HitOutcome.NORMAL -> 1f
            }
        var rawDamage = request.baseDamage * hitMultiplier
        if (defender.healthFraction <= request.executeThreshold) {
            rawDamage *= (1f + request.executeBonusFraction)
        }
        rawDamage *= defender.vulnerabilityMultiplier
        val mitigated =
            if (rawDamage <= 0f || !defender.isAlive) {
                0f
            } else {
                defender.resistances.mitigate(
                    DamagePacket(rawDamage, request.damageType, attacker.id, outcome == HitOutcome.CRITICAL),
                )
            }
        val wasAlive = defender.isAlive
        val throughShields = defender.absorbThroughShields(mitigated, request.damageType, nowSeconds)
        val absorbed = mitigated - throughShields
        val healthDamage = defender.applyHealthDamage(throughShields)
        val killed = wasAlive && !defender.isAlive
        val lifesteal =
            if (attacker.isAlive && attacker.lifestealFraction > 0f) {
                attacker.heal(healthDamage * attacker.lifestealFraction)
            } else {
                0f
            }
        val threat = healthDamage * request.threatMultiplier + request.flatThreat
        val event =
            CombatEvent(
                tick = tick,
                attackerId = attacker.id,
                defenderId = defender.id,
                outcome = outcome,
                damageType = request.damageType,
                rawDamage = rawDamage,
                mitigatedDamage = mitigated,
                absorbedDamage = absorbed,
                healthDamage = healthDamage,
                defenderHealthAfter = defender.health,
                killed = killed,
                lifestealHealing = lifesteal,
                threatGenerated = threat,
            )
        log.addLast(event)
        while (log.size > logCapacity) log.removeFirst()
        return event
    }

    /** Total health damage dealt by [attackerId] in the retained log. */
    public fun damageDealtBy(attackerId: Int): Float =
        log.filter { it.attackerId == attackerId }.sumOf { it.healthDamage.toDouble() }.toFloat()

    /** Damage per second of [attackerId] over a tick window. */
    public fun dps(
        attackerId: Int,
        fromTick: Long,
        toTick: Long,
        ticksPerSecond: Float,
    ): Float {
        require(ticksPerSecond > 0f && toTick > fromTick) { "invalid dps window" }
        val damage =
            log
                .filter { it.attackerId == attackerId && it.tick in fromTick until toTick }
                .sumOf { it.healthDamage.toDouble() }
        val seconds = (toTick - fromTick) / ticksPerSecond
        return (damage / seconds).toFloat()
    }
}

/**
 * Threat (aggro) table for one enemy: who it wants to attack and why.
 * Threat decays over time, healing generates threat at a reduced rate, and
 * target switches require the challenger to exceed the current target by a
 * margin (hysteresis), so the enemy does not flip-flop between two
 * near-equal attackers every tick.
 */
public class ThreatTable(
    public val switchMarginFraction: Float = 0.1f,
    public val decayPerSecond: Float = 0f,
    public val healingThreatFraction: Float = 0.5f,
) {
    private val threat: MutableMap<Int, Float> = mutableMapOf()

    public var currentTarget: Int = -1
        private set

    init {
        require(switchMarginFraction >= 0f) { "switch margin must be >= 0" }
        require(decayPerSecond >= 0f) { "decay must be >= 0" }
    }

    public fun threatOf(entityId: Int): Float = threat[entityId] ?: 0f

    public fun addThreat(
        entityId: Int,
        amount: Float,
    ) {
        require(amount.isFinite()) { "threat amount must be finite" }
        threat[entityId] = max(0f, threatOf(entityId) + amount)
        reevaluateTarget()
    }

    /** Healing an ally generates threat on enemies watching the healer. */
    public fun addHealingThreat(
        healerId: Int,
        healingDone: Float,
    ) {
        addThreat(healerId, healingDone * healingThreatFraction)
    }

    /** Taunt: jump to the top of the table by [margin] over the leader. */
    public fun taunt(entityId: Int) {
        val leaderThreat = threat.values.maxOrNull() ?: 0f
        threat[entityId] = leaderThreat * (1f + switchMarginFraction) + 1f
        currentTarget = entityId
    }

    /** Drops an entity (death, stealth, leaving combat). */
    public fun remove(entityId: Int) {
        threat.remove(entityId)
        if (currentTarget == entityId) {
            currentTarget = highestThreatEntity() ?: -1
        }
    }

    /** Multiplies one entity's threat (threat-drop abilities, feign death). */
    public fun scaleThreat(
        entityId: Int,
        factor: Float,
    ) {
        require(factor >= 0f) { "factor must be >= 0" }
        if (entityId in threat) {
            threat[entityId] = threatOf(entityId) * factor
            reevaluateTarget()
        }
    }

    /** Decays all threat; call once per tick with the fixed dt. */
    public fun update(dt: Float) {
        require(dt >= 0f) { "dt must be >= 0" }
        if (decayPerSecond <= 0f || dt == 0f) return
        val factor = max(0f, 1f - decayPerSecond * dt)
        for (entityId in threat.keys.toList()) {
            threat[entityId] = threatOf(entityId) * factor
        }
        threat.entries.removeAll { it.value <= 0.001f }
        if (currentTarget !in threat) {
            currentTarget = highestThreatEntity() ?: -1
        }
    }

    public fun highestThreatEntity(): Int? = threat.entries.maxWithOrNull(compareBy({ it.value }, { -it.key }))?.key

    /** Ranked threat list, highest first (UI threat meter). */
    public fun ranking(): List<Pair<Int, Float>> =
        threat.entries
            .sortedWith(compareByDescending<Map.Entry<Int, Float>> { it.value }.thenBy { it.key })
            .map { it.key to it.value }

    public fun clear() {
        threat.clear()
        currentTarget = -1
    }

    private fun reevaluateTarget() {
        val leader =
            highestThreatEntity() ?: run {
                currentTarget = -1
                return
            }
        if (currentTarget == -1 || currentTarget !in threat) {
            currentTarget = leader
            return
        }
        if (leader != currentTarget &&
            threatOf(leader) > threatOf(currentTarget) * (1f + switchMarginFraction)
        ) {
            currentTarget = leader
        }
    }
}

/** Crowd-control categories with independent diminishing-return tracks. */
public enum class CrowdControlKind {
    STUN,
    ROOT,
    SLOW,
    SILENCE,
    FEAR,
    KNOCKBACK,
}

/**
 * Diminishing returns: repeated CC of the same kind within the reset window
 * applies at 100%, 50%, 25%, then immunity. This is the rule that makes
 * chain-stun locks impossible while keeping the first stun at full value.
 */
public class DiminishingReturns(
    public val resetWindowSeconds: Float = 15f,
    public val multipliers: List<Float> = listOf(1f, 0.5f, 0.25f, 0f),
) {
    private val applications: MutableMap<CrowdControlKind, MutableList<Float>> = mutableMapOf()

    init {
        require(resetWindowSeconds > 0f) { "reset window must be positive" }
        require(multipliers.isNotEmpty() && multipliers.all { it in 0f..1f }) {
            "multipliers must be in [0,1]"
        }
    }

    /**
     * Applies CC of [kind] with base [durationSeconds] at [nowSeconds];
     * returns the effective duration (0 when immune). Records the
     * application even at reduced duration, like the games this models.
     */
    public fun apply(
        kind: CrowdControlKind,
        durationSeconds: Float,
        nowSeconds: Float,
    ): Float {
        require(durationSeconds >= 0f) { "duration must be >= 0" }
        val history = applications.getOrPut(kind) { mutableListOf() }
        history.removeAll { nowSeconds - it > resetWindowSeconds }
        val index = min(history.size, multipliers.size - 1)
        val multiplier = multipliers[index]
        history.add(nowSeconds)
        return durationSeconds * multiplier
    }

    /** Current multiplier the next application of [kind] would get. */
    public fun nextMultiplier(
        kind: CrowdControlKind,
        nowSeconds: Float,
    ): Float {
        val history = applications[kind] ?: return multipliers.first()
        val recent = history.count { nowSeconds - it <= resetWindowSeconds }
        return multipliers[min(recent, multipliers.size - 1)]
    }

    public fun isImmune(
        kind: CrowdControlKind,
        nowSeconds: Float,
    ): Boolean = nextMultiplier(kind, nowSeconds) <= 0f

    /** Seconds until [kind] fully resets (0 when already reset). */
    public fun resetIn(
        kind: CrowdControlKind,
        nowSeconds: Float,
    ): Float {
        val history = applications[kind] ?: return 0f
        val last = history.maxOrNull() ?: return 0f
        return max(0f, resetWindowSeconds - (nowSeconds - last))
    }

    public fun clear() {
        applications.clear()
    }
}
