package dev.ma3d.sample.puzzle

import dev.ma3d.gameplay.DeterministicRng
import dev.ma3d.gameplay.SaveDocument
import dev.ma3d.math.Vec2
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Puzzle Platforms: a complete tile-based puzzle-platformer, headless and
 * deterministic. Three hand-built levels with keys/doors, a switch-bridge,
 * pushable crates, spikes, checkpoints, collectible stars, a moving
 * platform, coyote time + jump buffering, deaths/respawn, level
 * progression and save games through [SaveDocument].
 *
 * Fixed 60 Hz tick, AABB-vs-tile collision resolved per axis, all
 * randomness (particle bursts) from one seeded RNG. The built-in autopilot
 * plays each level to the goal, which is what the sample main drives; the
 * final state hash is reproducible for a given seed.
 */

public data class PuzzleInput(
    public val moveX: Float = 0f,
    public val jumpPressed: Boolean = false,
    public val jumpHeld: Boolean = false,
) {
    public companion object {
        public val IDLE: PuzzleInput = PuzzleInput()
        public val RIGHT: PuzzleInput = PuzzleInput(moveX = 1f)
        public val LEFT: PuzzleInput = PuzzleInput(moveX = -1f)
    }
}

public enum class TileKind { EMPTY, SOLID, DOOR, BRIDGE, SPIKES }

public class Crate(
    public var position: Vec2,
    public var velocity: Vec2 = Vec2.ZERO,
) {
    public val halfSize: Float = 0.45f
}

public class MovingPlatform(
    public val start: Vec2,
    public val end: Vec2,
    public val periodTicks: Int,
    public val halfWidth: Float = 1.1f,
) {
    public var position: Vec2 = start
        private set
    public var delta: Vec2 = Vec2.ZERO
        private set

    init {
        require(periodTicks > 0) { "periodTicks must be > 0" }
    }

    /** Ping-pong motion with smooth ends; deterministic in tick. */
    public fun update(tick: Long) {
        val phase = (tick % (periodTicks * 2L)).toFloat() / periodTicks
        val fraction = if (phase <= 1f) phase else 2f - phase
        val smooth = fraction * fraction * (3f - 2f * fraction)
        val newPosition = start.lerp(end, smooth)
        delta = newPosition - position
        position = newPosition
    }
}

public data class LevelDef(
    public val name: String,
    public val rows: List<String>,
    public val parTicks: Int,
    public val platform: MovingPlatform? = null,
) {
    init {
        require(rows.isNotEmpty()) { "level $name needs rows" }
        require(parTicks > 0) { "parTicks must be > 0" }
    }

    public val width: Int get() = rows.maxOf { it.length }
    public val height: Int get() = rows.size
}

public object PuzzleLevels {
    /**
     * Legend: `#` solid, `D` door (needs key), `=` switch bridge,
     * `^` spikes, `K` key, `*` star, `S` switch, `B` crate,
     * `C` checkpoint, `P` player start, `G` goal.
     */
    public val LEVELS: List<LevelDef> =
        listOf(
            LevelDef(
                name = "First Steps",
                parTicks = 60 * 20,
                rows =
                    listOf(
                        "........................................",
                        "........................................",
                        "..........*.............................",
                        ".........###...........*................",
                        "......................###...............",
                        "....................................D...",
                        "....................................D...",
                        "..P........K........................D.G.",
                        "################...#####################",
                        "################...#####################",
                    ),
            ),
            LevelDef(
                name = "Switchback",
                parTicks = 60 * 30,
                rows =
                    listOf(
                        "........................................",
                        "........................................",
                        "....................*...................",
                        "...................###.......*..........",
                        ".................................###....",
                        "..P.....S...............B............G..",
                        "##########===========###################",
                        "##########^^^^^^^^^^^###################",
                    ),
                platform =
                    MovingPlatform(
                        start = Vec2(29.5f, 2.2f),
                        end = Vec2(29.5f, 4.8f),
                        periodTicks = 240,
                    ),
            ),
            LevelDef(
                name = "The Vault",
                parTicks = 60 * 40,
                rows =
                    listOf(
                        "........................................",
                        "............................*...........",
                        "...........................###..........",
                        "....................................D...",
                        "..............*.....................D...",
                        ".............###..........C.........D.G.",
                        "..P.....K...................#####^^#####",
                        "##################...###################",
                        "##################...###################",
                    ),
            ),
        )
}

