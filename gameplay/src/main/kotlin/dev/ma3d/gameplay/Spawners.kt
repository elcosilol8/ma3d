package dev.ma3d.gameplay

import dev.ma3d.math.Vec3
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Spawning: wave definitions with budgets, spawn points with cooldowns,
 * difficulty scaling curves and an encounter director that keeps pressure
 * near a target intensity.
 *
 * Spawning decisions are pure given the RNG; the game instantiates whatever
 * [SpawnRequest]s the systems emit.
 */

public data class SpawnRequest(
    public val archetypeId: String,
    public val position: Vec3,
    public val waveIndex: Int,
    public val level: Int = 1,
)

public data class SpawnEntry(
    public val archetypeId: String,
    public val count: Int,
    /** Budget cost per unit for budget-based waves. */
    public val cost: Int = 1,
    public val level: Int = 1,
    /** Delay before this entry starts spawning, seconds into the wave. */
    public val delaySeconds: Float = 0f,
    /** Interval between units of this entry. */
    public val intervalSeconds: Float = 1f,
) {
    init {
        require(archetypeId.isNotBlank()) { "archetypeId must not be blank" }
        require(count > 0) { "count must be > 0, got $count" }
        require(cost > 0) { "cost must be > 0, got $cost" }
        require(delaySeconds >= 0f && intervalSeconds >= 0f) { "delays must be >= 0" }
    }
}

public data class WaveDef(
    public val entries: List<SpawnEntry>,
    /** Rest time after the wave before the next one. */
    public val restSeconds: Float = 5f,
) {
    init {
        require(entries.isNotEmpty()) { "wave needs entries" }
        require(restSeconds >= 0f) { "restSeconds must be >= 0" }
    }

    public fun totalCount(): Int = entries.sumOf { it.count }

    public fun totalCost(): Int = entries.sumOf { it.cost * it.count }
}

/**
 * Runs a sequence of waves: emits spawn requests over time according to
 * entry delays/intervals, tracks alive count via [notifyDeath], and moves
 * to the next wave after the current one is fully spawned and cleared
 * (or after a timeout when configured).
 */
public class WaveSpawner(
    public val waves: List<WaveDef>,
    public val spawnPoints: List<Vec3>,
    seed: Long = 1L,
    public val loopWaves: Boolean = false,
) {
    private val rng: DeterministicRng = DeterministicRng(seed)
    private var waveTime: Float = 0f
    private var restTimer: Float = 0f
    private var resting: Boolean = false
    private val spawnedPerEntry: MutableMap<Int, Int> = mutableMapOf()
    private val nextSpawnAt: MutableMap<Int, Float> = mutableMapOf()

    public var currentWaveIndex: Int = 0
        private set

    public var aliveCount: Int = 0
        private set

    public var totalSpawned: Int = 0
        private set

    public var finished: Boolean = false
        private set

    init {
        require(waves.isNotEmpty()) { "spawner needs waves" }
        require(spawnPoints.isNotEmpty()) { "spawner needs spawn points" }
    }

    public fun currentWave(): WaveDef = waves[currentWaveIndex]

    public fun spawnedThisWave(): Int = spawnedPerEntry.values.sum()

    public fun remainingThisWave(): Int = currentWave().totalCount() - spawnedThisWave()

    public fun isWaveFullySpawned(): Boolean = remainingThisWave() <= 0

    public fun notifyDeath(count: Int = 1) {
        require(count > 0) { "count must be > 0" }
        aliveCount = max(0, aliveCount - count)
    }

    /**
     * Advances spawning by [dt]; returns requests to instantiate now.
     * Spawn points are chosen round-robin shuffled by the seeded RNG.
     */
    public fun update(dt: Float): List<SpawnRequest> {
        require(dt.isFinite() && dt >= 0f) { "dt must be >= 0, got $dt" }
        if (finished) return emptyList()
        if (resting) {
            restTimer -= dt
            if (restTimer <= 0f) {
                resting = false
                waveTime = 0f
                spawnedPerEntry.clear()
                nextSpawnAt.clear()
            } else {
                return emptyList()
            }
        }
        waveTime += dt
        val requests = mutableListOf<SpawnRequest>()
        val wave = currentWave()
        wave.entries.forEachIndexed { entryIndex, entry ->
            var spawned = spawnedPerEntry[entryIndex] ?: 0
            var nextAt = nextSpawnAt[entryIndex] ?: entry.delaySeconds
            while (spawned < entry.count && waveTime >= nextAt) {
                val point = spawnPoints[rng.nextInt(spawnPoints.size)]
                requests.add(
                    SpawnRequest(entry.archetypeId, point, currentWaveIndex, entry.level),
                )
                spawned++
                aliveCount++
                totalSpawned++
                nextAt += max(entry.intervalSeconds, 0.0001f)
                if (entry.intervalSeconds <= 0f) {
                    // Burst entry: spawn the rest immediately.
                    while (spawned < entry.count) {
                        val burstPoint = spawnPoints[rng.nextInt(spawnPoints.size)]
                        requests.add(
                            SpawnRequest(
                                entry.archetypeId,
                                burstPoint,
                                currentWaveIndex,
                                entry.level,
                            ),
                        )
                        spawned++
                        aliveCount++
                        totalSpawned++
                    }
                    break
                }
            }
            spawnedPerEntry[entryIndex] = spawned
            nextSpawnAt[entryIndex] = nextAt
        }
        if (isWaveFullySpawned() && aliveCount <= 0) {
            advanceWave()
        }
        return requests
    }

    private fun advanceWave() {
        if (currentWaveIndex >= waves.lastIndex) {
            if (loopWaves) {
                currentWaveIndex = 0
                startRest()
            } else {
                finished = true
            }
        } else {
            currentWaveIndex++
            startRest()
        }
    }

    private fun startRest() {
        resting = true
        restTimer = waves[currentWaveIndex].restSeconds
        if (restTimer <= 0f) {
            resting = false
            waveTime = 0f
            spawnedPerEntry.clear()
            nextSpawnAt.clear()
        }
    }

    public fun reset(seed: Long? = null) {
        if (seed != null) rng.reseed(seed)
        currentWaveIndex = 0
        aliveCount = 0
        totalSpawned = 0
        finished = false
        resting = false
        waveTime = 0f
        spawnedPerEntry.clear()
        nextSpawnAt.clear()
    }
}

