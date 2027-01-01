package dev.ma3d.sample.puzzle

import dev.ma3d.math.Vec2
import kotlin.math.floor

/*
 * Level validation, input recording, replay verification and ghosts for
 * the 2D flagship.
 *
 * Three tools share one idea — the simulation is deterministic:
 * - [PuzzleLevelValidator] statically checks a level definition
 *   (reachability flood fill with jump-aware edges) so broken levels fail
 *   in tests, not in front of players.
 * - [PuzzleReplay] records per-tick inputs plus the final state hash;
 *   re-simulating must reproduce the hash exactly (bug reports, CI).
 * - [GhostRun] stores the best run's per-tick positions so the shell can
 *   render a translucent rival; recording a faster completion replaces it.
 */

/** Severity of a validation finding. */
public enum class ValidationSeverity { ERROR, WARNING }

/** One validator finding, with the tile it blames when known. */
public data class ValidationIssue(
    public val severity: ValidationSeverity,
    public val message: String,
    public val tileX: Int = -1,
    public val tileY: Int = -1,
)

/** Validation outcome for one level. */
public data class ValidationReport(
    public val levelName: String,
    public val issues: List<ValidationIssue>,
) {
    public val isValid: Boolean
        get() = issues.none { it.severity == ValidationSeverity.ERROR }

    public fun summary(): String =
        if (issues.isEmpty()) {
            "$levelName: ok"
        } else {
            issues.joinToString("; ") { "${it.severity} ${it.message}" }
        }
}

/**
 * Static level checker. Reachability uses a flood fill over standable
 * tiles with edges for walking, falling and jumping (up to
 * [MAX_JUMP_HEIGHT] tiles up and [MAX_JUMP_DISTANCE] tiles across),
 * evaluated in two passes: before key/switch (doors shut, bridge down)
 * and after (doors open, bridge up). That catches the classic soft-locks:
 * key behind its own door, switch across its own bridge, goal sealed.
 */
public object PuzzleLevelValidator {
    public const val MAX_JUMP_HEIGHT: Int = 2
    public const val MAX_JUMP_DISTANCE: Int = 5

    public fun validate(definition: LevelDef): ValidationReport {
        val issues = mutableListOf<ValidationIssue>()
        val grid = Grid(definition)
        checkStructure(definition, grid, issues)
        if (grid.playerStart == null || grid.goal == null) {
            return ValidationReport(definition.name, issues)
        }
        val beforeUnlock = reachable(grid, doorsOpen = false, bridgeActive = false)
        val afterUnlock = reachable(grid, doorsOpen = true, bridgeActive = true)
        checkUnlockOrder(grid, beforeUnlock, issues)
        checkGoal(grid, afterUnlock, issues)
        checkStars(grid, afterUnlock, issues)
        checkSpawnSafety(grid, issues)
        return ValidationReport(definition.name, issues)
    }

    public fun validateCampaign(): List<ValidationReport> = PuzzleCampaign.LEVELS.map { validate(it.definition) }

    private fun checkStructure(
        definition: LevelDef,
        grid: Grid,
        issues: MutableList<ValidationIssue>,
    ) {
        val widths = definition.rows.map { it.length }.toSet()
        if (widths.size > 1) {
            issues +=
                ValidationIssue(
                    ValidationSeverity.WARNING,
                    "rows have uneven widths $widths",
                )
        }
        if (grid.playerStarts.size != 1) {
            issues +=
                ValidationIssue(
                    ValidationSeverity.ERROR,
                    "expected exactly one player start, found ${grid.playerStarts.size}",
                )
        }
        if (grid.goals.size != 1) {
            issues +=
                ValidationIssue(
                    ValidationSeverity.ERROR,
                    "expected exactly one goal, found ${grid.goals.size}",
                )
        }
        if (grid.doors.isNotEmpty() && grid.keys.isEmpty()) {
            issues +=
                ValidationIssue(
                    ValidationSeverity.ERROR,
                    "door present but no key in level",
                )
        }
        if (grid.bridges.isNotEmpty() && grid.switches.isEmpty()) {
            issues +=
                ValidationIssue(
                    ValidationSeverity.ERROR,
                    "bridge present but no switch in level",
                )
        }
        if (grid.stars.isEmpty()) {
            issues +=
                ValidationIssue(
                    ValidationSeverity.WARNING,
                    "level has no stars",
                )
        }
    }