public data class LevelResult(
    public val levelIndex: Int,
    public val levelName: String,
    public val completed: Boolean,
    public val ticks: Int,
    public val deaths: Int,
    public val starsCollected: Int,
    public val starsTotal: Int,
    public val beatPar: Boolean,
)

public data class PuzzleReport(
    public val seed: Long,
    public val levels: List<LevelResult>,
    public val totalTicks: Int,
    public val totalDeaths: Int,
    public val totalStars: Int,
    public val allCompleted: Boolean,
    public val stateHash: String,
    public val saveText: String,
)

/** Persistent progression: unlocked levels, best times, stars per level. */
public class PuzzleProgress(
    public val levelCount: Int,
) {
    public var unlockedLevels: Int = 1
        private set
    private val bestTicks: MutableMap<Int, Int> = mutableMapOf()
    private val stars: MutableMap<Int, Int> = mutableMapOf()
    public var totalDeaths: Int = 0
        private set

    public fun bestTicksFor(levelIndex: Int): Int? = bestTicks[levelIndex]

    public fun starsFor(levelIndex: Int): Int = stars[levelIndex] ?: 0

    public fun totalStars(): Int = stars.values.sum()

    public fun isUnlocked(levelIndex: Int): Boolean = levelIndex < unlockedLevels

    public fun recordResult(result: LevelResult) {
        totalDeaths += result.deaths
        if (!result.completed) return
        val previousBest = bestTicks[result.levelIndex]
        if (previousBest == null || result.ticks < previousBest) {
            bestTicks[result.levelIndex] = result.ticks
        }
        stars[result.levelIndex] =
            max(stars[result.levelIndex] ?: 0, result.starsCollected)
        unlockedLevels = max(unlockedLevels, min(levelCount, result.levelIndex + 2))
    }

    public fun toSaveDocument(): SaveDocument {
        val document = SaveDocument(version = SAVE_VERSION)
        document.putInt("progress", "unlockedLevels", unlockedLevels)
        document.putInt("progress", "totalDeaths", totalDeaths)
        for ((level, ticks) in bestTicks) {
            document.putInt("bestTicks", "level$level", ticks)
        }
        for ((level, count) in stars) {
            document.putInt("stars", "level$level", count)
        }
        return document
    }

    public fun serialize(): String = toSaveDocument().serialize()

    public companion object {
        public const val SAVE_VERSION: Int = 1

        public fun fromSaveText(
            text: String,
            levelCount: Int,
        ): PuzzleProgress {
            val document = SaveDocument.parse(text)
            val progress = PuzzleProgress(levelCount)
            progress.unlockedLevels =
                document.getInt("progress", "unlockedLevels", 1).coerceIn(1, levelCount)
            progress.totalDeaths = document.getInt("progress", "totalDeaths", 0)
            for (level in 0 until levelCount) {
                val best = document.getInt("bestTicks", "level$level", -1)
                if (best >= 0) progress.bestTicks[level] = best
                if (document.get("stars", "level$level") != null) {
                    progress.stars[level] = document.getInt("stars", "level$level", 0)
                }
            }
            return progress
        }
    }
}

