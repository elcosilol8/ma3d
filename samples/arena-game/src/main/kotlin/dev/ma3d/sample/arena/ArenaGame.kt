package dev.ma3d.sample.arena

import dev.ma3d.gameplay.DeterministicRng
import dev.ma3d.gameplay.HudModel
import dev.ma3d.math.Vec2
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Arena: a complete twin-stick arena-survival game, headless and
 * deterministic. Waves of four enemy kinds with distinct AI (chaser,
 * strafing shooter, telegraphed dasher, tank), circle physics with
 * knockback and separation, pickups, combo scoring, dash with i-frames,
 * shield, HUD model, game over and restart.
 *
 * The simulation runs at a fixed 60 Hz tick, all randomness flows from one
 * seeded [DeterministicRng], and wave tuning comes from a Rotlang script
 * (see Main.kt), so `runArena(seed, ticks)` always produces the same
 * report and state hash. Input is an [ArenaInput] value per tick; the
 * built-in autopilot plays competently enough to survive several waves,
 * which is what the sample main drives.
 */

public data class ArenaConfig(
    public val halfWidth: Float = 20f,
    public val halfHeight: Float = 14f,
    public val playerMaxHealth: Float = 100f,
    public val playerSpeed: Float = 8f,
    public val playerRadius: Float = 0.55f,
    public val fireCooldownTicks: Int = 9,
    public val projectileSpeed: Float = 26f,
    public val projectileDamage: Float = 16f,
    public val dashCooldownTicks: Int = 110,
    public val dashTicks: Int = 11,
    public val intermissionTicks: Int = 150,
    public val maxEnemiesAlive: Int = 26,
) {
    init {
        require(halfWidth > 4f && halfHeight > 4f) { "arena too small" }
        require(playerMaxHealth > 0f) { "playerMaxHealth must be > 0" }
    }
}

public data class ArenaInput(
    public val move: Vec2 = Vec2.ZERO,
    public val aim: Vec2 = Vec2(1f, 0f),
    public val firing: Boolean = false,
    public val dash: Boolean = false,
) {
    public companion object {
        public val IDLE: ArenaInput = ArenaInput()
    }
}

public enum class EnemyKind { CHASER, SHOOTER, DASHER, TANK }

public enum class PickupKind { HEALTH, RAPID_FIRE, SHIELD, SCORE, BOMB }

public enum class ArenaPhase { INTERMISSION, COMBAT, GAME_OVER }

public class Enemy(
    public val id: Int,
    public val kind: EnemyKind,
    public var position: Vec2,
    public var velocity: Vec2,
    public var health: Float,
    public val maxHealth: Float,
    public val radius: Float,
    public val speed: Float,
    public val contactDamage: Float,
    public val scoreValue: Int,
) {
    public var fireCooldownTicks: Int = 0
    public var dashStateTicks: Int = 0
    public var dashDirection: Vec2 = Vec2.ZERO
    public var strafeSign: Float = 1f
    public var flashTicks: Int = 0

    public val alive: Boolean get() = health > 0f
    public val healthFraction: Float get() = (health / maxHealth).coerceIn(0f, 1f)
}

public class Projectile(
    public var position: Vec2,
    public var velocity: Vec2,
    public val damage: Float,
    public val fromPlayer: Boolean,
    public val radius: Float = 0.18f,
    public var lifeTicks: Int = 150,
)

public class ArenaPickup(
    public val kind: PickupKind,
    public var position: Vec2,
    public var lifeTicks: Int = 60 * 14,
) {
    public val radius: Float = 0.65f
}

public data class ArenaStats(
    public val kills: Int,
    public val shotsFired: Int,
    public val shotsHit: Int,
    public val damageTaken: Float,
    public val pickupsCollected: Int,
    public val dashesUsed: Int,
    public val highestCombo: Int,
    public val wavesCleared: Int,
) {
    public val accuracy: Float
        get() = if (shotsFired == 0) 0f else shotsHit.toFloat() / shotsFired
}