    private fun checkUnlockOrder(
        grid: Grid,
        beforeUnlock: Set<Pair<Int, Int>>,
        issues: MutableList<ValidationIssue>,
    ) {
        if (grid.doors.isNotEmpty() &&
            grid.keys.none { it in beforeUnlock }
        ) {
            val key = grid.keys.firstOrNull()
            issues +=
                ValidationIssue(
                    ValidationSeverity.ERROR,
                    "no key reachable before the door (soft-lock)",
                    key?.first ?: -1,
                    key?.second ?: -1,
                )
        }
        if (grid.bridges.isNotEmpty() &&
            grid.switches.none { it in beforeUnlock }
        ) {
            val switch = grid.switches.firstOrNull()
            issues +=
                ValidationIssue(
                    ValidationSeverity.ERROR,
                    "no switch reachable before the bridge (soft-lock)",
                    switch?.first ?: -1,
                    switch?.second ?: -1,
                )
        }
    }

    private fun checkGoal(
        grid: Grid,
        afterUnlock: Set<Pair<Int, Int>>,
        issues: MutableList<ValidationIssue>,
    ) {
        val goal = grid.goal ?: return
        // The goal triggers within ~1 tile, so a reachable neighbor counts.
        val nearGoal =
            (-1..1).any { dx ->
                (-1..1).any { dy -> (goal.first + dx to goal.second + dy) in afterUnlock }
            }
        if (!nearGoal) {
            issues +=
                ValidationIssue(
                    ValidationSeverity.ERROR,
                    "goal is not reachable",
                    goal.first,
                    goal.second,
                )
        }
    }

    private fun checkStars(
        grid: Grid,
        afterUnlock: Set<Pair<Int, Int>>,
        issues: MutableList<ValidationIssue>,
    ) {
        for (star in grid.stars) {
            val nearStar =
                (-2..2).any { dx ->
                    (-2..2).any { dy ->
                        (star.first + dx to star.second + dy) in afterUnlock
                    }
                }
            if (!nearStar) {
                issues +=
                    ValidationIssue(
                        ValidationSeverity.WARNING,
                        "star may be unreachable",
                        star.first,
                        star.second,
                    )
            }
        }
    }

    private fun checkSpawnSafety(
        grid: Grid,
        issues: MutableList<ValidationIssue>,
    ) {
        val start = grid.playerStart ?: return
        val below = grid.tileAt(start.first, start.second - 1)
        if (below == '^') {
            issues +=
                ValidationIssue(
                    ValidationSeverity.ERROR,
                    "player spawns above spikes",
                    start.first,
                    start.second,
                )
        }
    }

    /**
     * Flood fill of tiles the player center can occupy. A tile is
     * passable when it is not solid in the given unlock state; edges add
     * jump arcs from standable tiles (solid below).
     */
    private fun reachable(
        grid: Grid,
        doorsOpen: Boolean,
        bridgeActive: Boolean,
    ): Set<Pair<Int, Int>> {
        val start = grid.playerStart ?: return emptySet()
        val visited = mutableSetOf<Pair<Int, Int>>()
        val queue = ArrayDeque<Pair<Int, Int>>()
        queue.addLast(start)
        visited += start
        while (queue.isNotEmpty()) {
            val (x, y) = queue.removeFirst()
            val neighbors = mutableListOf<Pair<Int, Int>>()
            // Walk / fall / step.
            neighbors += (x - 1 to y)
            neighbors += (x + 1 to y)
            neighbors += (x to y - 1)
            neighbors += (x - 1 to y - 1)
            neighbors += (x + 1 to y - 1)
            // Jump arcs from standable ground. The arc must be clear:
            // intermediate tiles along the parabola cannot be solid, so
            // the fill cannot jump *through* a tall door or wall.
            if (grid.isSolid(x, y - 1, doorsOpen, bridgeActive)) {
                for (dy in 0..MAX_JUMP_HEIGHT) {
                    for (dx in -MAX_JUMP_DISTANCE..MAX_JUMP_DISTANCE) {
                        if (dx == 0 && dy == 0) continue
                        if (arcClear(grid, x, y, dx, dy, doorsOpen, bridgeActive)) {
                            neighbors += (x + dx to y + dy)
                        }
                    }
                }
            }
            for (next in neighbors) {
                if (next in visited) continue
                if (!grid.inBounds(next.first, next.second)) continue
                if (grid.isSolid(next.first, next.second, doorsOpen, bridgeActive)) {
                    continue
                }
                visited += next
                queue.addLast(next)
            }
        }
        return visited
    }

    /** True when a jump arc from (x, y) by (dx, dy) clears solid tiles. */
    private fun arcClear(
        grid: Grid,
        x: Int,
        y: Int,
        dx: Int,
        dy: Int,
        doorsOpen: Boolean,
        bridgeActive: Boolean,
    ): Boolean {
        val steps = maxOf(kotlin.math.abs(dx), dy, 1)
        for (step in 1 until steps) {
            val fraction = step.toFloat() / steps
            val arcX = x + kotlin.math.round(dx * fraction).toInt()
            // Parabola peaking above the straight line, like a real jump.
            val arcY =
                y +
                    kotlin.math
                        .round(
                            dy * fraction + MAX_JUMP_HEIGHT * fraction * (1f - fraction),
                        ).toInt()
            if (grid.isSolid(arcX, arcY, doorsOpen, bridgeActive)) return false
            if (grid.isSolid(arcX, arcY + 1, doorsOpen, bridgeActive)) return false
        }
        return true
    }

