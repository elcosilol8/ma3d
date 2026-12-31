package dev.ma3d.gameplay

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * Abilities with cooldowns/charges/casting, tactical AI (cover evaluation,
 * flanking, suppression, squad roles) and a difficulty director that paces
 * encounters from measured player performance. All decisions are pure
 * functions of explicit inputs plus an injected [DeterministicRng], so AI
 * behaviour replays identically in tests and replays.
 */

/** Targeting shape of an ability. */
public enum class AbilityTargeting {
    SELF,
    SINGLE_ENEMY,
    SINGLE_ALLY,
    GROUND_AREA,
    CONE,
    LINE,
}

/** Static definition of an ability. */
public data class AbilityDef(
    public val id: String,
    public val name: String,
    public val cooldownSeconds: Float,
    public val maxCharges: Int = 1,
    /** Resource (mana/energy) cost, paid at cast start. */
    public val resourceCost: Float = 0f,
    /** Cast time; 0 = instant. Interrupted by damage when [interruptible]. */
    public val castSeconds: Float = 0f,
    /** Channel duration after cast; ticks every [channelTickSeconds]. */
    public val channelSeconds: Float = 0f,
    public val channelTickSeconds: Float = 0.5f,
    public val range: Float = 10f,
    public val targeting: AbilityTargeting = AbilityTargeting.SINGLE_ENEMY,
    /** Global cooldown triggered on use (0 = none). */
    public val globalCooldownSeconds: Float = 0f,
    public val interruptible: Boolean = true,
    /** Status effect applied on completion, if any. */
    public val appliesEffectId: String? = null,
    /** Combo tag: abilities with the same tag chain (see [ComboTracker]). */
    public val comboTag: String? = null,
) {
    init {
        require(id.isNotBlank() && name.isNotBlank()) { "ability id/name must not be blank" }
        require(cooldownSeconds >= 0f) { "cooldownSeconds must be >= 0" }
        require(maxCharges >= 1) { "maxCharges must be >= 1" }
        require(resourceCost >= 0f && castSeconds >= 0f && channelSeconds >= 0f) {
            "cost/cast/channel must be >= 0"
        }
        require(channelTickSeconds > 0f) { "channelTickSeconds must be > 0" }
        require(range > 0f && globalCooldownSeconds >= 0f) { "range/gcd invalid" }
    }

    public val isInstant: Boolean get() = castSeconds == 0f && channelSeconds == 0f
}

/** Events emitted by [AbilityCaster.update] and cast attempts. */
public sealed interface AbilityEvent {
    public data class CastStarted(
        public val abilityId: String,
    ) : AbilityEvent

    public data class CastCompleted(
        public val abilityId: String,
    ) : AbilityEvent

    public data class CastInterrupted(
        public val abilityId: String,
        public val reason: String,
    ) : AbilityEvent

    public data class ChannelTick(
        public val abilityId: String,
        public val tickIndex: Int,
    ) : AbilityEvent

    public data class ChannelEnded(
        public val abilityId: String,
        public val completed: Boolean,
    ) : AbilityEvent

    public data class ChargeRestored(
        public val abilityId: String,
        public val charges: Int,
    ) : AbilityEvent
}

/** Why a cast attempt failed (null reason = success). */
public enum class CastFailure {
    UNKNOWN_ABILITY,
    ON_COOLDOWN,
    NO_CHARGES,
    NOT_ENOUGH_RESOURCE,
    ALREADY_CASTING,
    OUT_OF_RANGE,
    SILENCED,
    GLOBAL_COOLDOWN,
}

/**
 * Runtime ability state for one actor: charges, cooldowns, global cooldown,
 * cast/channel progress and silence. Resource payment is delegated to a
 * [ResourcePool] so mana/energy/stamina all work the same way.
 */