/** One level attempt: physics, mechanics, particles, autopilot. */
public class PuzzleLevel(
    public val definition: LevelDef,
    seed: Long = 42L,
) {
    private val rng: DeterministicRng = DeterministicRng(seed)
    private val tiles: Array<Array<TileKind>>
    private var playerStart: Vec2 = Vec2(1.5f, 1.5f)
    private var goalPosition: Vec2 = Vec2.ZERO
    private val keyPositions: MutableList<Vec2> = mutableListOf()
    private val starPositions: MutableList<Vec2> = mutableListOf()
    private val switchPositions: MutableList<Vec2> = mutableListOf()
    private val checkpointPositions: MutableList<Vec2> = mutableListOf()

    public val crates: MutableList<Crate> = mutableListOf()
    public val platform: MovingPlatform? =
        definition.platform?.let {
            MovingPlatform(it.start, it.end, it.periodTicks, it.halfWidth)
        }

    public var tick: Long = 0
        private set
    public var playerPosition: Vec2 = Vec2.ZERO
        private set
    public var playerVelocity: Vec2 = Vec2.ZERO
        private set
    public var grounded: Boolean = false
        private set
    public var facingRight: Boolean = true
        private set
    public var keysHeld: Int = 0
        private set
    public var doorsOpen: Boolean = false
        private set
    public var bridgeActive: Boolean = false
        private set
    public var starsCollected: Int = 0
        private set
    public var deaths: Int = 0
        private set
    public var completed: Boolean = false
        private set
    public var completionTick: Long = -1
        private set

    private var respawnPoint: Vec2 = Vec2.ZERO
    private var coyoteTicks: Int = 0
    private var jumpBufferTicks: Int = 0
    private var jumpCutApplied: Boolean = false
    private val collectedStars: MutableSet<Int> = mutableSetOf()
    private val collectedKeys: MutableSet<Int> = mutableSetOf()
    private var switchLatched: Boolean = false

    /** Deterministic particle bursts (positions only; visual flavour). */
    public val particles: MutableList<Vec2> = mutableListOf()
    private val particleVelocities: MutableList<Vec2> = mutableListOf()

    public val starsTotal: Int get() = starPositions.size
    public val width: Int get() = definition.width
    public val height: Int get() = definition.height

    init {
        tiles = Array(definition.height) { Array(definition.width) { TileKind.EMPTY } }
        for ((rowIndex, row) in definition.rows.withIndex()) {
            val tileY = definition.height - 1 - rowIndex
            for ((column, char) in row.withIndex()) {
                val center = Vec2(column + 0.5f, tileY + 0.5f)
                when (char) {
                    '#' -> tiles[tileY][column] = TileKind.SOLID
                    'D' -> tiles[tileY][column] = TileKind.DOOR
                    '=' -> tiles[tileY][column] = TileKind.BRIDGE
                    '^' -> tiles[tileY][column] = TileKind.SPIKES
                    'P' -> playerStart = center
                    'G' -> goalPosition = center
                    'K' -> keyPositions += center
                    '*' -> starPositions += center
                    'S' -> switchPositions += center
                    'C' -> checkpointPositions += center
                    'B' -> crates += Crate(center)
                    '.' -> Unit
                    else -> throw IllegalArgumentException(
                        "unknown tile '$char' in level ${definition.name}",
                    )
                }
            }
        }
        require(goalPosition != Vec2.ZERO) { "level ${definition.name} has no goal" }
        playerPosition = playerStart
        respawnPoint = playerStart
    }

    public fun tileAt(
        tileX: Int,
        tileY: Int,
    ): TileKind {
        if (tileX !in 0 until width || tileY !in 0 until height) {
            return if (tileY < 0) TileKind.EMPTY else TileKind.SOLID
        }
        return tiles[tileY][tileX]
    }

    public fun isSolidTile(
        tileX: Int,
        tileY: Int,
    ): Boolean =
        when (tileAt(tileX, tileY)) {
            TileKind.SOLID -> true
            TileKind.DOOR -> !doorsOpen
            TileKind.BRIDGE -> bridgeActive
            TileKind.EMPTY, TileKind.SPIKES -> false
        }

    public fun goal(): Vec2 = goalPosition

    public fun uncollectedKeys(): List<Vec2> = keyPositions.filterIndexed { index, _ -> index !in collectedKeys }

    public fun uncollectedStars(): List<Vec2> = starPositions.filterIndexed { index, _ -> index !in collectedStars }

    /** Advances one fixed tick. Returns true on the completion tick. */
    public fun step(input: PuzzleInput): Boolean {
        if (completed) return false
        tick++
        platform?.update(tick)
        updatePlayer(input)
        updateCrates()
        updateParticles()
        checkInteractions()
        if (!completed &&
            abs(playerPosition.x - goalPosition.x) < 0.7f &&
            abs(playerPosition.y - goalPosition.y) < 0.9f
        ) {
            completed = true
            completionTick = tick
            burst(goalPosition, 24)
            return true
        }
        if (playerPosition.y < -3f) die()
        return false
    }

    private fun updatePlayer(input: PuzzleInput) {
        val moveX = input.moveX.coerceIn(-1f, 1f)
        if (moveX > 0.1f) facingRight = true
        if (moveX < -0.1f) facingRight = false
        if (grounded) {
            coyoteTicks = COYOTE_TICKS
        } else if (coyoteTicks > 0) {
            coyoteTicks--
        }
        if (input.jumpPressed) {
            jumpBufferTicks = JUMP_BUFFER_TICKS
        } else if (jumpBufferTicks > 0) {
            jumpBufferTicks--
        }

        var velocityX = playerVelocity.x
        val acceleration = if (grounded) GROUND_ACCELERATION else AIR_ACCELERATION
        val targetVx = moveX * MOVE_SPEED
        velocityX = approach(velocityX, targetVx, acceleration * DT)

        var velocityY = playerVelocity.y
        if (jumpBufferTicks > 0 && (grounded || coyoteTicks > 0)) {
            velocityY = JUMP_VELOCITY
            grounded = false
            coyoteTicks = 0
            jumpBufferTicks = 0
            jumpCutApplied = false
        }
        if (!input.jumpHeld && velocityY > 0f && !jumpCutApplied) {
            velocityY *= JUMP_CUT_FACTOR
            jumpCutApplied = true
        }
        velocityY = max(velocityY - GRAVITY * DT, -MAX_FALL_SPEED)
        playerVelocity = Vec2(velocityX, velocityY)

        // Carry by moving platform before integrating.
        val currentPlatform = platform
        if (currentPlatform != null && grounded && standingOnPlatform()) {
            playerPosition += currentPlatform.delta
        }
        moveAxis(horizontal = true)
        moveAxis(horizontal = false)
    }

    private fun standingOnPlatform(): Boolean {
        val currentPlatform = platform ?: return false
        val feetY = playerPosition.y - PLAYER_HALF_HEIGHT
        return abs(feetY - (currentPlatform.position.y + PLATFORM_HALF_HEIGHT)) < 0.25f &&
            abs(playerPosition.x - currentPlatform.position.x) <=
            currentPlatform.halfWidth + PLAYER_HALF_WIDTH
    }

    /** Axis-separated AABB movement against tiles, crates and the platform. */
    private fun moveAxis(horizontal: Boolean) {
        val delta =
            if (horizontal) playerVelocity.x * DT else playerVelocity.y * DT
        if (delta == 0f) {
            if (!horizontal) updateGrounded()
            return
        }
        var position =
            if (horizontal) {
                Vec2(playerPosition.x + delta, playerPosition.y)
            } else {
                Vec2(playerPosition.x, playerPosition.y + delta)
            }
        var collided = false
        val tileResult = collideWithTiles(position, horizontal, delta)
        position = tileResult.first
        collided = collided || tileResult.second
        val crateResult = collideWithCrates(position, horizontal, delta)
        position = crateResult.first
        collided = collided || crateResult.second
        val platformResult = collideWithPlatform(position, horizontal, delta)
        position = platformResult.first
        collided = collided || platformResult.second
        playerPosition = position
        if (collided) {
            playerVelocity =
                if (horizontal) {
                    Vec2(0f, playerVelocity.y)
                } else {
                    Vec2(playerVelocity.x, 0f)
                }
            if (!horizontal && delta < 0f) grounded = true
            if (!horizontal && delta > 0f) grounded = false
        } else if (!horizontal) {
            updateGrounded()
        }
    }

    private fun collideWithTiles(
        start: Vec2,
        horizontal: Boolean,
        delta: Float,
    ): Pair<Vec2, Boolean> {
        var position = start
        var collided = false
        val minTileX = floor(position.x - PLAYER_HALF_WIDTH).toInt()
        val maxTileX = floor(position.x + PLAYER_HALF_WIDTH - EPSILON).toInt()
        val minTileY = floor(position.y - PLAYER_HALF_HEIGHT).toInt()
        val maxTileY = floor(position.y + PLAYER_HALF_HEIGHT - EPSILON).toInt()
        for (tileY in minTileY..maxTileY) {
            for (tileX in minTileX..maxTileX) {
                if (!isSolidTile(tileX, tileY)) continue
                collided = true
                position =
                    if (horizontal) {
                        val clampedX =
                            if (delta > 0f) {
                                tileX - PLAYER_HALF_WIDTH - EPSILON
                            } else {
                                tileX + 1f + PLAYER_HALF_WIDTH + EPSILON
                            }
                        Vec2(clampedX, position.y)
                    } else {
                        val clampedY =
                            if (delta > 0f) {
                                tileY - PLAYER_HALF_HEIGHT - EPSILON
                            } else {
                                tileY + 1f + PLAYER_HALF_HEIGHT + EPSILON
                            }
                        Vec2(position.x, clampedY)
                    }
            }
        }
        return position to collided
    }

    /** Crates: push horizontally, stand on top. */
    private fun collideWithCrates(
        start: Vec2,
        horizontal: Boolean,
        delta: Float,
    ): Pair<Vec2, Boolean> {
        var position = start
        var collided = false
        for (crate in crates) {
            if (!overlapsCrate(position, crate)) continue
            if (horizontal) {
                val pushDirection = if (delta > 0f) 1f else -1f
                val overlap =
                    (PLAYER_HALF_WIDTH + crate.halfSize) -
                        abs(position.x - crate.position.x)
                if (overlap <= 0f || !tryPushCrate(crate, pushDirection * overlap)) {
                    val clampedX =
                        crate.position.x -
                            pushDirection * (PLAYER_HALF_WIDTH + crate.halfSize + EPSILON)
                    position = Vec2(clampedX, position.y)
                    collided = true
                }
            } else if (delta < 0f && playerPosition.y >= crate.position.y) {
                position =
                    Vec2(
                        position.x,
                        crate.position.y + crate.halfSize + PLAYER_HALF_HEIGHT + EPSILON,
                    )
                collided = true
            } else if (delta > 0f) {
                position =
                    Vec2(
                        position.x,
                        crate.position.y - crate.halfSize - PLAYER_HALF_HEIGHT - EPSILON,
                    )
                collided = true
            }
        }
        return position to collided
    }

    /** Moving platform top surface. */
    private fun collideWithPlatform(
        position: Vec2,
        horizontal: Boolean,
        delta: Float,
    ): Pair<Vec2, Boolean> {
        val currentPlatform = platform ?: return position to false
        if (horizontal || delta > 0f) return position to false
        val platformTop = currentPlatform.position.y + PLATFORM_HALF_HEIGHT
        val feetY = position.y - PLAYER_HALF_HEIGHT
        val previousFeetY = playerPosition.y - PLAYER_HALF_HEIGHT
        val overPlatform =
            abs(position.x - currentPlatform.position.x) <=
                currentPlatform.halfWidth + PLAYER_HALF_WIDTH
        if (overPlatform && previousFeetY >= platformTop - 0.3f && feetY <= platformTop) {
            return Vec2(position.x, platformTop + PLAYER_HALF_HEIGHT + EPSILON) to true
        }
        return position to false
    }

    private fun updateGrounded() {
        val feetTileY = floor(playerPosition.y - PLAYER_HALF_HEIGHT - 0.05f).toInt()
        val leftTileX = floor(playerPosition.x - PLAYER_HALF_WIDTH + 0.05f).toInt()
        val rightTileX = floor(playerPosition.x + PLAYER_HALF_WIDTH - 0.05f).toInt()
        grounded =
            isSolidTile(leftTileX, feetTileY) ||
            isSolidTile(rightTileX, feetTileY) ||
            crates.any { crate ->
                abs(
                    (playerPosition.y - PLAYER_HALF_HEIGHT) -
                        (crate.position.y + crate.halfSize),
                ) < 0.1f &&
                    abs(playerPosition.x - crate.position.x) <
                    PLAYER_HALF_WIDTH + crate.halfSize
            } ||
            standingOnPlatform()
        if (grounded && playerVelocity.y < 0f) {
            playerVelocity = Vec2(playerVelocity.x, 0f)
        }
    }

    private fun overlapsCrate(
        position: Vec2,
        crate: Crate,
    ): Boolean =
        abs(position.x - crate.position.x) < PLAYER_HALF_WIDTH + crate.halfSize &&
            abs(position.y - crate.position.y) < PLAYER_HALF_HEIGHT + crate.halfSize

    private fun tryPushCrate(
        crate: Crate,
        amount: Float,
    ): Boolean {
        val newX = crate.position.x + amount
        val leadingTileX =
            floor(newX + if (amount > 0f) crate.halfSize else -crate.halfSize).toInt()
        val tileY = floor(crate.position.y).toInt()
        if (isSolidTile(leadingTileX, tileY)) return false
        if (crates.any { other ->
                other !== crate &&
                    abs(other.position.x - newX) < crate.halfSize * 2f &&
                    abs(other.position.y - crate.position.y) < crate.halfSize * 2f
            }
        ) {
            return false
        }
        crate.position = Vec2(newX, crate.position.y)
        return true
    }

    private fun updateCrates() {
        for (crate in crates) {
            val belowTileY = floor(crate.position.y - crate.halfSize - 0.05f).toInt()
            val tileX = floor(crate.position.x).toInt()
            val supported =
                isSolidTile(tileX, belowTileY) ||
                    crates.any { other ->
                        other !== crate &&
                            abs(
                                (crate.position.y - crate.halfSize) -
                                    (other.position.y + other.halfSize),
                            ) < 0.1f &&
                            abs(crate.position.x - other.position.x) < crate.halfSize * 2f
                    }
            if (!supported) {
                crate.velocity = Vec2(0f, max(crate.velocity.y - GRAVITY * DT, -MAX_FALL_SPEED))
                var newY = crate.position.y + crate.velocity.y * DT
                val floorTileY = floor(newY - crate.halfSize).toInt()
                if (isSolidTile(tileX, floorTileY)) {
                    newY = floorTileY + 1f + crate.halfSize + EPSILON
                    crate.velocity = Vec2.ZERO
                }
                crate.position = Vec2(crate.position.x, newY)
            } else {
                crate.velocity = Vec2.ZERO
            }
        }
    }

    private fun checkInteractions() {
        for ((index, key) in keyPositions.withIndex()) {
            if (index !in collectedKeys && playerPosition.distanceTo(key) < 0.8f) {
                collectedKeys += index
                keysHeld++
                burst(key, 10)
                if (!doorsOpen) {
                    doorsOpen = true
                    burst(key, 16)
                }
            }
        }
        for ((index, star) in starPositions.withIndex()) {
            if (index !in collectedStars && playerPosition.distanceTo(star) < 0.8f) {
                collectedStars += index
                starsCollected++
                burst(star, 12)
            }
        }
        if (!switchLatched) {
            for (switch in switchPositions) {
                if (abs(playerPosition.x - switch.x) < 0.7f &&
                    abs(playerPosition.y - switch.y) < 1.0f
                ) {
                    switchLatched = true
                    bridgeActive = true
                    burst(switch, 14)
                }
            }
        }
        for (checkpoint in checkpointPositions) {
            if (playerPosition.distanceTo(checkpoint) < 0.9f &&
                respawnPoint != checkpoint
            ) {
                respawnPoint = checkpoint
                burst(checkpoint, 10)
            }
        }
        // Spikes: any spike tile overlapping the player's lower half.
        val feetTileY = floor(playerPosition.y - PLAYER_HALF_HEIGHT + 0.15f).toInt()
        val centerTileX = floor(playerPosition.x).toInt()
        if (tileAt(centerTileX, feetTileY) == TileKind.SPIKES ||
            tileAt(centerTileX, floor(playerPosition.y).toInt()) == TileKind.SPIKES
        ) {
            die()
        }
    }

    private fun die() {
        deaths++
        burst(playerPosition, 18)
        playerPosition = respawnPoint
        playerVelocity = Vec2.ZERO
        grounded = false
    }

    private fun burst(
        origin: Vec2,
        count: Int,
    ) {
        repeat(count) {
            particles += origin
            particleVelocities +=
                Vec2(
                    rng.nextFloatInRange(-2.5f, 2.5f),
                    rng.nextFloatInRange(1f, 4.5f),
                )
        }
        while (particles.size > 240) {
            particles.removeAt(0)
            particleVelocities.removeAt(0)
        }
    }

    private fun updateParticles() {
        for (index in particles.indices) {
            val velocity = particleVelocities[index]
            particleVelocities[index] = Vec2(velocity.x, velocity.y - 9f * DT)
            particles[index] += particleVelocities[index] * DT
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
            else -> value
        }

    /**
     * Autopilot: heads for the key (when doors are shut), then the switch
     * (when a bridge is needed), then the goal; jumps walls, gaps and
     * crates; detours for nearby stars. Pure function of state + a stuck
     * detector, so runs are reproducible.
     */
    private var autopilotStuckTicks: Int = 0
    private var autopilotLastX: Float = 0f

    public fun autopilotInput(): PuzzleInput {
        val target = currentTarget()
        val dx = target.x - playerPosition.x
        val moveX =
            when {
                dx > 0.25f -> 1f
                dx < -0.25f -> -1f
                else -> 0f
            }
        var jump = false
        if (grounded && moveX != 0f) {
            val aheadTileX = floor(playerPosition.x + moveX * 0.75f).toInt()
            val feetTileY = floor(playerPosition.y - PLAYER_HALF_HEIGHT + 0.1f).toInt()
            val wallAhead =
                isSolidTile(aheadTileX, feetTileY) ||
                    isSolidTile(aheadTileX, feetTileY + 1)
            val gapAhead =
                !isSolidTile(aheadTileX, feetTileY - 1) &&
                    !isSolidTile(aheadTileX, feetTileY - 2)
            val crateAhead =
                crates.any { crate ->
                    abs(crate.position.y - playerPosition.y) < 1f &&
                        (crate.position.x - playerPosition.x) * moveX in 0.5f..2.4f
                }
            val targetAbove = target.y > playerPosition.y + 1.2f && abs(dx) < 2.5f
            val spikeAhead =
                tileAt(aheadTileX, feetTileY) == TileKind.SPIKES ||
                    tileAt(aheadTileX, feetTileY - 1) == TileKind.SPIKES
            jump = wallAhead || gapAhead || crateAhead || targetAbove || spikeAhead
        }
        // Stuck detector: trying to move but not progressing -> jump.
        if (moveX != 0f && abs(playerPosition.x - autopilotLastX) < 0.005f && grounded) {
            autopilotStuckTicks++
            if (autopilotStuckTicks > 14) {
                jump = true
                autopilotStuckTicks = 0
            }
        } else {
            autopilotStuckTicks = 0
        }
        autopilotLastX = playerPosition.x
        return PuzzleInput(moveX = moveX, jumpPressed = jump, jumpHeld = true)
    }

    private fun currentTarget(): Vec2 {
        if (!doorsOpen) {
            uncollectedKeys().firstOrNull()?.let { return it }
        }
        if (!bridgeActive && switchPositions.isNotEmpty()) {
            // Only detour to the switch while it is still ahead/nearby.
            val switch = switchPositions.first()
            if (playerPosition.x < goalPosition.x && switch.x > playerPosition.x - 6f) {
                return switch
            }
        }
        // Nearby star detour when it is roughly on the way.
        val star =
            uncollectedStars()
                .filter { star ->
                    abs(star.x - playerPosition.x) < 5f &&
                        abs(star.y - playerPosition.y) < 2.6f &&
                        star.x >= playerPosition.x - 1f
                }.minByOrNull { it.distanceTo(playerPosition) }
        if (star != null && star.x > playerPosition.x) return star
        return goalPosition
    }

    public fun stateHash(): String {
        var hash = -3750763034362895579L

        fun mix(value: Long) {
            hash = hash xor value
            hash *= 1099511628211L
        }

        fun mixFloat(value: Float) = mix((value * 1000f).toInt().toLong())
        mix(tick)
        mixFloat(playerPosition.x)
        mixFloat(playerPosition.y)
        mix(deaths.toLong())
        mix(starsCollected.toLong())
        mix(keysHeld.toLong())
        mix(if (doorsOpen) 1 else 0)
        mix(if (bridgeActive) 1 else 0)
        for (crate in crates) {
            mixFloat(crate.position.x)
            mixFloat(crate.position.y)
        }
        return hash.toULong().toString(16).padStart(16, '0')
    }

    public companion object {
        public const val DT: Float = 1f / 60f
        public const val MOVE_SPEED: Float = 6f
        public const val JUMP_VELOCITY: Float = 12.5f
        public const val GRAVITY: Float = 30f
        private const val MAX_FALL_SPEED: Float = 18f
        private const val GROUND_ACCELERATION: Float = 60f
        private const val AIR_ACCELERATION: Float = 36f
        private const val COYOTE_TICKS: Int = 6
        private const val JUMP_BUFFER_TICKS: Int = 6
        private const val JUMP_CUT_FACTOR: Float = 0.45f
        private const val PLAYER_HALF_WIDTH: Float = 0.35f
        private const val PLAYER_HALF_HEIGHT: Float = 0.45f
        private const val PLATFORM_HALF_HEIGHT: Float = 0.15f
        private const val EPSILON: Float = 0.001f
    }
}

/** Plays every level with the autopilot and records progression + save. */
public fun runPuzzle(
    seed: Long = 42L,
    maxTicksPerLevel: Int = 60 * 90,
): PuzzleReport {
    val progress = PuzzleProgress(PuzzleLevels.LEVELS.size)
    val results = mutableListOf<LevelResult>()
    var hashAccumulator = seed
    for ((index, definition) in PuzzleLevels.LEVELS.withIndex()) {
        val level = PuzzleLevel(definition, seed = seed + index)
        var ticks = 0
        while (!level.completed && ticks < maxTicksPerLevel) {
            level.step(level.autopilotInput())
            ticks++
        }
        val result =
            LevelResult(
                levelIndex = index,
                levelName = definition.name,
                completed = level.completed,
                ticks = ticks,
                deaths = level.deaths,
                starsCollected = level.starsCollected,
                starsTotal = level.starsTotal,
                beatPar = level.completed && ticks <= definition.parTicks,
            )
        results += result
        progress.recordResult(result)
        hashAccumulator =
            hashAccumulator * 1099511628211L xor
            level.stateHash().toULong(16).toLong()
        if (!result.completed) break
    }
    return PuzzleReport(
        seed = seed,
        levels = results,
        totalTicks = results.sumOf { it.ticks },
        totalDeaths = results.sumOf { it.deaths },
        totalStars = results.sumOf { it.starsCollected },
        allCompleted =
            results.size == PuzzleLevels.LEVELS.size &&
                results.all { it.completed },
        stateHash = hashAccumulator.toULong().toString(16).padStart(16, '0'),
        saveText = progress.serialize(),
    )
}
