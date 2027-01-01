package dev.ma3d.sample.slice

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Three playable sample games as deterministic headless logic (no rendering):
 * a platformer, a top-down racer and a tower defense. Each exposes step()
 * with fixed dt, scripted-input friendly state, win/lose conditions and a
 * state hash for golden tests. A renderer can draw from the public state.
 */

// ---------------------------------------------------------------- platformer

public data class Platform(
    public val x: Float,
    public val y: Float,
    public val width: Float,
    public val height: Float,
    public val movingRange: Float = 0f,
    public val movingSpeed: Float = 0f,
) {
    public fun offsetAt(timeSeconds: Float): Float = if (movingRange == 0f) 0f else sin(timeSeconds * movingSpeed) * movingRange

    public fun leftAt(timeSeconds: Float): Float = x + offsetAt(timeSeconds)

    public fun rightAt(timeSeconds: Float): Float = leftAt(timeSeconds) + width

    public val top: Float get() = y + height
}

public data class Coin(
    public val x: Float,
    public val y: Float,
    public var collected: Boolean = false,
)

public data class Enemy(
    public var x: Float,
    public val y: Float,
    public val patrolMinX: Float,
    public val patrolMaxX: Float,
    public var direction: Float = 1f,
    public val speed: Float = 1.2f,
    public var alive: Boolean = true,
)

/**
 * 2D platformer: AABB player with coyote time, jump buffering, variable jump
 * height, moving platforms, coins, patrolling enemies (stomp to kill),
 * spikes via hazard zones, goal flag, lives and respawn.
 */