public class AbilityCaster(
    definitions: List<AbilityDef>,
    public val resource: ResourcePool? = null,
) {
    private class Runtime(
        val definition: AbilityDef,
    ) {
        var charges: Int = definition.maxCharges
        var rechargeRemaining: Float = 0f
    }

    private val runtimes = LinkedHashMap<String, Runtime>()

    init {
        for (definition in definitions) {
            require(definition.id !in runtimes) { "duplicate ability id: ${definition.id}" }
            runtimes[definition.id] = Runtime(definition)
        }
    }

    public var globalCooldownRemaining: Float = 0f
        private set
    public var silenceRemaining: Float = 0f
        private set

    private var casting: AbilityDef? = null
    private var castRemaining: Float = 0f
    private var channelRemaining: Float = 0f
    private var channelTickTimer: Float = 0f
    private var channelTicksDone: Int = 0

    public val isCasting: Boolean get() = casting != null && castRemaining > 0f
    public val isChannelling: Boolean get() = casting != null && castRemaining <= 0f && channelRemaining > 0f
    public val currentAbilityId: String? get() = casting?.id
    public val isSilenced: Boolean get() = silenceRemaining > 0f

    public fun definition(id: String): AbilityDef? = runtimes[id]?.definition

    public fun chargesOf(id: String): Int = runtimes[id]?.charges ?: 0

    public fun rechargeRemainingOf(id: String): Float = runtimes[id]?.rechargeRemaining ?: 0f

    /** Cooldown fraction for UI: 0 = ready, 1 = just used. */
    public fun cooldownFraction(id: String): Float {
        val runtime = runtimes[id] ?: return 0f
        if (runtime.charges >= runtime.definition.maxCharges) return 0f
        if (runtime.definition.cooldownSeconds <= 0f) return 0f
        return (runtime.rechargeRemaining / runtime.definition.cooldownSeconds).coerceIn(0f, 1f)
    }

    public fun isReady(id: String): Boolean = failureReason(id, distanceToTarget = 0f) == null

    public fun failureReason(
        id: String,
        distanceToTarget: Float,
    ): CastFailure? {
        val runtime = runtimes[id] ?: return CastFailure.UNKNOWN_ABILITY
        if (isSilenced) return CastFailure.SILENCED
        if (casting != null) return CastFailure.ALREADY_CASTING
        if (globalCooldownRemaining > 0f) return CastFailure.GLOBAL_COOLDOWN
        if (runtime.charges <= 0) {
            return if (runtime.definition.maxCharges > 1) CastFailure.NO_CHARGES else CastFailure.ON_COOLDOWN
        }
        if (resource != null && resource.current < runtime.definition.resourceCost) {
            return CastFailure.NOT_ENOUGH_RESOURCE
        }
        if (distanceToTarget > runtime.definition.range) return CastFailure.OUT_OF_RANGE
        return null
    }

    /**
     * Attempts to cast. On success pays resource, consumes a charge, starts
     * cast/channel and returns events (CastStarted, plus CastCompleted for
     * instant abilities). On failure returns the reason and changes nothing.
     */
    public fun cast(
        id: String,
        distanceToTarget: Float = 0f,
    ): Pair<CastFailure?, List<AbilityEvent>> {
        val failure = failureReason(id, distanceToTarget)
        if (failure != null) return failure to emptyList()
        val runtime = runtimes.getValue(id)
        val definition = runtime.definition
        if (resource != null && definition.resourceCost > 0f) {
            check(resource.spend(definition.resourceCost)) { "resource spend failed after check" }
        }
        runtime.charges--
        if (runtime.charges < definition.maxCharges && runtime.rechargeRemaining <= 0f) {
            runtime.rechargeRemaining = definition.cooldownSeconds
        }
        globalCooldownRemaining = max(globalCooldownRemaining, definition.globalCooldownSeconds)
        val events = mutableListOf<AbilityEvent>(AbilityEvent.CastStarted(id))
        if (definition.isInstant) {
            events += AbilityEvent.CastCompleted(id)
        } else {
            casting = definition
            castRemaining = definition.castSeconds
            channelRemaining = definition.channelSeconds
            channelTickTimer = definition.channelTickSeconds
            channelTicksDone = 0
            if (castRemaining <= 0f && channelRemaining <= 0f) {
                casting = null
                events += AbilityEvent.CastCompleted(id)
            }
        }
        return null to events
    }

    /** Interrupts cast/channel (damage, movement, silence). */
    public fun interrupt(reason: String = "interrupted"): List<AbilityEvent> {
        val current = casting ?: return emptyList()
        if (!current.interruptible) return emptyList()
        val events = mutableListOf<AbilityEvent>()
        if (isChannelling) {
            events += AbilityEvent.ChannelEnded(current.id, completed = false)
        }
        events += AbilityEvent.CastInterrupted(current.id, reason)
        casting = null
        castRemaining = 0f
        channelRemaining = 0f
        return events
    }

    public fun silence(durationSeconds: Float): List<AbilityEvent> {
        require(durationSeconds > 0f) { "silence duration must be > 0" }
        silenceRemaining = max(silenceRemaining, durationSeconds)
        return interrupt("silenced")
    }

    /** Advances cooldowns, cast and channel; returns events that fired. */
    public fun update(dt: Float): List<AbilityEvent> {
        require(dt.isFinite() && dt > 0f) { "dt must be positive and finite" }
        val events = mutableListOf<AbilityEvent>()
        globalCooldownRemaining = max(0f, globalCooldownRemaining - dt)
        silenceRemaining = max(0f, silenceRemaining - dt)
        for (runtime in runtimes.values) {
            if (runtime.charges < runtime.definition.maxCharges) {
                runtime.rechargeRemaining -= dt
                while (runtime.rechargeRemaining <= 0f && runtime.charges < runtime.definition.maxCharges) {
                    runtime.charges++
                    events += AbilityEvent.ChargeRestored(runtime.definition.id, runtime.charges)
                    if (runtime.charges < runtime.definition.maxCharges) {
                        runtime.rechargeRemaining += runtime.definition.cooldownSeconds
                    } else {
                        runtime.rechargeRemaining = 0f
                    }
                }
            }
        }
        val current = casting
        if (current != null) {
            if (castRemaining > 0f) {
                castRemaining -= dt
                if (castRemaining <= 0f) {
                    events += AbilityEvent.CastCompleted(current.id)
                    if (channelRemaining <= 0f) casting = null
                }
            } else if (channelRemaining > 0f) {
                channelRemaining -= dt
                channelTickTimer -= dt
                while (channelTickTimer <= 0f && channelRemaining > -current.channelTickSeconds) {
                    channelTicksDone++
                    events += AbilityEvent.ChannelTick(current.id, channelTicksDone)
                    channelTickTimer += current.channelTickSeconds
                    if (channelRemaining <= 0f) break
                }
                if (channelRemaining <= 0f) {
                    events += AbilityEvent.ChannelEnded(current.id, completed = true)
                    casting = null
                }
            } else {
                casting = null
            }
        }
        return events
    }

    /** Resets everything (respawn, encounter reset). */
    public fun reset() {
        for (runtime in runtimes.values) {
            runtime.charges = runtime.definition.maxCharges
            runtime.rechargeRemaining = 0f
        }
        globalCooldownRemaining = 0f
        silenceRemaining = 0f
        casting = null
        castRemaining = 0f
        channelRemaining = 0f
    }
}