public data class ArenaReport(
    public val seed: Long,
    public val ticksRun: Int,
    public val wave: Int,
    public val phase: ArenaPhase,
    public val score: Int,
    public val playerHealth: Float,
    public val enemiesAlive: Int,
    public val stats: ArenaStats,
    public val stateHash: String,
    public val hudLine: String,
)

/** Wave composition/tuning supplied by the Rotlang script in Main.kt. */
public data class WaveTuning(
    public val budget: Int,
    public val healthScale: Float,
    public val speedScale: Float,
)

public fun interface WaveTuner {
    public fun tuningForWave(wave: Int): WaveTuning
}

public class ArenaGame(
    public val seed: Long,
    public val config: ArenaConfig = ArenaConfig(),
    private val waveTuner: WaveTuner =
        WaveTuner { wave ->
            WaveTuning(
                budget = 6 + wave * 4,
                healthScale = 1f + (wave - 1) * 0.16f,
                speedScale = 1f + (wave - 1) * 0.03f,
            )
        },
) {
    private var rng: DeterministicRng = DeterministicRng(seed)
    private var nextEnemyId: Int = 1

    public var tick: Long = 0
        private set
    public var phase: ArenaPhase = ArenaPhase.INTERMISSION
        private set
    public var wave: Int = 0
        private set
    private var phaseTicks: Int = 0

    public var playerPosition: Vec2 = Vec2.ZERO
        private set
    public var playerVelocity: Vec2 = Vec2.ZERO
        private set
    public var playerHealth: Float = config.playerMaxHealth
        private set
    public var shieldTicks: Int = 0
        private set
    public var rapidFireTicks: Int = 0
        private set
    private var fireCooldown: Int = 0
    private var dashCooldown: Int = 0
    private var dashRemaining: Int = 0
    private var dashDirection: Vec2 = Vec2(1f, 0f)
    private var invulnerableTicks: Int = 0

    public val enemies: MutableList<Enemy> = mutableListOf()
    public val projectiles: MutableList<Projectile> = mutableListOf()
    public val pickups: MutableList<ArenaPickup> = mutableListOf()
    public val hud: HudModel = HudModel()

    public var combo: Int = 0
        private set
    private var comboTimerTicks: Int = 0

    private var spawnQueue: MutableList<EnemyKind> = mutableListOf()
    private var spawnTimerTicks: Int = 0

    private var kills: Int = 0
    private var shotsFired: Int = 0
    private var shotsHit: Int = 0
    private var damageTaken: Float = 0f
    private var pickupsCollected: Int = 0
    private var dashesUsed: Int = 0
    private var highestCombo: Int = 0
    private var wavesCleared: Int = 0

    public val score: Int get() = hud.score
    public val comboMultiplier: Int get() = 1 + min(combo / 8, 7)
    public val isGameOver: Boolean get() = phase == ArenaPhase.GAME_OVER
    public val enemiesRemaining: Int get() = enemies.size + spawnQueue.size
    public val dashReady: Boolean get() = dashCooldown <= 0

    public fun stats(): ArenaStats =
        ArenaStats(
            kills = kills,
            shotsFired = shotsFired,
            shotsHit = shotsHit,
            damageTaken = damageTaken,
            pickupsCollected = pickupsCollected,
            dashesUsed = dashesUsed,
            highestCombo = highestCombo,
            wavesCleared = wavesCleared,
        )

    /** Full reset with the same (or a new) seed: the restart path. */
    public fun restart(newSeed: Long = seed) {
        rng = DeterministicRng(newSeed)
        nextEnemyId = 1
        tick = 0
        phase = ArenaPhase.INTERMISSION
        wave = 0
        phaseTicks = 0
        playerPosition = Vec2.ZERO
        playerVelocity = Vec2.ZERO
        playerHealth = config.playerMaxHealth
        shieldTicks = 0
        rapidFireTicks = 0
        fireCooldown = 0
        dashCooldown = 0
        dashRemaining = 0
        invulnerableTicks = 0
        enemies.clear()
        projectiles.clear()
        pickups.clear()
        combo = 0
        comboTimerTicks = 0
        spawnQueue = mutableListOf()
        kills = 0
        shotsFired = 0
        shotsHit = 0
        damageTaken = 0f
        pickupsCollected = 0
        dashesUsed = 0
        highestCombo = 0
        wavesCleared = 0
        hud.addScore(-hud.score)
    }

    private fun startWave() {
        wave++
        phase = ArenaPhase.COMBAT
        phaseTicks = 0
        val tuning = waveTuner.tuningForWave(wave)
        spawnQueue = buildWaveComposition(tuning.budget, wave)
        spawnTimerTicks = 0
        hud.showMessage("Wave $wave", 2f)
    }

    /**
     * Spends the wave budget on enemy kinds; composition shifts toward
     * shooters/dashers/tanks as waves progress. Deterministic via [rng].
     */
    private fun buildWaveComposition(
        budget: Int,
        waveNumber: Int,
    ): MutableList<EnemyKind> {
        val costs =
            mapOf(
                EnemyKind.CHASER to 1,
                EnemyKind.SHOOTER to 2,
                EnemyKind.DASHER to 2,
                EnemyKind.TANK to 5,
            )
        val weights = mutableListOf<Float>()
        val kinds = mutableListOf<EnemyKind>()
        kinds += EnemyKind.CHASER
        weights += max(2f, 10f - waveNumber * 0.5f)
        if (waveNumber >= 2) {
            kinds += EnemyKind.SHOOTER
            weights += 2f + waveNumber * 0.4f
        }
        if (waveNumber >= 3) {
            kinds += EnemyKind.DASHER
            weights += 1.5f + waveNumber * 0.35f
        }
        if (waveNumber >= 4) {
            kinds += EnemyKind.TANK
            weights += 0.8f + waveNumber * 0.15f
        }
        val composition = mutableListOf<EnemyKind>()
        var remaining = budget
        while (remaining > 0) {
            val affordable = kinds.filter { costs.getValue(it) <= remaining }
            if (affordable.isEmpty()) break
            val affordableWeights = affordable.map { weights[kinds.indexOf(it)] }
            val kind = affordable[rng.weightedIndex(affordableWeights)]
            composition += kind
            remaining -= costs.getValue(kind)
        }
        // Tanks arrive late in the wave, chasers first.
        return composition.sortedBy { it.ordinal }.toMutableList()
    }

    private fun spawnEnemy(kind: EnemyKind) {
        val tuning = waveTuner.tuningForWave(wave)
        // Spawn on the arena rim, away from the player.
        var position = Vec2.ZERO
        repeat(12) {
            val angle = rng.nextFloat() * TAU
            val candidate =
                Vec2(
                    cos(angle) * (config.halfWidth - 1.5f),
                    sin(angle) * (config.halfHeight - 1.5f),
                )
            position = candidate
            if (candidate.distanceTo(playerPosition) > 9f) return@repeat
        }
        val (baseHealth, radius, speed, contact, scoreValue) =
            when (kind) {
                EnemyKind.CHASER -> EnemySpec(30f, 0.5f, 3.6f, 10f, 100)
                EnemyKind.SHOOTER -> EnemySpec(24f, 0.5f, 2.7f, 8f, 150)
                EnemyKind.DASHER -> EnemySpec(22f, 0.45f, 3.1f, 14f, 200)
                EnemyKind.TANK -> EnemySpec(220f, 1.15f, 1.55f, 24f, 500)
            }
        val health = baseHealth * tuning.healthScale
        val enemy =
            Enemy(
                id = nextEnemyId++,
                kind = kind,
                position = position,
                velocity = Vec2.ZERO,
                health = health,
                maxHealth = health,
                radius = radius,
                speed = speed * tuning.speedScale * rng.nextFloatInRange(0.9f, 1.1f),
                contactDamage = contact,
                scoreValue = scoreValue,
            )
        enemy.strafeSign = if (rng.nextBoolean()) 1f else -1f
        enemy.fireCooldownTicks = rng.nextIntInRange(50, 130)
        enemies += enemy
    }

    private data class EnemySpec(
        val health: Float,
        val radius: Float,
        val speed: Float,
        val contactDamage: Float,
        val scoreValue: Int,
    )

    /** Advances the game one fixed tick (1/60 s). */
    public fun step(input: ArenaInput) {
        if (phase == ArenaPhase.GAME_OVER) return
        tick++
        phaseTicks++
        hud.update(DT)
        updateTimers()
        when (phase) {
            ArenaPhase.INTERMISSION -> {
                if (phaseTicks >= config.intermissionTicks) startWave()
            }
            ArenaPhase.COMBAT -> updateSpawning()
            ArenaPhase.GAME_OVER -> Unit
        }
        updatePlayer(input)
        updateEnemies()
        updateProjectiles()
        updatePickups()
        if (phase == ArenaPhase.COMBAT && spawnQueue.isEmpty() && enemies.isEmpty()) {
            wavesCleared++
            val bonus = 250 * wave
            hud.addScore(bonus)
            hud.showMessage("Wave $wave cleared +$bonus", 2.5f)
            // A breather pickup between waves.
            dropPickup(
                if (playerHealth < config.playerMaxHealth * 0.55f) {
                    PickupKind.HEALTH
                } else {
                    PickupKind.SCORE
                },
                Vec2(rng.nextFloatInRange(-6f, 6f), rng.nextFloatInRange(-4f, 4f)),
            )
            phase = ArenaPhase.INTERMISSION
            phaseTicks = 0
        }
        if (playerHealth <= 0f) {
            playerHealth = 0f
            phase = ArenaPhase.GAME_OVER
            hud.showMessage("Game over", 5f)
        }
    }

    private fun updateTimers() {
        if (fireCooldown > 0) fireCooldown--
        if (dashCooldown > 0) dashCooldown--
        if (invulnerableTicks > 0) invulnerableTicks--
        if (shieldTicks > 0) shieldTicks--
        if (rapidFireTicks > 0) rapidFireTicks--
        if (comboTimerTicks > 0) {
            comboTimerTicks--
            if (comboTimerTicks == 0) combo = 0
        }
    }

    private fun updateSpawning() {
        if (spawnQueue.isEmpty()) return
        if (enemies.size >= config.maxEnemiesAlive) return
        spawnTimerTicks--
        if (spawnTimerTicks <= 0) {
            val batch = min(3, spawnQueue.size)
            repeat(batch) { spawnEnemy(spawnQueue.removeAt(0)) }
            spawnTimerTicks = max(24, 70 - wave * 4)
        }
    }

    private fun updatePlayer(input: ArenaInput) {
        val move = clampLength(input.move, 1f)
        if (input.dash && dashCooldown <= 0 && dashRemaining <= 0) {
            dashDirection = if (move.lengthSquared() > 0.01f) move.normalized() else safeAim(input.aim)
            dashRemaining = config.dashTicks
            dashCooldown = config.dashCooldownTicks
            invulnerableTicks = max(invulnerableTicks, config.dashTicks + 4)
            dashesUsed++
        }
        playerVelocity =
            if (dashRemaining > 0) {
                dashRemaining--
                dashDirection * (config.playerSpeed * 3.1f)
            } else {
                move * config.playerSpeed
            }
        playerPosition = clampToArena(playerPosition + playerVelocity * DT, config.playerRadius)
        if (input.firing && fireCooldown <= 0) {
            val aim = safeAim(input.aim)
            // Slight deterministic spread.
            val spread = (rng.nextFloat() - 0.5f) * 0.045f
            val direction = rotate(aim, spread)
            projectiles +=
                Projectile(
                    position = playerPosition + direction * (config.playerRadius + 0.25f),
                    velocity = direction * config.projectileSpeed,
                    damage = config.projectileDamage,
                    fromPlayer = true,
                )
            shotsFired++
            fireCooldown =
                if (rapidFireTicks > 0) {
                    max(2, config.fireCooldownTicks / 3)
                } else {
                    config.fireCooldownTicks
                }
        }
    }

    private fun updateEnemies() {
        for (enemy in enemies) {
            if (enemy.flashTicks > 0) enemy.flashTicks--
            val toPlayer = playerPosition - enemy.position
            val distance = max(toPlayer.length(), 0.001f)
            val direction = toPlayer / distance
            var desired: Vec2 =
                when (enemy.kind) {
                    EnemyKind.CHASER -> direction * enemy.speed
                    EnemyKind.TANK -> direction * enemy.speed
                    EnemyKind.SHOOTER -> {
                        val preferredRange = 9f
                        val radial =
                            when {
                                distance > preferredRange + 1f -> direction
                                distance < preferredRange - 1.5f -> direction * -1f
                                else -> Vec2.ZERO
                            }
                        val strafe = Vec2(-direction.y, direction.x) * enemy.strafeSign
                        if (rng.chance(0.004f)) enemy.strafeSign = -enemy.strafeSign
                        clampLength(radial + strafe * 0.7f, 1f) * enemy.speed
                    }
                    EnemyKind.DASHER -> dasherVelocity(enemy, direction, distance)
                }
            // Separation from other enemies (cheap O(n^2), n is capped).
            var separation = Vec2.ZERO
            for (other in enemies) {
                if (other === enemy) continue
                val offset = enemy.position - other.position
                val offsetDistance = offset.length()
                val minDistance = enemy.radius + other.radius
                if (offsetDistance in 0.001f..minDistance) {
                    separation += (offset / offsetDistance) * (minDistance - offsetDistance) * 6f
                }
            }
            desired += separation
            // Smooth steering toward desired velocity; knockback decays in.
            enemy.velocity = enemy.velocity.lerp(desired, 0.12f)
            enemy.position = clampToArena(enemy.position + enemy.velocity * DT, enemy.radius)
            updateEnemyAttack(enemy, direction, distance)
            // Contact damage.
            if (distance < enemy.radius + config.playerRadius) {
                damagePlayer(enemy.contactDamage)
                // Bounce the enemy back so contact is not a continuous drain.
                enemy.velocity = direction * -4f
                enemy.position =
                    clampToArena(
                        playerPosition - direction * (enemy.radius + config.playerRadius + 0.05f),
                        enemy.radius,
                    )
            }
        }
    }

    private fun dasherVelocity(
        enemy: Enemy,
        direction: Vec2,
        distance: Float,
    ): Vec2 {
        // dashStateTicks counts down: telegraph band first (stands still,
        // tracking the player), then the dash band along the locked line.
        return when {
            enemy.dashStateTicks > DASH_ACTIVE_TICKS -> {
                enemy.dashStateTicks--
                enemy.dashDirection = direction
                Vec2.ZERO
            }
            enemy.dashStateTicks > 0 -> {
                enemy.dashStateTicks--
                enemy.dashDirection * enemy.speed * 4.6f
            }
            else -> {
                if (distance < 8.5f && rng.chance(0.02f)) {
                    enemy.dashStateTicks = DASH_TELEGRAPH_TICKS + DASH_ACTIVE_TICKS
                    enemy.dashDirection = direction
                }
                direction * enemy.speed
            }
        }
    }

    private fun updateEnemyAttack(
        enemy: Enemy,
        direction: Vec2,
        distance: Float,
    ) {
        if (enemy.kind != EnemyKind.SHOOTER && enemy.kind != EnemyKind.TANK) return
        if (enemy.fireCooldownTicks > 0) {
            enemy.fireCooldownTicks--
            return
        }
        if (distance > 16f) return
        val shots = if (enemy.kind == EnemyKind.TANK) 3 else 1
        for (shot in 0 until shots) {
            val spreadAngle = (shot - (shots - 1) / 2f) * 0.16f
            val aim = rotate(direction, spreadAngle)
            projectiles +=
                Projectile(
                    position = enemy.position + aim * (enemy.radius + 0.3f),
                    velocity = aim * 11.5f,
                    damage = if (enemy.kind == EnemyKind.TANK) 12f else 9f,
                    fromPlayer = false,
                )
        }
        enemy.fireCooldownTicks =
            if (enemy.kind == EnemyKind.TANK) {
                rng.nextIntInRange(150, 210)
            } else {
                rng.nextIntInRange(110, 170)
            }
    }

    private fun updateProjectiles() {
        val iterator = projectiles.iterator()
        while (iterator.hasNext()) {
            val projectile = iterator.next()
            projectile.position += projectile.velocity * DT
            projectile.lifeTicks--
            var consumed =
                projectile.lifeTicks <= 0 ||
                    abs(projectile.position.x) > config.halfWidth ||
                    abs(projectile.position.y) > config.halfHeight
            if (!consumed && projectile.fromPlayer) {
                for (enemy in enemies) {
                    if (!enemy.alive) continue
                    if (projectile.position.distanceTo(enemy.position) <=
                        enemy.radius + projectile.radius
                    ) {
                        damageEnemy(enemy, projectile.damage, projectile.velocity)
                        shotsHit++
                        consumed = true
                        break
                    }
                }
            } else if (!consumed && !projectile.fromPlayer) {
                if (projectile.position.distanceTo(playerPosition) <=
                    config.playerRadius + projectile.radius
                ) {
                    damagePlayer(projectile.damage)
                    consumed = true
                }
            }
            if (consumed) iterator.remove()
        }
        enemies.removeAll { !it.alive }
    }

    private fun damageEnemy(
        enemy: Enemy,
        damage: Float,
        projectileVelocity: Vec2,
    ) {
        enemy.health -= damage
        enemy.flashTicks = 4
        val knockbackScale = if (enemy.kind == EnemyKind.TANK) 0.4f else 2.2f
        if (projectileVelocity.lengthSquared() > 0.01f) {
            enemy.velocity += projectileVelocity.normalized() * knockbackScale
        }
        if (!enemy.alive) {
            kills++
            combo++
            comboTimerTicks = COMBO_WINDOW_TICKS
            highestCombo = max(highestCombo, combo)
            hud.addScore(enemy.scoreValue * comboMultiplier)
            maybeDropPickup(enemy)
        }
    }

    private fun maybeDropPickup(enemy: Enemy) {
        val dropChance =
            when (enemy.kind) {
                EnemyKind.TANK -> 1f
                EnemyKind.DASHER -> 0.22f
                EnemyKind.SHOOTER -> 0.16f
                EnemyKind.CHASER -> 0.1f
            }
        if (!rng.chance(dropChance)) return
        val kind =
            when {
                playerHealth < config.playerMaxHealth * 0.4f && rng.chance(0.6f) ->
                    PickupKind.HEALTH
                else ->
                    when (rng.nextInt(5)) {
                        0 -> PickupKind.HEALTH
                        1 -> PickupKind.RAPID_FIRE
                        2 -> PickupKind.SHIELD
                        3 -> PickupKind.BOMB
                        else -> PickupKind.SCORE
                    }
            }
        dropPickup(kind, enemy.position)
    }

    private fun dropPickup(
        kind: PickupKind,
        position: Vec2,
    ) {
        pickups += ArenaPickup(kind, clampToArena(position, 0.7f))
    }

    private fun updatePickups() {
        val iterator = pickups.iterator()
        while (iterator.hasNext()) {
            val pickup = iterator.next()
            pickup.lifeTicks--
            if (pickup.lifeTicks <= 0) {
                iterator.remove()
                continue
            }
            // Magnetism: nearby pickups drift toward the player.
            val toPlayer = playerPosition - pickup.position
            val distance = toPlayer.length()
            if (distance in 0.001f..3.2f) {
                pickup.position += (toPlayer / distance) * (4.5f * DT)
            }
            if (distance <= pickup.radius + config.playerRadius) {
                applyPickup(pickup.kind)
                pickupsCollected++
                iterator.remove()
            }
        }
    }

    private fun applyPickup(kind: PickupKind) {
        when (kind) {
            PickupKind.HEALTH -> {
                playerHealth = min(config.playerMaxHealth, playerHealth + 30f)
                hud.showMessage("+30 health", 1.5f)
            }
            PickupKind.RAPID_FIRE -> {
                rapidFireTicks = 60 * 8
                hud.showMessage("Rapid fire!", 1.5f)
            }
            PickupKind.SHIELD -> {
                shieldTicks = 60 * 10
                hud.showMessage("Shield up", 1.5f)
            }
            PickupKind.SCORE -> {
                hud.addScore(300 * comboMultiplier)
                hud.showMessage("Bonus score", 1.5f)
            }
            PickupKind.BOMB -> {
                hud.showMessage("Bomb!", 1.5f)
                val victims = enemies.filter { it.position.distanceTo(playerPosition) <= 7f }
                for (victim in victims.toList()) {
                    damageEnemy(victim, 90f, victim.position - playerPosition)
                }
                enemies.removeAll { !it.alive }
            }
        }
    }

    private fun damagePlayer(amount: Float) {
        if (invulnerableTicks > 0 || phase == ArenaPhase.GAME_OVER) return
        if (shieldTicks > 0) {
            shieldTicks = max(0, shieldTicks - 90)
            invulnerableTicks = 20
            return
        }
        playerHealth -= amount
        damageTaken += amount
        invulnerableTicks = 30
        combo = 0
        comboTimerTicks = 0
    }

    private fun clampToArena(
        position: Vec2,
        radius: Float,
    ): Vec2 =
        Vec2(
            position.x.coerceIn(-config.halfWidth + radius, config.halfWidth - radius),
            position.y.coerceIn(-config.halfHeight + radius, config.halfHeight - radius),
        )

    private fun clampLength(
        vector: Vec2,
        maxLength: Float,
    ): Vec2 {
        val length = vector.length()
        return if (length > maxLength) vector * (maxLength / length) else vector
    }

    private fun safeAim(aim: Vec2): Vec2 = if (aim.lengthSquared() > 0.0001f) aim.normalized() else Vec2(1f, 0f)

    private fun rotate(
        vector: Vec2,
        angleRadians: Float,
    ): Vec2 {
        val cosine = cos(angleRadians)
        val sine = sin(angleRadians)
        return Vec2(vector.x * cosine - vector.y * sine, vector.x * sine + vector.y * cosine)
    }

    /**
     * Built-in autopilot: kites the nearest enemy at mid range, strafes,
     * leads targets, dashes out of danger, and fetches pickups when hurt
     * or when the arena is calm. Deterministic (pure function of state).
     */
    public fun autopilotInput(): ArenaInput {
        val nearest = enemies.minByOrNull { it.position.distanceTo(playerPosition) }
        var move = Vec2.ZERO
        var aim = Vec2(1f, 0f)
        var firing = false
        var dash = false
        if (nearest != null) {
            val toEnemy = nearest.position - playerPosition
            val distance = max(toEnemy.length(), 0.001f)
            val direction = toEnemy / distance
            // Lead the target by projectile travel time.
            val travelTicks = distance / (config.projectileSpeed * DT)
            val predicted = nearest.position + nearest.velocity * (travelTicks * DT)
            aim = predicted - playerPosition
            firing = distance < 17f
            val desiredRange = 7.5f
            val radial =
                when {
                    distance < desiredRange - 1f -> direction * -1f
                    distance > desiredRange + 2f -> direction
                    else -> Vec2.ZERO
                }
            val strafeDirection = if ((tick / 90) % 2L == 0L) 1f else -1f
            val strafe = Vec2(-direction.y, direction.x) * strafeDirection * 0.8f
            move = radial + strafe
            // Dodge incoming projectiles and point-blank enemies.
            val threat =
                projectiles.firstOrNull { projectile ->
                    !projectile.fromPlayer &&
                        projectile.position.distanceTo(playerPosition) < 2.6f
                }
            if (threat != null) {
                val dodge = Vec2(-threat.velocity.y, threat.velocity.x)
                move = if (dodge.lengthSquared() > 0.01f) dodge.normalized() else move
                dash = dashReady && threat.position.distanceTo(playerPosition) < 1.6f
            }
            if (distance < 2.2f && dashReady) {
                move = direction * -1f
                dash = true
            }
        }
        // Pickup seeking overrides kiting when hurt or unthreatened.
        val wantedPickup =
            pickups
                .filter { pickup ->
                    pickup.kind == PickupKind.HEALTH &&
                        playerHealth < config.playerMaxHealth * 0.75f ||
                        nearest == null ||
                        pickup.position.distanceTo(playerPosition) < 4f
                }.minByOrNull { it.position.distanceTo(playerPosition) }
        if (wantedPickup != null) {
            val toPickup = wantedPickup.position - playerPosition
            if (toPickup.length() > 0.4f) {
                move = toPickup.normalized()
            }
        }
        // Stay off the walls.
        if (abs(playerPosition.x) > config.halfWidth - 2.5f) {
            move = Vec2(-signOf(playerPosition.x), move.y)
        }
        if (abs(playerPosition.y) > config.halfHeight - 2.5f) {
            move = Vec2(move.x, -signOf(playerPosition.y))
        }
        return ArenaInput(
            move = clampLength(move, 1f),
            aim = aim,
            firing = firing,
            dash = dash,
        )
    }

    private fun signOf(value: Float): Float = if (value >= 0f) 1f else -1f

    /** Angle of the player aim helper for renderers/tests. */
    public fun aimAngle(input: ArenaInput): Float = atan2(input.aim.y, input.aim.x)

    /** FNV-1a over quantised state: identical runs hash identically. */
    public fun stateHash(): String {
        var hash = -3750763034362895579L

        fun mix(value: Long) {
            hash = hash xor value
            hash *= 1099511628211L
        }

        fun mixFloat(value: Float) = mix((value * 1000f).toInt().toLong())
        mix(tick)
        mix(wave.toLong())
        mix(score.toLong())
        mixFloat(playerPosition.x)
        mixFloat(playerPosition.y)
        mixFloat(playerHealth)
        mix(combo.toLong())
        for (enemy in enemies.sortedBy { it.id }) {
            mix(enemy.id.toLong())
            mix(enemy.kind.ordinal.toLong())
            mixFloat(enemy.position.x)
            mixFloat(enemy.position.y)
            mixFloat(enemy.health)
        }
        mix(projectiles.size.toLong())
        mix(pickups.size.toLong())
        mix(kills.toLong())
        return hash.toULong().toString(16).padStart(16, '0')
    }

    public fun report(ticksRun: Int): ArenaReport =
        ArenaReport(
            seed = seed,
            ticksRun = ticksRun,
            wave = wave,
            phase = phase,
            score = score,
            playerHealth = playerHealth,
            enemiesAlive = enemies.size,
            stats = stats(),
            stateHash = stateHash(),
            hudLine =
                hud.scoreLine() +
                    " wave=$wave hp=${playerHealth.toInt()} combo=x$comboMultiplier" +
                    " enemies=$enemiesRemaining",
        )

    public companion object {
        public const val DT: Float = 1f / 60f
        private const val TAU: Float = 6.2831855f
        private const val COMBO_WINDOW_TICKS: Int = 240
        private const val DASH_TELEGRAPH_TICKS: Int = 26
        private const val DASH_ACTIVE_TICKS: Int = 16

        public fun distance(
            a: Vec2,
            b: Vec2,
        ): Float = sqrt((a.x - b.x) * (a.x - b.x) + (a.y - b.y) * (a.y - b.y))
    }
}