public class PlatformerGame(
    public val platforms: List<Platform>,
    public val coins: List<Coin>,
    public val enemies: List<Enemy>,
    public val spawnX: Float = 0f,
    public val spawnY: Float = 1f,
    public val goalX: Float = 30f,
    public val killY: Float = -5f,
) {
    public var playerX: Float = spawnX
        private set
    public var playerY: Float = spawnY
        private set
    public var velocityX: Float = 0f
        private set
    public var velocityY: Float = 0f
        private set
    public var grounded: Boolean = false
        private set
    public var facing: Float = 1f
        private set
    public var coinsCollected: Int = 0
        private set
    public var lives: Int = 3
        private set
    public var deaths: Int = 0
        private set
    public var won: Boolean = false
        private set
    public var timeSeconds: Float = 0f
        private set
    public var tickCount: Long = 0L
        private set

    private var coyoteTimer: Float = 0f
    private var jumpBufferTimer: Float = 0f
    private var jumpHeld: Boolean = false
    private var standingPlatform: Platform? = null
    private var previousPlatformOffset: Float = 0f

    public val gameOver: Boolean get() = lives <= 0

    public fun step(
        dt: Float,
        moveAxis: Float,
        jumpPressed: Boolean,
        jumpHeldNow: Boolean,
    ) {
        require(dt > 0f && dt <= 0.1f) { "dt must be in (0, 0.1]" }
        if (won || gameOver) return
        tickCount++
        timeSeconds += dt

        // Carry the player with a moving platform.
        standingPlatform?.let { platform ->
            val offset = platform.offsetAt(timeSeconds)
            playerX += offset - previousPlatformOffset
            previousPlatformOffset = offset
        }

        val acceleration = if (grounded) 60f else 35f
        val maxSpeed = 6f
        velocityX += moveAxis.coerceIn(-1f, 1f) * acceleration * dt
        if (moveAxis == 0f) {
            val friction = if (grounded) 50f else 2f
            velocityX = approach(velocityX, 0f, friction * dt)
        }
        velocityX = velocityX.coerceIn(-maxSpeed, maxSpeed)
        if (moveAxis != 0f) facing = if (moveAxis > 0f) 1f else -1f

        if (grounded) coyoteTimer = COYOTE_SECONDS else coyoteTimer -= dt
        if (jumpPressed) jumpBufferTimer = JUMP_BUFFER_SECONDS else jumpBufferTimer -= dt

        if (jumpBufferTimer > 0f && coyoteTimer > 0f) {
            velocityY = JUMP_VELOCITY
            grounded = false
            coyoteTimer = 0f
            jumpBufferTimer = 0f
            standingPlatform = null
        }
        // Variable jump height: releasing jump early cuts upward velocity.
        if (jumpHeld && !jumpHeldNow && velocityY > 4f) {
            velocityY = 4f
        }
        jumpHeld = jumpHeldNow

        velocityY -= GRAVITY * dt
        velocityY = max(velocityY, -MAX_FALL_SPEED)

        // Integrate X then resolve, then Y then resolve (standard AABB sweep).
        playerX += velocityX * dt
        resolveHorizontal()
        val previousBottom = playerY
        playerY += velocityY * dt
        resolveVertical(previousBottom)

        // Coins.
        for (coin in coins) {
            if (!coin.collected && abs(coin.x - playerX) < 0.5f && abs(coin.y - (playerY + 0.5f)) < 0.7f) {
                coin.collected = true
                coinsCollected++
            }
        }

        // Enemies.
        for (enemy in enemies) {
            if (!enemy.alive) continue
            enemy.x += enemy.direction * enemy.speed * dt
            if (enemy.x > enemy.patrolMaxX) {
                enemy.x = enemy.patrolMaxX
                enemy.direction = -1f
            } else if (enemy.x < enemy.patrolMinX) {
                enemy.x = enemy.patrolMinX
                enemy.direction = 1f
            }
            val overlapX = abs(enemy.x - playerX) < 0.6f
            val overlapY = playerY < enemy.y + 0.6f && playerY + PLAYER_HEIGHT > enemy.y
            if (overlapX && overlapY) {
                if (velocityY < -1f && playerY > enemy.y + 0.3f) {
                    enemy.alive = false
                    velocityY = JUMP_VELOCITY * 0.65f
                } else {
                    die()
                    return
                }
            }
        }

        if (playerY < killY) {
            die()
            return
        }
        if (playerX >= goalX) won = true
    }

    private fun resolveHorizontal() {
        for (platform in platforms) {
            val left = platform.leftAt(timeSeconds)
            val right = platform.rightAt(timeSeconds)
            val overlapX = playerX + PLAYER_HALF_WIDTH > left && playerX - PLAYER_HALF_WIDTH < right
            val overlapY = playerY < platform.top - 0.01f && playerY + PLAYER_HEIGHT > platform.y
            if (overlapX && overlapY) {
                if (velocityX > 0f) {
                    playerX = left - PLAYER_HALF_WIDTH
                } else if (velocityX < 0f) {
                    playerX = right + PLAYER_HALF_WIDTH
                }
                velocityX = 0f
            }
        }
    }

    private fun resolveVertical(previousBottom: Float) {
        grounded = false
        standingPlatform = null
        for (platform in platforms) {
            val left = platform.leftAt(timeSeconds)
            val right = platform.rightAt(timeSeconds)
            val overlapX = playerX + PLAYER_HALF_WIDTH > left && playerX - PLAYER_HALF_WIDTH < right
            if (!overlapX) continue
            if (velocityY <= 0f && previousBottom >= platform.top - 0.05f && playerY <= platform.top) {
                playerY = platform.top
                velocityY = 0f
                grounded = true
                standingPlatform = platform
                previousPlatformOffset = platform.offsetAt(timeSeconds)
            } else if (velocityY > 0f &&
                playerY + PLAYER_HEIGHT > platform.y &&
                previousBottom + PLAYER_HEIGHT <= platform.y + 0.05f
            ) {
                playerY = platform.y - PLAYER_HEIGHT
                velocityY = 0f
            }
        }
    }

    private fun die() {
        deaths++
        lives--
        if (lives > 0) {
            playerX = spawnX
            playerY = spawnY
            velocityX = 0f
            velocityY = 0f
        }
    }

    private fun approach(
        value: Float,
        target: Float,
        maxDelta: Float,
    ): Float =
        when {
            value < target -> min(value + maxDelta, target)
            value > target -> max(value - maxDelta, target)
            else -> target
        }

    public fun stateHash(): String {
        var hash = -3750763034362895579L

        fun mix(value: Long) {
            hash = (hash xor value) * 1099511628211L
        }
        mix(playerX.toRawBits().toLong())
        mix(playerY.toRawBits().toLong())
        mix(coinsCollected.toLong())
        mix(lives.toLong())
        mix(tickCount)
        for (enemy in enemies) {
            mix(enemy.x.toRawBits().toLong())
            mix(if (enemy.alive) 1L else 0L)
        }
        return "%016x".format(hash)
    }

    public companion object {
        public const val GRAVITY: Float = 28f
        public const val JUMP_VELOCITY: Float = 11.5f
        public const val MAX_FALL_SPEED: Float = 18f
        public const val PLAYER_HALF_WIDTH: Float = 0.3f
        public const val PLAYER_HEIGHT: Float = 0.9f
        public const val COYOTE_SECONDS: Float = 0.1f
        public const val JUMP_BUFFER_SECONDS: Float = 0.12f

        /** Built-in level: ground, steps, a gap, moving platform, enemies, coins. */
        public fun demoLevel(): PlatformerGame {
            val platforms =
                listOf(
                    Platform(-4f, -1f, 14f, 1f),
                    Platform(11f, 0.5f, 3f, 0.5f),
                    Platform(15.5f, 1.5f, 3f, 0.5f),
                    Platform(20f, 2f, 2.5f, 0.5f, movingRange = 1.8f, movingSpeed = 0.9f),
                    Platform(25f, 2.5f, 8f, 0.5f),
                )
            val coins =
                listOf(
                    Coin(3f, 1f),
                    Coin(6f, 1f),
                    Coin(12.5f, 2f),
                    Coin(17f, 3f),
                    Coin(27f, 4f),
                    Coin(30f, 4f),
                )
            val enemies =
                listOf(
                    Enemy(7f, 0f, 5f, 9f),
                    Enemy(28f, 3f, 26f, 31f),
                )
            return PlatformerGame(platforms, coins, enemies, goalX = 32f)
        }
    }
}