/**
 * Combo chains: using abilities with the same tag inside the window builds a
 * multiplier; dropping the chain resets it. Feeds damage/score bonuses.
 */
public class ComboTracker(
    public val windowSeconds: Float = 3f,
    public val maxMultiplier: Float = 3f,
    public val stepBonus: Float = 0.1f,
) {
    init {
        require(windowSeconds > 0f) { "windowSeconds must be > 0" }
        require(maxMultiplier >= 1f && stepBonus > 0f) { "multiplier parameters invalid" }
    }

    public var chainLength: Int = 0
        private set
    public var currentTag: String? = null
        private set
    private var timeSinceLastHit: Float = Float.MAX_VALUE

    public val multiplier: Float
        get() = min(maxMultiplier, 1f + max(0, chainLength - 1) * stepBonus)

    public val isActive: Boolean get() = chainLength > 0 && timeSinceLastHit <= windowSeconds

    /** Registers a hit; returns the multiplier to apply to it. */
    public fun registerHit(tag: String?): Float {
        if (tag == null || !isActive || tag != currentTag) {
            chainLength = 1
            currentTag = tag
        } else {
            chainLength++
        }
        timeSinceLastHit = 0f
        return multiplier
    }

    public fun update(dt: Float) {
        require(dt > 0f) { "dt must be > 0" }
        timeSinceLastHit += dt
        if (timeSinceLastHit > windowSeconds) {
            chainLength = 0
            currentTag = null
        }
    }

    public fun reset() {
        chainLength = 0
        currentTag = null
        timeSinceLastHit = Float.MAX_VALUE
    }
}

