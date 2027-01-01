package dev.ma3d.sample.puzzle

import dev.ma3d.gameplay.DeterministicRng

/*
 * Seeded procedural levels for the 2D flagship (wave 6).
 *
 * The generator composes a level from proven, autopilot-solvable
 * segments (key/door, switch/bridge, crate, checkpoint, star detours)
 * placed by a seeded RNG, then *proves* the result twice before
 * returning it: the static validator must report no errors and the
 * deterministic autopilot must actually finish it. If a seed fails
 * either proof, the generator walks to the next seed deterministically,
 * so `generate(seed)` is a pure function that always returns a level
 * that ships. This is the same solvability bar the hand-built campaign
 * levels meet.
 */

/** One generated level plus the proof that it is solvable. */
public data class GeneratedLevel(
    public val definition: LevelDef,
    public val requestedSeed: Long,
    public val usedSeed: Long,
    public val attempts: Int,
    public val autopilotTicks: Int,
    public val autopilotDeaths: Int,
    public val starsCollected: Int,
    public val validation: ValidationReport,
) {
    public val name: String get() = definition.name
}

public object PuzzleGenerator {
    /** Segment kinds the composer can place, in teaching order. */
    public enum class Segment {
        KEY_DOOR,
        SWITCH_BRIDGE,
        CRATE,
        CHECKPOINT,
        STAR_DETOUR,
    }

    /**
     * Generates a level for [seed] at [difficulty] 1..5 (more segments,
     * tighter par). Always returns a validated, autopilot-completed
     * level; [GeneratedLevel.attempts] reports how many seeds were
     * rejected on the way.
     */
    public fun generate(
        seed: Long,
        difficulty: Int = 2,
    ): GeneratedLevel {
        require(difficulty in 1..5) { "difficulty must be in 1..5" }
        var attempt = 0
        while (true) {
            val candidateSeed = seed + attempt * 7919L
            val definition = compose(candidateSeed, difficulty)
            val validation = PuzzleLevelValidator.validate(definition)
            if (validation.isValid) {
                val proof = proveWithAutopilot(definition, candidateSeed)
                if (proof != null) {
                    return GeneratedLevel(
                        definition = definition,
                        requestedSeed = seed,
                        usedSeed = candidateSeed,
                        attempts = attempt + 1,
                        autopilotTicks = proof.first,
                        autopilotDeaths = proof.second,
                        starsCollected = proof.third,
                        validation = validation,
                    )
                }
            }
            attempt++
            check(attempt < 64) { "no solvable level found near seed $seed" }
        }
    }

    /** A deterministic pack of [count] generated levels. */
    public fun generatePack(
        seed: Long,
        count: Int,
        difficulty: Int = 2,
    ): List<GeneratedLevel> {
        require(count > 0) { "count must be positive" }
        return (0 until count).map { index ->
            generate(seed + index * 104729L, difficulty)
        }
    }

    private fun proveWithAutopilot(
        definition: LevelDef,
        seed: Long,
    ): Triple<Int, Int, Int>? {
        val level = PuzzleLevel(definition, seed = seed)
        var ticks = 0
        val maxTicks = 60 * 120
        while (!level.completed && ticks < maxTicks) {
            level.step(level.autopilotInput())
            ticks++
        }
        if (!level.completed) return null
        return Triple(ticks, level.deaths, level.starsCollected)
    }

    /**
     * Composes rows from segment templates. The skeleton is the proven
     * campaign geometry (40 wide, ground rows, 2-wide gaps, door column);
     * the seed chooses which segments appear and where the stars sit, so
     * variety comes from combination rather than from risky geometry.
     */
    private fun compose(
        seed: Long,
        difficulty: Int,
    ): LevelDef {
        val rng = DeterministicRng(seed xor 0x5DEECE66DL)
        val segments = pickSegments(rng, difficulty)
        val rows = blankRows()
        placePlayerAndGoal(rows, segments)
        for (segment in segments) {
            when (segment) {
                Segment.KEY_DOOR -> placeKeyDoor(rows, rng)
                Segment.SWITCH_BRIDGE -> placeSwitchBridge(rows, rng)
                Segment.CRATE -> placeCrate(rows, rng)
                Segment.CHECKPOINT -> placeCheckpoint(rows, rng)
                Segment.STAR_DETOUR -> placeStarDetour(rows, rng)
            }
        }
        placeStars(rows, rng, difficulty)
        val parSeconds = 70 - difficulty * 6
        return LevelDef(
            name = generatedName(rng, difficulty),
            rows = rows.map { String(it) },
            parTicks = 60 * parSeconds,
        )
    }

    private fun pickSegments(
        rng: DeterministicRng,
        difficulty: Int,
    ): List<Segment> {
        val chosen = mutableListOf<Segment>()
        // A door or a bridge is the level's spine; higher difficulties
        // may stack both, which the campaign's Dawn Gate proves solvable.
        val spine = if (rng.nextFloat() < 0.5f) Segment.KEY_DOOR else Segment.SWITCH_BRIDGE
        chosen += spine
        if (difficulty >= 4 && rng.nextFloat() < 0.6f) {
            chosen +=
                if (spine == Segment.KEY_DOOR) {
                    Segment.SWITCH_BRIDGE
                } else {
                    Segment.KEY_DOOR
                }
        }
        if (rng.nextFloat() < 0.7f) chosen += Segment.CRATE
        if (difficulty >= 2 && rng.nextFloat() < 0.8f) chosen += Segment.CHECKPOINT
        if (rng.nextFloat() < 0.8f) chosen += Segment.STAR_DETOUR
        return chosen
    }