/**
 * Budget-based wave generator: picks entries from a catalogue until the
 * budget is spent, respecting per-archetype caps. Used for endless modes
 * where waves scale by budget instead of hand-authored lists.
 */
public object BudgetWaveGenerator {
    public data class CatalogueEntry(
        public val archetypeId: String,
        public val cost: Int,
        public val maxPerWave: Int = Int.MAX_VALUE,
        public val weight: Float = 1f,
        public val minWave: Int = 0,
    ) {
        init {
            require(cost > 0) { "cost must be > 0" }
            require(maxPerWave > 0) { "maxPerWave must be > 0" }
            require(weight >= 0f) { "weight must be >= 0" }
        }
    }

    public fun generate(
        catalogue: List<CatalogueEntry>,
        budget: Int,
        waveIndex: Int,
        rng: DeterministicRng,
    ): WaveDef {
        require(catalogue.isNotEmpty()) { "catalogue must not be empty" }
        require(budget > 0) { "budget must be > 0, got $budget" }
        val eligible = catalogue.filter { waveIndex >= it.minWave && it.weight > 0f }
        require(eligible.isNotEmpty()) { "no eligible catalogue entries for wave $waveIndex" }
        val counts = mutableMapOf<String, Int>()
        var remaining = budget
        var guard = 0
        while (remaining > 0 && guard < 10000) {
            guard++
            val affordable =
                eligible.filter {
                    it.cost <= remaining &&
                        (counts[it.archetypeId] ?: 0) < it.maxPerWave
                }
            if (affordable.isEmpty()) break
            val pick = affordable[rng.weightedIndex(affordable.map { it.weight })]
            counts[pick.archetypeId] = (counts[pick.archetypeId] ?: 0) + 1
            remaining -= pick.cost
        }
        val entries =
            counts.entries.sortedBy { it.key }.map { (archetypeId, count) ->
                val catalogueEntry = catalogue.first { it.archetypeId == archetypeId }
                SpawnEntry(
                    archetypeId = archetypeId,
                    count = count,
                    cost = catalogueEntry.cost,
                    intervalSeconds = 0.8f,
                )
            }
        return WaveDef(entries)
    }
}