/** A cover position in the world with protection quality per direction. */
public data class CoverPoint(
    public val position: Vec3,
    /** Direction the cover protects from (unit, pointing toward threat). */
    public val facing: Vec3,
    /** 0 = decorative, 1 = full protection. */
    public val quality: Float,
    public val crouchHeight: Boolean = true,
) {
    init {
        require(position.isFinite() && facing.isFinite()) { "cover vectors must be finite" }
        require(quality in 0f..1f) { "cover quality must be in [0, 1]" }
    }

    /**
     * Protection against a threat at [threatPosition]: quality scaled by how
     * well the threat aligns with the cover's facing.
     */
    public fun protectionFrom(threatPosition: Vec3): Float {
        val toThreat = threatPosition - position
        if (toThreat.lengthSquared() < 1e-9f) return 0f
        val alignment = toThreat.normalized().dot(facing.normalized())
        return quality * max(0f, alignment)
    }
}

/** A combatant snapshot for tactical decisions. */
public data class Combatant(
    public val id: Int,
    public val position: Vec3,
    public val healthFraction: Float = 1f,
    public val isPlayer: Boolean = false,
    public val suppression: Float = 0f,
) {
    init {
        require(healthFraction in 0f..1f) { "healthFraction must be in [0, 1]" }
        require(suppression in 0f..1f) { "suppression must be in [0, 1]" }
    }

    public val isAlive: Boolean get() = healthFraction > 0f
}

/** Squad roles assigned by [TacticalAi.assignRoles]. */
public enum class SquadRole {
    ASSAULT,
    FLANKER,
    SUPPRESSOR,
    SNIPER,
    SUPPORT,
}

/** A scored tactical option (cover point or flank position). */
public data class TacticalOption(
    public val position: Vec3,
    public val score: Float,
    public val cover: CoverPoint?,
    public val reason: String,
)

/**
 * Tactical decision helpers: cover scoring against known threats, flank
 * position generation, target selection, suppression modelling and role
 * assignment. Stateless; the caller owns movement and firing.
 */