// --------------------------------------------------------------------- racer

public data class TrackPoint(
    public val x: Float,
    public val y: Float,
)

/**
 * Top-down arcade racer on a closed spline-ish track (polyline centerline with
 * width): bicycle-lite steering, drift, off-track slowdown, checkpoints in
 * order, lap timing and best lap.
 */
public class TopDownRacer(
    public val centerline: List<TrackPoint>,
    public val trackHalfWidth: Float = 4f,
    public val lapsToWin: Int = 3,
) {
    init {
        require(centerline.size >= 4) { "track needs at least 4 points" }
    }

    public var carX: Float = centerline[0].x
        private set
    public var carY: Float = centerline[0].y
        private set
    public var headingRadians: Float =
        atan2(
            centerline[1].y - centerline[0].y,
            centerline[1].x - centerline[0].x,
        )
        private set
    public var speed: Float = 0f
        private set
    public var driftFactor: Float = 0f
        private set
    public var lap: Int = 1
        private set
    public var nextCheckpoint: Int = 1
        private set
    public var raceTimeSeconds: Float = 0f
        private set
    public var currentLapSeconds: Float = 0f
        private set
    public var bestLapSeconds: Float = Float.POSITIVE_INFINITY
        private set
    public var finished: Boolean = false
        private set
    public var offTrack: Boolean = false
        private set

    private var velocityX: Float = 0f
    private var velocityY: Float = 0f

    /** Distance from a point to the track centerline (min over segments). */
    public fun distanceToTrack(
        x: Float,
        y: Float,
    ): Float {
        var best = Float.POSITIVE_INFINITY
        for (i in centerline.indices) {
            val a = centerline[i]
            val b = centerline[(i + 1) % centerline.size]
            best = min(best, distanceToSegment(x, y, a, b))
        }
        return best
    }

    private fun distanceToSegment(
        x: Float,
        y: Float,
        a: TrackPoint,
        b: TrackPoint,
    ): Float {
        val abx = b.x - a.x
        val aby = b.y - a.y
        val lengthSq = abx * abx + aby * aby
        val t =
            if (lengthSq == 0f) {
                0f
            } else {
                (((x - a.x) * abx + (y - a.y) * aby) / lengthSq).coerceIn(0f, 1f)
            }
        val px = a.x + abx * t
        val py = a.y + aby * t
        return sqrt((x - px) * (x - px) + (y - py) * (y - py))
    }

    /**
     * [throttle] -1..1, [steering] -1..1, [handbrake] enables drift.
     */
    public fun step(
        dt: Float,
        throttle: Float,
        steering: Float,
        handbrake: Boolean = false,
    ) {
        require(dt > 0f && dt <= 0.1f) { "dt must be in (0, 0.1]" }
        if (finished) return
        raceTimeSeconds += dt
        currentLapSeconds += dt

        offTrack = distanceToTrack(carX, carY) > trackHalfWidth
        val maxSpeed = if (offTrack) 9f else 26f
        val acceleration = if (offTrack) 7f else 14f
        speed += throttle.coerceIn(-1f, 1f) * acceleration * dt
        // Rolling resistance / drag.
        speed -= speed * (if (offTrack) 0.9f else 0.25f) * dt
        if (handbrake) speed -= speed * 1.6f * dt
        speed = speed.coerceIn(-8f, maxSpeed)

        val steerAmount = steering.coerceIn(-1f, 1f)
        val turnRate = 2.4f * (abs(speed) / (abs(speed) + 6f)) * if (speed < 0f) -1f else 1f
        headingRadians += steerAmount * turnRate * dt * if (handbrake) 1.5f else 1f

        // Velocity chases heading direction; handbrake lowers grip (drift).
        val grip = if (handbrake) 2.2f else 9f
        val targetVx = cos(headingRadians) * speed
        val targetVy = sin(headingRadians) * speed
        val blend = (grip * dt).coerceIn(0f, 1f)
        velocityX += (targetVx - velocityX) * blend
        velocityY += (targetVy - velocityY) * blend
        val velocityAngle = atan2(velocityY, velocityX)
        driftFactor =
            if (abs(speed) > 2f) {
                abs(angleDifference(velocityAngle, headingRadians))
            } else {
                0f
            }

        carX += velocityX * dt
        carY += velocityY * dt

        // Checkpoints must be visited in order; checkpoint 0 is start/finish.
        val checkpoint = centerline[nextCheckpoint % centerline.size]
        val dx = carX - checkpoint.x
        val dy = carY - checkpoint.y
        if (dx * dx + dy * dy < CHECKPOINT_RADIUS * CHECKPOINT_RADIUS) {
            if (nextCheckpoint % centerline.size == 0) {
                // Completed a lap.
                if (currentLapSeconds < bestLapSeconds) bestLapSeconds = currentLapSeconds
                currentLapSeconds = 0f
                lap++
                if (lap > lapsToWin) {
                    finished = true
                    lap = lapsToWin
                }
            }
            nextCheckpoint++
        }
    }

    private fun angleDifference(
        a: Float,
        b: Float,
    ): Float {
        var diff = a - b
        while (diff > Math.PI.toFloat()) diff -= 2f * Math.PI.toFloat()
        while (diff < -Math.PI.toFloat()) diff += 2f * Math.PI.toFloat()
        return diff
    }

    /** Steering suggestion toward the next checkpoint (simple AI / autopilot). */
    public fun autopilotInput(): Pair<Float, Float> {
        val target = centerline[nextCheckpoint % centerline.size]
        val desired = atan2(target.y - carY, target.x - carX)
        val diff = angleDifference(desired, headingRadians)
        val steering = (diff * 2f).coerceIn(-1f, 1f)
        val throttle = if (abs(diff) > 1.2f) 0.2f else 1f
        return throttle to steering
    }

    public fun stateHash(): String {
        var hash = -3750763034362895579L

        fun mix(value: Long) {
            hash = (hash xor value) * 1099511628211L
        }
        mix(carX.toRawBits().toLong())
        mix(carY.toRawBits().toLong())
        mix(headingRadians.toRawBits().toLong())
        mix(lap.toLong())
        mix(nextCheckpoint.toLong())
        return "%016x".format(hash)
    }

    public companion object {
        public const val CHECKPOINT_RADIUS: Float = 6f

        /** Rounded-rectangle circuit. */
        public fun demoTrack(): TopDownRacer {
            val points = mutableListOf<TrackPoint>()
            val corners =
                listOf(
                    TrackPoint(30f, 12f),
                    TrackPoint(-30f, 12f),
                    TrackPoint(-30f, -12f),
                    TrackPoint(30f, -12f),
                )
            // Subdivide edges so checkpoints guide the car around.
            for (i in corners.indices) {
                val a = corners[i]
                val b = corners[(i + 1) % corners.size]
                val subdivisions = 4
                for (s in 0 until subdivisions) {
                    val t = s.toFloat() / subdivisions
                    points.add(TrackPoint(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t))
                }
            }
            return TopDownRacer(points, trackHalfWidth = 5f, lapsToWin = 3)
        }
    }
}