/** Difficulty scaling curves over wave/level/time. */
public object DifficultyScaling {
    public fun linear(
        base: Float,
        perStep: Float,
        step: Int,
    ): Float {
        require(step >= 0) { "step must be >= 0" }
        return base + perStep * step
    }

    public fun exponential(
        base: Float,
        factorPerStep: Float,
        step: Int,
    ): Float {
        require(step >= 0) { "step must be >= 0" }
        require(factorPerStep > 0f) { "factorPerStep must be > 0" }
        return base * factorPerStep.pow(step)
    }

    /** Logarithmic growth: fast early, flattening later. */
    public fun logarithmic(
        base: Float,
        coefficient: Float,
        step: Int,
    ): Float {
        require(step >= 0) { "step must be >= 0" }
        return base + coefficient * kotlin.math.ln(1f + step)
    }

    /** Budget for wave [waveIndex] with linear + exponential blend. */
    public fun waveBudget(
        waveIndex: Int,
        baseBudget: Int = 10,
        linearPerWave: Int = 4,
        exponentialFactor: Float = 1.08f,
    ): Int {
        require(waveIndex >= 0) { "waveIndex must be >= 0" }
        val value =
            (baseBudget + linearPerWave * waveIndex) *
                exponentialFactor.pow(waveIndex)
        return max(1, value.toInt())
    }

    /** Enemy stat multiplier for a level difference (soft cap both ways). */
    public fun levelMultiplier(
        levelDifference: Int,
        perLevel: Float = 0.1f,
    ): Float {
        val raw = 1f + perLevel * levelDifference
        return raw.coerceIn(0.25f, 4f)
    }
}

/**
 * Encounter director: maintains spawn pressure near a target intensity by
 * issuing spawn requests when alive count is below the (time-varying)
 * target, with a cooldown between spawns. Intensity oscillates between
 * build-up and relax phases (Left 4 Dead style pacing).
 */
public class EncounterDirector(
    public val archetypes: List<String>,
    public val spawnPoints: List<Vec3>,
    public val baseTargetAlive: Int = 6,
    public val spawnCooldownSeconds: Float = 2f,
    seed: Long = 7L,
) {
    private val rng: DeterministicRng = DeterministicRng(seed)
    private var cooldown: Float = 0f
    private var phaseTime: Float = 0f

    public var aliveCount: Int = 0
        private set

    public var totalSpawned: Int = 0
        private set

    /** Seconds per full intensity cycle (build-up + peak + relax). */
    public var cycleSeconds: Float = 90f

    init {
        require(archetypes.isNotEmpty()) { "director needs archetypes" }
        require(spawnPoints.isNotEmpty()) { "director needs spawn points" }
        require(baseTargetAlive > 0) { "baseTargetAlive must be > 0" }
        require(spawnCooldownSeconds >= 0f) { "spawnCooldownSeconds must be >= 0" }
    }

    /** Intensity 0..1 over the pacing cycle: ramp, peak, relax. */
    public fun intensityAt(timeSeconds: Float): Float {
        val phase = (timeSeconds % cycleSeconds) / cycleSeconds
        return when {
            phase < 0.4f -> phase / 0.4f
            phase < 0.6f -> 1f
            else -> 1f - (phase - 0.6f) / 0.4f
        }.coerceIn(0f, 1f)
    }

    public fun targetAliveAt(timeSeconds: Float): Int {
        val intensity = intensityAt(timeSeconds)
        return max(1, (baseTargetAlive * (0.3f + 0.7f * intensity)).toInt())
    }

    public fun notifyDeath(count: Int = 1) {
        aliveCount = max(0, aliveCount - count)
    }

    public fun update(dt: Float): List<SpawnRequest> {
        require(dt >= 0f) { "dt must be >= 0" }
        phaseTime += dt
        cooldown -= dt
        if (cooldown > 0f) return emptyList()
        val target = targetAliveAt(phaseTime)
        if (aliveCount >= target) return emptyList()
        val toSpawn = min(target - aliveCount, 3)
        val requests = mutableListOf<SpawnRequest>()
        repeat(toSpawn) {
            val archetype = archetypes[rng.nextInt(archetypes.size)]
            val point = spawnPoints[rng.nextInt(spawnPoints.size)]
            requests.add(SpawnRequest(archetype, point, waveIndex = 0))
            aliveCount++
            totalSpawned++
        }
        cooldown = spawnCooldownSeconds
        return requests
    }
}