public object TacticalAi {
    /**
     * Scores cover points for an agent at [agentPosition] facing [threats]:
     * protection from all threats, minus travel distance, plus a bonus for
     * keeping line-of-sight range to the nearest threat (cover you cannot
     * shoot from is just hiding).
     */
    public fun scoreCover(
        agentPosition: Vec3,
        coverPoints: List<CoverPoint>,
        threats: List<Combatant>,
        occupiedPositions: List<Vec3> = emptyList(),
        idealRange: Float = 15f,
    ): List<TacticalOption> {
        require(idealRange > 0f) { "idealRange must be > 0" }
        val aliveThreats = threats.filter { it.isAlive }
        return coverPoints
            .map { cover ->
                val protection =
                    if (aliveThreats.isEmpty()) {
                        cover.quality
                    } else {
                        aliveThreats.minOf { cover.protectionFrom(it.position) }
                    }
                val travel = agentPosition.distanceTo(cover.position)
                val nearestThreatDistance =
                    aliveThreats.minOfOrNull { cover.position.distanceTo(it.position) } ?: idealRange
                val rangeScore = 1f - min(1f, abs(nearestThreatDistance - idealRange) / idealRange)
                val occupiedPenalty =
                    if (occupiedPositions.any { it.distanceTo(cover.position) < 1f }) 1.5f else 0f
                val score = protection * 3f + rangeScore - travel * 0.05f - occupiedPenalty
                TacticalOption(
                    position = cover.position,
                    score = score,
                    cover = cover,
                    reason = "protection=%.2f range=%.2f travel=%.1f".format(protection, rangeScore, travel),
                )
            }.sortedByDescending { it.score }
    }

    public fun bestCover(
        agentPosition: Vec3,
        coverPoints: List<CoverPoint>,
        threats: List<Combatant>,
        occupiedPositions: List<Vec3> = emptyList(),
    ): TacticalOption? = scoreCover(agentPosition, coverPoints, threats, occupiedPositions).firstOrNull()

    /**
     * Flank positions around a target: points at [radius] whose angle from
     * the target's facing exceeds [minFlankAngleDegrees], scored by angle
     * (more behind = better) and travel distance.
     */
    public fun flankPositions(
        agentPosition: Vec3,
        target: Combatant,
        targetFacing: Vec3,
        radius: Float = 10f,
        candidateCount: Int = 12,
    ): List<TacticalOption> {
        require(radius > 0f && candidateCount >= 4) { "radius/candidates invalid" }
        val facing = Vec3(targetFacing.x, 0f, targetFacing.z)
        val baseAngle =
            if (facing.lengthSquared() > 1e-9f) {
                kotlin.math.atan2(facing.z, facing.x)
            } else {
                0f
            }
        val options = mutableListOf<TacticalOption>()
        for (i in 0 until candidateCount) {
            val angle = baseAngle + (i.toFloat() / candidateCount) * 2f * PI_F
            val position =
                Vec3(
                    target.position.x + kotlin.math.cos(angle) * radius,
                    target.position.y,
                    target.position.z + kotlin.math.sin(angle) * radius,
                )
            // Angle between target facing and direction to candidate:
            // 0 = in front (bad), pi = behind (perfect flank).
            val relative = abs(wrapAngle(angle - baseAngle))
            val flankQuality = relative / PI_F
            val travel = agentPosition.distanceTo(position)
            val score = flankQuality * 2f - travel * 0.03f
            options +=
                TacticalOption(
                    position = position,
                    score = score,
                    cover = null,
                    reason = "flank=%.2f travel=%.1f".format(flankQuality, travel),
                )
        }
        return options.sortedByDescending { it.score }
    }

    /**
     * Target selection: nearest weighted by vulnerability (low health,
     * suppressed) and player priority, with a stickiness bonus for the
     * current target so AI does not thrash.
     */
    public fun selectTarget(
        agentPosition: Vec3,
        candidates: List<Combatant>,
        currentTargetId: Int? = null,
        playerPriority: Float = 1.5f,
    ): Combatant? {
        val alive = candidates.filter { it.isAlive }
        if (alive.isEmpty()) return null
        return alive.maxByOrNull { candidate ->
            val distance = max(1f, agentPosition.distanceTo(candidate.position))
            var score = 100f / distance
            score *= 1f + (1f - candidate.healthFraction) * 0.8f
            score *= 1f + candidate.suppression * 0.3f
            if (candidate.isPlayer) score *= playerPriority
            if (candidate.id == currentTargetId) score *= 1.25f
            score
        }
    }