    /** Parsed ASCII grid with entity positions, y-up tile coordinates. */
    private class Grid(
        definition: LevelDef,
    ) {
        val width: Int = definition.width
        val height: Int = definition.height
        private val cells: Array<CharArray> =
            Array(height) { CharArray(width) { '.' } }
        val playerStarts: MutableList<Pair<Int, Int>> = mutableListOf()
        val goals: MutableList<Pair<Int, Int>> = mutableListOf()
        val keys: MutableList<Pair<Int, Int>> = mutableListOf()
        val stars: MutableList<Pair<Int, Int>> = mutableListOf()
        val switches: MutableList<Pair<Int, Int>> = mutableListOf()
        val doors: MutableList<Pair<Int, Int>> = mutableListOf()
        val bridges: MutableList<Pair<Int, Int>> = mutableListOf()

        val playerStart: Pair<Int, Int>? get() = playerStarts.firstOrNull()
        val goal: Pair<Int, Int>? get() = goals.firstOrNull()

        init {
            for ((rowIndex, row) in definition.rows.withIndex()) {
                val tileY = height - 1 - rowIndex
                for ((column, char) in row.withIndex()) {
                    cells[tileY][column] = char
                    when (char) {
                        'P' -> playerStarts += column to tileY
                        'G' -> goals += column to tileY
                        'K' -> keys += column to tileY
                        '*' -> stars += column to tileY
                        'S' -> switches += column to tileY
                        'D' -> doors += column to tileY
                        '=' -> bridges += column to tileY
                    }
                }
            }
        }

        fun inBounds(
            x: Int,
            y: Int,
        ): Boolean = x in 0 until width && y in 0 until height

        fun tileAt(
            x: Int,
            y: Int,
        ): Char = if (inBounds(x, y)) cells[y][x] else '#'

        fun isSolid(
            x: Int,
            y: Int,
            doorsOpen: Boolean,
            bridgeActive: Boolean,
        ): Boolean =
            when (tileAt(x, y)) {
                '#' -> true
                'D' -> !doorsOpen
                '=' -> bridgeActive
                else -> false
            }
    }
}

/** Input codec: moveX quantized to milli-units plus jump bits, one Long. */
public object PuzzleInputCodec {
    public fun encode(input: PuzzleInput): Long {
        val move = (input.moveX * 1000f).toInt().toLong()
        var bits = (move + 1000L) shl 2
        if (input.jumpPressed) bits = bits or 1L
        if (input.jumpHeld) bits = bits or 2L
        return bits
    }

    public fun decode(bits: Long): PuzzleInput {
        val move = ((bits shr 2) - 1000L) / 1000f
        return PuzzleInput(
            moveX = move,
            jumpPressed = bits and 1L != 0L,
            jumpHeld = bits and 2L != 0L,
        )
    }
}

/**
 * A recorded level attempt: seed + per-tick inputs + expected final hash.
 * Re-simulation must reproduce the hash; that is the replay contract.
 */
public data class PuzzleReplay(
    public val levelName: String,
    public val seed: Long,
    public val inputs: List<PuzzleInput>,
    public val finalHash: String,
    public val completed: Boolean,
) {
    public fun serialize(): String {
        val out = StringBuilder()
        out
            .append("puzzle-replay v1 level=")
            .append(levelName.replace(' ', '_'))
            .append(" seed=")
            .append(seed)
            .append(" ticks=")
            .append(inputs.size)
            .append(" completed=")
            .append(completed)
            .append(" hash=")
            .append(finalHash)
            .append('\n')
        // Run-length encode identical consecutive inputs: autopilot and
        // human runs both hold directions for long stretches.
        var index = 0
        while (index < inputs.size) {
            val code = PuzzleInputCodec.encode(inputs[index])
            var run = 1
            while (index + run < inputs.size &&
                PuzzleInputCodec.encode(inputs[index + run]) == code
            ) {
                run++
            }
            out
                .append(code)
                .append('x')
                .append(run)
                .append('\n')
            index += run
        }
        return out.toString()
    }

    /** Replays against [definition] and returns the reproduced hash. */
    public fun replayHash(definition: LevelDef): String {
        val level = PuzzleLevel(definition, seed = seed)
        for (input in inputs) {
            level.step(input)
        }
        return level.stateHash()
    }

    public fun verify(definition: LevelDef): Boolean = replayHash(definition) == finalHash

    public companion object {
        public fun parse(text: String): PuzzleReplay {
            val lines = text.trim().lines()
            require(lines.isNotEmpty()) { "empty replay" }
            val header = lines.first()
            require(header.startsWith("puzzle-replay v1")) { "bad replay header" }
            val fields =
                header.split(' ').drop(2).associate { field ->
                    val parts = field.split('=', limit = 2)
                    parts[0] to parts[1]
                }
            val inputs = mutableListOf<PuzzleInput>()
            for (line in lines.drop(1)) {
                if (line.isBlank()) continue
                val parts = line.split('x')
                require(parts.size == 2) { "bad replay run: $line" }
                val input = PuzzleInputCodec.decode(parts[0].toLong())
                repeat(parts[1].toInt()) { inputs += input }
            }
            require(inputs.size == fields.getValue("ticks").toInt()) {
                "replay tick count mismatch"
            }
            return PuzzleReplay(
                levelName = fields.getValue("level").replace('_', ' '),
                seed = fields.getValue("seed").toLong(),
                inputs = inputs,
                finalHash = fields.getValue("hash"),
                completed = fields.getValue("completed").toBoolean(),
            )
        }
    }
}