// -------------------------------------------------------------- tower defense

public enum class TowerKind(
    public val cost: Int,
    public val range: Float,
    public val damage: Float,
    public val fireIntervalSeconds: Float,
) {
    ARROW(50, 3.2f, 12f, 0.5f),
    CANNON(120, 2.6f, 45f, 1.6f),
    FROST(80, 2.8f, 4f, 0.8f),
    SNIPER(150, 6.5f, 90f, 2.5f),
}

public class TdTower(
    public val kind: TowerKind,
    public val gridX: Int,
    public val gridY: Int,
) {
    public var level: Int = 1
        internal set
    public var cooldownSeconds: Float = 0f
        internal set
    public var kills: Int = 0
        internal set

    public val damage: Float get() = kind.damage * (1f + (level - 1) * 0.6f)
    public val range: Float get() = kind.range * (1f + (level - 1) * 0.1f)
    public val upgradeCost: Int get() = (kind.cost * 0.8f * level).toInt()
    public val centerX: Float get() = gridX + 0.5f
    public val centerY: Float get() = gridY + 0.5f
}

public class TdEnemy(
    public var x: Float,
    public var y: Float,
    public var health: Float,
    public val maxHealth: Float,
    public val speed: Float,
    public val reward: Int,
    public val damageToBase: Int = 1,
) {
    public var waypointIndex: Int = 1
        internal set
    public var slowFactor: Float = 1f
        internal set
    public var slowTimerSeconds: Float = 0f
        internal set
    public var distanceTravelled: Float = 0f
        internal set
    public val alive: Boolean get() = health > 0f
}