    /**
     * Suppression build-up from incoming fire: near misses suppress almost
     * as much as hits. Returns the new suppression level in [0, 1].
     */
    public fun applySuppression(
        current: Float,
        shotsFired: Int,
        closestMissDistance: Float,
        dt: Float,
    ): Float {
        require(current in 0f..1f && shotsFired >= 0 && dt > 0f) { "suppression inputs invalid" }
        val proximity = 1f / (1f + max(0f, closestMissDistance))
        val gain = shotsFired * 0.08f * proximity
        val decay = 0.25f * dt
        return (current + gain - decay).coerceIn(0f, 1f)
    }

    /** Accuracy multiplier under suppression (1 = unaffected). */
    public fun accuracyUnderSuppression(suppression: Float): Float {
        require(suppression in 0f..1f) { "suppression must be in [0, 1]" }
        return 1f - suppression * 0.7f
    }

    /** True when suppression should force the agent to stay in cover. */
    public fun shouldStayInCover(suppression: Float): Boolean = suppression > 0.6f

    /**
     * Assigns roles to a squad by position/health: healthiest assault,
     * farthest flank, then suppressor/sniper/support fill. Deterministic.
     */
    public fun assignRoles(
        squad: List<Combatant>,
        targetPosition: Vec3,
    ): Map<Int, SquadRole> {
        val alive = squad.filter { it.isAlive }
        if (alive.isEmpty()) return emptyMap()
        val roles = LinkedHashMap<Int, SquadRole>()
        val byHealth = alive.sortedByDescending { it.healthFraction }
        val byDistance = alive.sortedByDescending { it.position.distanceTo(targetPosition) }
        roles[byHealth.first().id] = SquadRole.ASSAULT
        val flanker = byDistance.firstOrNull { it.id !in roles }
        if (flanker != null) roles[flanker.id] = SquadRole.FLANKER
        val remaining = alive.filter { it.id !in roles }
        val fillOrder = listOf(SquadRole.SUPPRESSOR, SquadRole.SNIPER, SquadRole.SUPPORT)
        for ((index, member) in remaining.withIndex()) {
            roles[member.id] = fillOrder[min(index, fillOrder.size - 1)]
        }
        return roles
    }

    /** Threat heat at a point: sum of enemy influence falling off with distance. */
    public fun threatAt(
        point: Vec3,
        threats: List<Combatant>,
        influenceRadius: Float = 20f,
    ): Float {
        require(influenceRadius > 0f) { "influenceRadius must be > 0" }
        var threat = 0f
        for (enemy in threats) {
            if (!enemy.isAlive) continue
            val distance = point.distanceTo(enemy.position)
            if (distance < influenceRadius) {
                val falloff = 1f - distance / influenceRadius
                threat += falloff * falloff * enemy.healthFraction
            }
        }
        return threat
    }

    private fun wrapAngle(angle: Float): Float {
        var wrapped = angle
        while (wrapped > PI_F) wrapped -= 2f * PI_F
        while (wrapped <= -PI_F) wrapped += 2f * PI_F
        return wrapped
    }

    public const val PI_F: Float = 3.141592653589793f
}

/** Player performance sample the director adapts to. */
public data class PerformanceSample(
    /** Damage dealt by the player in the window. */
    public val damageDealt: Float,
    /** Damage taken by the player in the window. */
    public val damageTaken: Float,
    public val kills: Int,
    public val deaths: Int,
    public val windowSeconds: Float,
    /** Fraction of health/resources remaining, 0..1. */
    public val resourcesRemaining: Float,
) {
    init {
        require(damageDealt >= 0f && damageTaken >= 0f) { "damage values must be >= 0" }
        require(kills >= 0 && deaths >= 0) { "kills/deaths must be >= 0" }
        require(windowSeconds > 0f) { "windowSeconds must be > 0" }
        require(resourcesRemaining in 0f..1f) { "resourcesRemaining must be in [0, 1]" }
    }

    /** Skill estimate: >1 dominating, <1 struggling. */
    public fun skillEstimate(): Float {
        val exchange = (damageDealt + 1f) / (damageTaken + 1f)
        val killRatio = (kills + 1f) / (deaths + 1f)
        val resourceBonus = 0.5f + resourcesRemaining
        return sqrt(exchange * killRatio) * resourceBonus / 1.5f
    }
}