    private fun blankRows(): MutableList<CharArray> {
        val rows = MutableList(HEIGHT) { CharArray(WIDTH) { '.' } }
        // Ground with a 2-wide gap the stock jump clears, spikes below
        // the gap on the second ground row (campaign geometry).
        for (x in 0 until WIDTH) {
            rows[GROUND_ROW][x] = '#'
            rows[GROUND_ROW + 1][x] = '#'
        }
        rows[GROUND_ROW][GAP_X] = '.'
        rows[GROUND_ROW][GAP_X + 1] = '.'
        rows[GROUND_ROW + 1][GAP_X] = '^'
        rows[GROUND_ROW + 1][GAP_X + 1] = '^'
        return rows
    }

    private fun placePlayerAndGoal(
        rows: MutableList<CharArray>,
        segments: List<Segment>,
    ) {
        rows[PLAY_ROW][2] = 'P'
        rows[PLAY_ROW][37] = 'G'
        if (Segment.KEY_DOOR in segments) {
            // Door column seals the goal alcove on every row below the
            // star platforms, exactly like the campaign vaults.
            for (y in PLAY_ROW - 2 until HEIGHT) {
                if (rows[y][DOOR_X] == '.' || rows[y][DOOR_X] == '#') {
                    rows[y][DOOR_X] = 'D'
                }
            }
            rows[PLAY_ROW][DOOR_X] = 'D'
        }
    }

    private fun placeKeyDoor(
        rows: MutableList<CharArray>,
        rng: DeterministicRng,
    ) {
        val keyX = 8 + (rng.nextFloat() * 8).toInt()
        rows[PLAY_ROW][keyX] = 'K'
    }

    private fun placeSwitchBridge(
        rows: MutableList<CharArray>,
        rng: DeterministicRng,
    ) {
        // Bridge spans the gap; the switch sits before it. When a door
        // also exists the bridge row keeps the door column intact.
        val switchX = 5 + (rng.nextFloat() * 5).toInt()
        if (rows[PLAY_ROW][switchX] == '.') rows[PLAY_ROW][switchX] = 'S'
        for (x in GAP_X - 6..GAP_X + 7) {
            if (x in 0 until WIDTH && rows[GROUND_ROW][x] != 'D') {
                rows[GROUND_ROW][x] = '='
            }
        }
    }

    private fun placeCrate(
        rows: MutableList<CharArray>,
        rng: DeterministicRng,
    ) {
        val crateX = 12 + (rng.nextFloat() * 10).toInt()
        if (rows[PLAY_ROW][crateX] == '.') rows[PLAY_ROW][crateX] = 'B'
    }

    private fun placeCheckpoint(
        rows: MutableList<CharArray>,
        rng: DeterministicRng,
    ) {
        val checkpointX = 20 + (rng.nextFloat() * 8).toInt()
        if (rows[PLAY_ROW][checkpointX] == '.') {
            rows[PLAY_ROW][checkpointX] = 'C'
        }
    }

    private fun placeStarDetour(
        rows: MutableList<CharArray>,
        rng: DeterministicRng,
    ) {
        val platformX = 9 + (rng.nextFloat() * 18).toInt()
        for (x in platformX..platformX + 2) {
            rows[PLAY_ROW - 3][x] = '#'
        }
        rows[PLAY_ROW - 4][platformX + 1] = '*'
    }

    private fun placeStars(
        rows: MutableList<CharArray>,
        rng: DeterministicRng,
        difficulty: Int,
    ) {
        val starCount = 2 + difficulty
        repeat(starCount) {
            val platformX = 6 + (rng.nextFloat() * 26).toInt()
            val platformY = PLAY_ROW - 3 - (rng.nextFloat() * 2).toInt() * 2
            if (platformY - 1 >= 0 && rows[platformY - 1][platformX + 1] == '.') {
                for (x in platformX..platformX + 2) {
                    if (x in 0 until WIDTH) rows[platformY][x] = '#'
                }
                rows[platformY - 1][platformX + 1] = '*'
            }
        }
    }

    private fun generatedName(
        rng: DeterministicRng,
        difficulty: Int,
    ): String {
        val first =
            listOf(
                "Ember",
                "Frost",
                "Star",
                "Cavern",
                "Meadow",
                "Sky",
                "Ash",
                "Dawn",
            )[(rng.nextFloat() * 8).toInt().coerceIn(0, 7)]
        val second =
            listOf(
                "Steps",
                "Vault",
                "Bridge",
                "Shelf",
                "Gate",
                "Perch",
                "Fall",
                "Crossing",
            )[(rng.nextFloat() * 8).toInt().coerceIn(0, 7)]
        return "$first $second ${"I".repeat(difficulty)}"
    }

    private const val WIDTH: Int = 40
    private const val HEIGHT: Int = 9
    private const val PLAY_ROW: Int = 5
    private const val GROUND_ROW: Int = 6
    private const val GAP_X: Int = 17
    private const val DOOR_X: Int = 34
}