/** Records inputs (and positions, for the ghost) while a level is played. */
public class PuzzleRecorder(
    public val definition: LevelDef,
    public val seed: Long = 42L,
) {
    public val level: PuzzleLevel = PuzzleLevel(definition, seed = seed)
    private val inputs: MutableList<PuzzleInput> = mutableListOf()
    private val positions: MutableList<Vec2> = mutableListOf()

    public fun step(input: PuzzleInput): Boolean {
        inputs += input
        val completedNow = level.step(input)
        positions += level.playerPosition
        return completedNow
    }

    /** Autopilot-driven recording; returns ticks used. */
    public fun runAutopilot(maxTicks: Int = 60 * 120): Int {
        var ticks = 0
        while (!level.completed && ticks < maxTicks) {
            step(level.autopilotInput())
            ticks++
        }
        return ticks
    }

    public fun toReplay(): PuzzleReplay =
        PuzzleReplay(
            levelName = definition.name,
            seed = seed,
            inputs = inputs.toList(),
            finalHash = level.stateHash(),
            completed = level.completed,
        )

    public fun toGhost(): GhostRun =
        GhostRun(
            levelName = definition.name,
            ticks = positions.size,
            positions = positions.toList(),
            completed = level.completed,
        )
}

/**
 * Best-run ghost: per-tick player positions to render as a rival.
 * Positions quantize to milli-tiles in the text form.
 */
public data class GhostRun(
    public val levelName: String,
    public val ticks: Int,
    public val positions: List<Vec2>,
    public val completed: Boolean,
) {
    /** Ghost position at [tick], clamped to the recording. */
    public fun positionAt(tick: Long): Vec2? {
        if (positions.isEmpty()) return null
        val index = tick.coerceIn(0L, positions.lastIndex.toLong()).toInt()
        return positions[index]
    }

    /** True when this ghost should replace [existing] as the best run. */
    public fun isBetterThan(existing: GhostRun?): Boolean {
        if (!completed) return false
        if (existing == null || !existing.completed) return true
        return ticks < existing.ticks
    }

    public fun serialize(): String {
        val out = StringBuilder()
        out
            .append("puzzle-ghost v1 level=")
            .append(levelName.replace(' ', '_'))
            .append(" ticks=")
            .append(ticks)
            .append(" completed=")
            .append(completed)
            .append('\n')
        for (position in positions) {
            out
                .append((position.x * 1000f).toInt())
                .append(',')
                .append((position.y * 1000f).toInt())
                .append('\n')
        }
        return out.toString()
    }

    public companion object {
        public fun parse(text: String): GhostRun {
            val lines = text.trim().lines()
            require(lines.isNotEmpty()) { "empty ghost" }
            val header = lines.first()
            require(header.startsWith("puzzle-ghost v1")) { "bad ghost header" }
            val fields =
                header.split(' ').drop(2).associate { field ->
                    val parts = field.split('=', limit = 2)
                    parts[0] to parts[1]
                }
            val positions =
                lines.drop(1).filter { it.isNotBlank() }.map { line ->
                    val parts = line.split(',')
                    require(parts.size == 2) { "bad ghost line: $line" }
                    Vec2(parts[0].toInt() / 1000f, parts[1].toInt() / 1000f)
                }
            return GhostRun(
                levelName = fields.getValue("level").replace('_', ' '),
                ticks = fields.getValue("ticks").toInt(),
                positions = positions,
                completed = fields.getValue("completed").toBoolean(),
            )
        }
    }
}

/** Tile coordinate of a world position (validator/renderer helper). */
public fun tileOf(world: Vec2): Pair<Int, Int> = floor(world.x).toInt() to floor(world.y).toInt()