/** Director pacing phases (Left-4-Dead style intensity curve). */
public enum class DirectorPhase {
    BUILD_UP,
    PEAK,
    RELAX,
}

/** What the director wants spawned right now. */
public data class DirectorOrder(
    public val phase: DirectorPhase,
    /** Enemy budget points to spend this order. */
    public val budget: Int,
    /** Aggression multiplier for spawned enemies. */
    public val aggression: Float,
    /** Seconds until the next order. */
    public val nextOrderInSeconds: Float,
    public val allowSpecials: Boolean,
)

/**
 * Difficulty director: tracks intensity (recent damage/kills), cycles
 * build-up -> peak -> relax, and scales budgets by measured player skill
 * within hard bounds so adaptation never feels like rubber-banding cheats.
 * Base difficulty is the designer's; adaptation only nudges ±40%.
 */
public class DifficultyDirector(
    /** Designer-set base difficulty, 0.5 (easy) .. 2 (brutal). */
    public val baseDifficulty: Float = 1f,
    public val peakIntensity: Float = 100f,
    public val relaxSeconds: Float = 20f,
) {
    init {
        require(baseDifficulty in 0.25f..4f) { "baseDifficulty must be in [0.25, 4]" }
        require(peakIntensity > 0f && relaxSeconds > 0f) { "peak/relax invalid" }
    }

    public var phase: DirectorPhase = DirectorPhase.BUILD_UP
        private set
    public var intensity: Float = 0f
        private set

    /** Smoothed skill estimate; 1 = exactly as designed. */
    public var skillEstimate: Float = 1f
        private set

    private var phaseTimer: Float = 0f
    private var orderTimer: Float = 0f

    /** Effective difficulty after bounded adaptation. */
    public val effectiveDifficulty: Float
        get() = baseDifficulty * skillEstimate.coerceIn(0.6f, 1.4f)

    /** Feeds a performance window into the skill estimate (EMA). */
    public fun observePerformance(sample: PerformanceSample) {
        val estimate = sample.skillEstimate().coerceIn(0.2f, 3f)
        skillEstimate += (estimate - skillEstimate) * 0.25f
    }

    /** Combat events raise intensity; quiet time decays it. */
    public fun addIntensity(amount: Float) {
        require(amount >= 0f) { "intensity amount must be >= 0" }
        intensity = min(peakIntensity * 1.5f, intensity + amount)
    }

    /**
     * Advances the director; returns an order when it is time to spawn,
     * null otherwise. [aliveEnemies] caps pressure: the director will not
     * order more while the arena is already full.
     */
    public fun update(
        dt: Float,
        aliveEnemies: Int,
        maxAliveEnemies: Int = 24,
    ): DirectorOrder? {
        require(dt.isFinite() && dt > 0f) { "dt must be positive and finite" }
        require(aliveEnemies >= 0 && maxAliveEnemies > 0) { "enemy counts invalid" }
        intensity = max(0f, intensity - dt * intensityDecayPerSecond())
        phaseTimer += dt
        orderTimer -= dt
        when (phase) {
            DirectorPhase.BUILD_UP -> {
                if (intensity >= peakIntensity) {
                    phase = DirectorPhase.PEAK
                    phaseTimer = 0f
                }
            }
            DirectorPhase.PEAK -> {
                if (intensity < peakIntensity * 0.4f || phaseTimer > 45f) {
                    phase = DirectorPhase.RELAX
                    phaseTimer = 0f
                }
            }
            DirectorPhase.RELAX -> {
                if (phaseTimer >= relaxSeconds) {
                    phase = DirectorPhase.BUILD_UP
                    phaseTimer = 0f
                    intensity = peakIntensity * 0.2f
                }
            }
        }
        if (orderTimer > 0f || aliveEnemies >= maxAliveEnemies) return null
        val order = makeOrder()
        orderTimer = order.nextOrderInSeconds
        return order
    }

    private fun intensityDecayPerSecond(): Float =
        when (phase) {
            DirectorPhase.BUILD_UP -> 1.5f
            DirectorPhase.PEAK -> 4f
            DirectorPhase.RELAX -> 8f
        }

    private fun makeOrder(): DirectorOrder {
        val difficulty = effectiveDifficulty
        return when (phase) {
            DirectorPhase.BUILD_UP ->
                DirectorOrder(
                    phase = phase,
                    budget = (30f * difficulty).toInt().coerceAtLeast(5),
                    aggression = 0.8f * difficulty,
                    nextOrderInSeconds = 12f / difficulty,
                    allowSpecials = false,
                )
            DirectorPhase.PEAK ->
                DirectorOrder(
                    phase = phase,
                    budget = (80f * difficulty).toInt().coerceAtLeast(10),
                    aggression = 1.2f * difficulty,
                    nextOrderInSeconds = 7f / difficulty,
                    allowSpecials = true,
                )
            DirectorPhase.RELAX ->
                DirectorOrder(
                    phase = phase,
                    budget = (8f * difficulty).toInt().coerceAtLeast(0),
                    aggression = 0.5f * difficulty,
                    nextOrderInSeconds = 15f,
                    allowSpecials = false,
                )
        }
    }

    /** Enemy stat scaling for the current difficulty (hp/damage/reaction). */
    public fun enemyScaling(): EnemyScaling {
        val difficulty = effectiveDifficulty
        return EnemyScaling(
            healthMultiplier = difficulty,
            damageMultiplier = sqrt(difficulty),
            reactionTimeMultiplier = 1f / sqrt(difficulty),
            accuracyBonus = (difficulty - 1f) * 0.1f,
        )
    }

    public fun reset() {
        phase = DirectorPhase.BUILD_UP
        intensity = 0f
        skillEstimate = 1f
        phaseTimer = 0f
        orderTimer = 0f
    }

    /** Current phase timer in seconds, for save games. */
    public fun phaseTimerSeconds(): Float = phaseTimer

    /** Restores director state from a save game. */
    public fun restoreState(
        phaseName: String,
        intensity: Float,
        skillEstimate: Float,
        phaseTimerSeconds: Float,
    ) {
        phase =
            runCatching { DirectorPhase.valueOf(phaseName) }
                .getOrDefault(DirectorPhase.BUILD_UP)
        this.intensity = max(0f, intensity)
        this.skillEstimate = skillEstimate.coerceIn(0.2f, 3f)
        phaseTimer = max(0f, phaseTimerSeconds)
        orderTimer = 0f
    }
}

public data class EnemyScaling(
    public val healthMultiplier: Float,
    public val damageMultiplier: Float,
    public val reactionTimeMultiplier: Float,
    public val accuracyBonus: Float,
)

/**
 * Converts a director budget into concrete spawn entries using the existing
 * [BudgetWaveGenerator] catalogue, so pacing and composition stay separate.
 */
public object DirectorSpawner {
    public fun spawnsForOrder(
        order: DirectorOrder,
        catalogue: List<BudgetWaveGenerator.CatalogueEntry>,
        waveIndex: Int,
        rng: DeterministicRng,
    ): List<SpawnEntry> {
        if (order.budget <= 0 || catalogue.isEmpty()) return emptyList()
        val usable =
            if (order.allowSpecials) {
                catalogue
            } else {
                catalogue.filter { !it.archetypeId.startsWith("special") }
            }
        if (usable.isEmpty()) return emptyList()
        val wave = BudgetWaveGenerator.generate(usable, order.budget, waveIndex, rng)
        return wave.entries
    }
}