public data class TdProjectile(
    public var x: Float,
    public var y: Float,
    public val target: TdEnemy,
    public val damage: Float,
    public val kind: TowerKind,
    public val sourceTower: TdTower,
    public val splashRadius: Float = 0f,
)

/**
 * Grid tower defense: enemies follow a waypoint path, towers target the
 * furthest-travelled enemy in range (first), projectiles home, frost slows,
 * cannon splashes, economy from kills, waves scale, base lives, win/lose.
 */
public class TowerDefenseGame(
    public val gridWidth: Int = 16,
    public val gridHeight: Int = 10,
    public val path: List<TrackPoint>,
    startingGold: Int = 250,
    startingLives: Int = 20,
    public val totalWaves: Int = 10,
) {
    init {
        require(path.size >= 2) { "path needs at least 2 waypoints" }
    }

    public var gold: Int = startingGold
        private set
    public var lives: Int = startingLives
        private set
    public var wave: Int = 0
        private set
    public var score: Int = 0
        private set
    public var kills: Int = 0
        private set
    public var leaked: Int = 0
        private set
    public var timeSeconds: Float = 0f
        private set

    private val towers = mutableListOf<TdTower>()
    private val enemies = mutableListOf<TdEnemy>()
    private val projectiles = mutableListOf<TdProjectile>()
    private var spawnQueue: Int = 0
    private var spawnTimer: Float = 0f
    private var waveActive: Boolean = false

    public val towerCount: Int get() = towers.size
    public val enemyCount: Int get() = enemies.size
    public val projectileCount: Int get() = projectiles.size
    public val isWaveActive: Boolean get() = waveActive
    public val gameOver: Boolean get() = lives <= 0
    public val victory: Boolean get() = wave >= totalWaves && !waveActive && enemies.isEmpty() && lives > 0

    public fun towers(): List<TdTower> = towers.toList()

    public fun enemies(): List<TdEnemy> = enemies.toList()

    private fun isPathCell(
        gridX: Int,
        gridY: Int,
    ): Boolean {
        // A cell is path if its center is within 0.6 of any path segment.
        val cx = gridX + 0.5f
        val cy = gridY + 0.5f
        for (i in 0 until path.size - 1) {
            val a = path[i]
            val b = path[i + 1]
            val abx = b.x - a.x
            val aby = b.y - a.y
            val lengthSq = abx * abx + aby * aby
            val t =
                if (lengthSq == 0f) {
                    0f
                } else {
                    (((cx - a.x) * abx + (cy - a.y) * aby) / lengthSq).coerceIn(0f, 1f)
                }
            val px = a.x + abx * t
            val py = a.y + aby * t
            if (sqrt((cx - px) * (cx - px) + (cy - py) * (cy - py)) < 0.6f) return true
        }
        return false
    }

    public fun canBuildAt(
        gridX: Int,
        gridY: Int,
    ): Boolean =
        gridX in 0 until gridWidth &&
            gridY in 0 until gridHeight &&
            !isPathCell(gridX, gridY) &&
            towers.none { it.gridX == gridX && it.gridY == gridY }

    public fun buildTower(
        kind: TowerKind,
        gridX: Int,
        gridY: Int,
    ): Boolean {
        if (gold < kind.cost || !canBuildAt(gridX, gridY)) return false
        gold -= kind.cost
        towers.add(TdTower(kind, gridX, gridY))
        return true
    }

    public fun upgradeTower(
        gridX: Int,
        gridY: Int,
    ): Boolean {
        val tower = towers.firstOrNull { it.gridX == gridX && it.gridY == gridY } ?: return false
        if (tower.level >= 3 || gold < tower.upgradeCost) return false
        gold -= tower.upgradeCost
        tower.level++
        return true
    }

    public fun sellTower(
        gridX: Int,
        gridY: Int,
    ): Boolean {
        val tower = towers.firstOrNull { it.gridX == gridX && it.gridY == gridY } ?: return false
        gold += (tower.kind.cost * 0.7f).toInt()
        towers.remove(tower)
        return true
    }

    /** Starts the next wave; enemy count/health scale with the wave number. */
    public fun startNextWave(): Boolean {
        if (waveActive || wave >= totalWaves || gameOver) return false
        wave++
        spawnQueue = 6 + wave * 3
        spawnTimer = 0f
        waveActive = true
        return true
    }

    private fun spawnEnemy() {
        val healthScale = 1f + (wave - 1) * 0.45f
        val isBrute = spawnQueue % 7 == 0
        val health = (if (isBrute) 260f else 55f) * healthScale
        enemies.add(
            TdEnemy(
                x = path[0].x,
                y = path[0].y,
                health = health,
                maxHealth = health,
                speed = if (isBrute) 0.55f else 1.05f,
                reward = if (isBrute) 25 else 8,
                damageToBase = if (isBrute) 3 else 1,
            ),
        )
    }

    public fun step(dt: Float) {
        require(dt > 0f && dt <= 0.1f) { "dt must be in (0, 0.1]" }
        if (gameOver || victory) return
        timeSeconds += dt

        // Spawning.
        if (waveActive && spawnQueue > 0) {
            spawnTimer -= dt
            if (spawnTimer <= 0f) {
                spawnEnemy()
                spawnQueue--
                spawnTimer = 0.7f
            }
        }

        moveEnemies(dt)

        towersFire(dt)

        moveProjectiles(dt)

        // Wave completion bonus.
        if (waveActive && spawnQueue == 0 && enemies.isEmpty()) {
            waveActive = false
            gold += 30 + wave * 5
            score += wave * 100
        }
    }

    private fun moveEnemies(dt: Float) {
        // Enemy movement along waypoints.
        val iterator = enemies.iterator()
        while (iterator.hasNext()) {
            val enemy = iterator.next()
            if (!enemy.alive) {
                iterator.remove()
                continue
            }
            if (enemy.slowTimerSeconds > 0f) {
                enemy.slowTimerSeconds -= dt
                if (enemy.slowTimerSeconds <= 0f) enemy.slowFactor = 1f
            }
            if (enemy.waypointIndex >= path.size) {
                lives -= enemy.damageToBase
                leaked++
                iterator.remove()
                continue
            }
            val target = path[enemy.waypointIndex]
            val dx = target.x - enemy.x
            val dy = target.y - enemy.y
            val distance = sqrt(dx * dx + dy * dy)
            val stepDistance = enemy.speed * enemy.slowFactor * dt
            if (distance <= stepDistance) {
                enemy.x = target.x
                enemy.y = target.y
                enemy.distanceTravelled += distance
                enemy.waypointIndex++
            } else {
                enemy.x += dx / distance * stepDistance
                enemy.y += dy / distance * stepDistance
                enemy.distanceTravelled += stepDistance
            }
        }
    }

    private fun towersFire(dt: Float) {
        // Towers acquire targets (first = furthest travelled in range) and fire.
        for (tower in towers) {
            tower.cooldownSeconds -= dt
            if (tower.cooldownSeconds > 0f) continue
            val target =
                enemies
                    .filter { enemy ->
                        val dx = enemy.x - tower.centerX
                        val dy = enemy.y - tower.centerY
                        dx * dx + dy * dy <= tower.range * tower.range
                    }.maxByOrNull { it.distanceTravelled }
            if (target != null) {
                projectiles.add(
                    TdProjectile(
                        x = tower.centerX,
                        y = tower.centerY,
                        target = target,
                        damage = tower.damage,
                        kind = tower.kind,
                        sourceTower = tower,
                        splashRadius = if (tower.kind == TowerKind.CANNON) 1.1f else 0f,
                    ),
                )
                tower.cooldownSeconds = tower.kind.fireIntervalSeconds
            }
        }
    }

    private fun moveProjectiles(dt: Float) {
        // Projectiles home and impact.
        val projectileIterator = projectiles.iterator()
        while (projectileIterator.hasNext()) {
            val projectile = projectileIterator.next()
            val target = projectile.target
            if (!target.alive) {
                projectileIterator.remove()
                continue
            }
            val dx = target.x - projectile.x
            val dy = target.y - projectile.y
            val distance = sqrt(dx * dx + dy * dy)
            val stepDistance = PROJECTILE_SPEED * dt
            if (distance <= stepDistance + 0.15f) {
                applyHit(projectile, target)
                projectileIterator.remove()
            } else {
                projectile.x += dx / distance * stepDistance
                projectile.y += dy / distance * stepDistance
            }
        }
    }

    private fun applyHit(
        projectile: TdProjectile,
        target: TdEnemy,
    ) {
        val affected =
            if (projectile.splashRadius > 0f) {
                enemies.filter { enemy ->
                    val dx = enemy.x - target.x
                    val dy = enemy.y - target.y
                    dx * dx + dy * dy <= projectile.splashRadius * projectile.splashRadius
                }
            } else {
                listOf(target)
            }
        for (enemy in affected) {
            val wasAlive = enemy.alive
            enemy.health -= projectile.damage
            if (projectile.kind == TowerKind.FROST) {
                enemy.slowFactor = 0.45f
                enemy.slowTimerSeconds = 1.6f
            }
            if (wasAlive && !enemy.alive) {
                gold += enemy.reward
                score += enemy.reward * 2
                kills++
                projectile.sourceTower.kills++
            }
        }
    }

    public fun stateHash(): String {
        var hash = -3750763034362895579L

        fun mix(value: Long) {
            hash = (hash xor value) * 1099511628211L
        }
        mix(gold.toLong())
        mix(lives.toLong())
        mix(wave.toLong())
        mix(kills.toLong())
        mix(enemies.size.toLong())
        for (enemy in enemies) {
            mix(enemy.x.toRawBits().toLong())
            mix(enemy.health.toRawBits().toLong())
        }
        return "%016x".format(hash)
    }

    public companion object {
        public const val PROJECTILE_SPEED: Float = 9f

        /** S-shaped path across a 16x10 grid. */
        public fun demoGame(): TowerDefenseGame {
            val path =
                listOf(
                    TrackPoint(-0.5f, 2.5f),
                    TrackPoint(11.5f, 2.5f),
                    TrackPoint(11.5f, 7.5f),
                    TrackPoint(4.5f, 7.5f),
                    TrackPoint(4.5f, 5.5f),
                    TrackPoint(16.5f, 5.5f),
                )
            return TowerDefenseGame(path = path)
        }
    }
}
