package dev.ma3d.sample.emberfall

import dev.ma3d.ecs.Component
import dev.ma3d.gameplay.InputCodec
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3

/**
 * Emberfall: the third complete Ma3d sample game, and the integration
 * forcing function for the engine. Where Arena is a twin-stick survival
 * loop and Puzzle is a grid platformer, Emberfall is a small action RPG —
 * a generated dungeon, a quest chain from an NPC, inventory and equipment,
 * leveled enemies with perception/pathfinding AI, a boss, and a win state —
 * running headless and deterministic at a fixed 60 Hz tick.
 *
 * Every engine system is load-bearing, not decorative:
 * - ECS ([dev.ma3d.ecs.World]) holds actor components; queries drive AI.
 * - Physics ([dev.ma3d.physics.PhysicsWorld]) owns movement and collision:
 *   actors are sphere bodies, dungeon walls are static boxes.
 * - Animation state machines per actor, scheduled by distance LOD under a
 *   per-frame evaluation budget.
 * - Audio is a model: an event director with cooldowns/voice budget and
 *   adaptive music intensity, rendered to a checksum.
 * - Net is simulated-local replication: delta snapshots under a byte
 *   budget through a latency loopback into a client replica.
 * - Rotlang scripts tune enemies, XP, loot and boss phases, hot-reloadable
 *   mid-run with preserved globals; the stdlib game library does the math.
 * - Save/load is versioned with migrations; replay records inputs and a
 *   per-tick state-hash chain.
 * - A profiler with per-system budgets (deterministic cost model) enforces
 *   entity/draw-call/time caps every frame.
 */

public data class EmberfallConfig(
    public val mapWidthCells: Int = 44,
    public val mapHeightCells: Int = 32,
    public val cellSize: Float = 2f,
    public val heroMaxHealth: Float = 140f,
    public val heroSpeed: Float = 6.2f,
    public val heroRadius: Float = 0.45f,
    public val maxEnemiesAlive: Int = 28,
    public val replicationEveryTicks: Int = 3,
    public val replicationByteBudget: Int = 320,
    public val replicationLatencyTicks: Long = 2L,
    public val maxAnimUpdatesPerFrame: Int = 18,
    public val maxAudioVoices: Int = 24,
    public val drawCallBudget: Long = 96L,
) {
    init {
        require(mapWidthCells >= 20 && mapHeightCells >= 16) { "dungeon too small" }
        require(cellSize > 0f) { "cellSize must be > 0" }
        require(heroMaxHealth > 0f && heroSpeed > 0f && heroRadius > 0f) {
            "hero stats must be positive"
        }
        require(maxEnemiesAlive > 0) { "maxEnemiesAlive must be positive" }
        require(replicationEveryTicks > 0) { "replicationEveryTicks must be positive" }
        require(replicationByteBudget > 0) { "replicationByteBudget must be positive" }
        require(maxAnimUpdatesPerFrame > 0) { "maxAnimUpdatesPerFrame must be positive" }
        require(maxAudioVoices > 0) { "maxAudioVoices must be positive" }
    }

    public val tickSeconds: Float get() = 1f / 60f
}

/** One tick of player intent. Move/aim are XZ-plane vectors (y is world z). */
public data class EmberfallInput(
    public val move: Vec2 = Vec2.ZERO,
    public val aim: Vec2 = Vec2(1f, 0f),
    public val attack: Boolean = false,
    public val castBolt: Boolean = false,
    public val dash: Boolean = false,
    public val interact: Boolean = false,
    public val usePotion: Boolean = false,
) {
    public companion object {
        public val IDLE: EmberfallInput = EmberfallInput()
    }
}

/**
 * Replay codec: floats quantize to milli-units so the recorded form is
 * exact. Autopilot inputs are generated from these same quantized values
 * when recording, so replay reproduces the run bit-for-bit.
 */
public object EmberfallInputCodec : InputCodec<EmberfallInput> {
    public override fun encode(input: EmberfallInput): LongArray {
        var buttons = 0L
        if (input.attack) buttons = buttons or 1L
        if (input.castBolt) buttons = buttons or 2L
        if (input.dash) buttons = buttons or 4L
        if (input.interact) buttons = buttons or 8L
        if (input.usePotion) buttons = buttons or 16L
        return longArrayOf(
            kotlin.math.round(input.move.x * 1000f).toLong(),
            kotlin.math.round(input.move.y * 1000f).toLong(),
            kotlin.math.round(input.aim.x * 1000f).toLong(),
            kotlin.math.round(input.aim.y * 1000f).toLong(),
            buttons,
        )
    }

    public override fun decode(words: LongArray): EmberfallInput {
        require(words.size == 5) { "emberfall input needs 5 words, got ${words.size}" }
        val buttons = words[4]
        return EmberfallInput(
            move = Vec2(words[0] / 1000f, words[1] / 1000f),
            aim = Vec2(words[2] / 1000f, words[3] / 1000f),
            attack = buttons and 1L != 0L,
            castBolt = buttons and 2L != 0L,
            dash = buttons and 4L != 0L,
            interact = buttons and 8L != 0L,
            usePotion = buttons and 16L != 0L,
        )
    }

    /** Snaps an input to codec precision (what a replay would reproduce). */
    public fun quantized(input: EmberfallInput): EmberfallInput = decode(encode(input))
}

public enum class ActorKind {
    HERO,
    NPC_ELDER,
    HUSK,
    WISP,
    STALKER,
    BRUTE,
    BOSS,
    ;

    public val isEnemy: Boolean
        get() = this == HUSK || this == WISP || this == STALKER || this == BRUTE || this == BOSS

    /** Script tuning kind index (stable across save versions). */
    public val scriptIndex: Int get() = ordinal
}

public enum class AiState {
    IDLE,
    PATROL,
    CHASE,
    ATTACK,
    STRAFE,
    FLEE,
    STUNNED,
    DEAD,
}

public enum class EmberfallPhase {
    EXPLORING,
    BOSS_FIGHT,
    VICTORY,
    DEFEAT,
}

public enum class PickupKind {
    EMBER_SHARD,
    POTION,
    GOLD,
    SWORD,
    ARMOR,
    HEART,
}

// --- ECS components -------------------------------------------------------

public data class CActor(
    public val kind: ActorKind,
    public val level: Int,
) : Component

public data class CTransform(
    public var position: Vec3,
    public var yawRadians: Float,
) : Component

public data class CHealth(
    public var current: Float,
    public val max: Float,
) : Component {
    public val alive: Boolean get() = current > 0f
    public val fraction: Float get() = (current / max).coerceIn(0f, 1f)
}

public data class CAi(
    public var state: AiState = AiState.PATROL,
    public var targetEntityIndex: Int = -1,
    public var stateTicks: Int = 0,
    public var repathCooldownTicks: Int = 0,
    public var attackCooldownTicks: Int = 0,
    public var strafeSign: Float = 1f,
    public var homePosition: Vec3 = Vec3.ZERO,
    public var patrolTarget: Vec3 = Vec3.ZERO,
    public var alerted: Boolean = false,
) : Component

public data class CCombat(
    public var attackCooldownTicks: Int = 0,
    public var dashCooldownTicks: Int = 0,
    public var dashTicks: Int = 0,
    public var invulnerableTicks: Int = 0,
    public var stunTicks: Int = 0,
    public var comboCount: Int = 0,
    public var comboWindowTicks: Int = 0,
    public var mana: Float = 50f,
    public val maxMana: Float = 50f,
) : Component

/** Running totals for the report; all deterministic functions of the run. */
public data class EmberfallStats(
    public var kills: Int = 0,
    public var bossKills: Int = 0,
    public var heroDeaths: Int = 0,
    public var damageDealt: Float = 0f,
    public var damageTaken: Float = 0f,
    public var swings: Int = 0,
    public var swingsHit: Int = 0,
    public var boltsCast: Int = 0,
    public var dashes: Int = 0,
    public var potionsUsed: Int = 0,
    public var pickupsCollected: Int = 0,
    public var shardsCollected: Int = 0,
    public var goldCollected: Int = 0,
    public var questsCompleted: Int = 0,
    public var enemiesSpawned: Int = 0,
    public var projectilesFired: Int = 0,
    public var pathsComputed: Int = 0,
    public var pathNodesExpanded: Long = 0L,
    public var audioEventsPlayed: Long = 0L,
    public var audioEventsRejected: Long = 0L,
    public var snapshotsSent: Long = 0L,
    public var replicationBytes: Long = 0L,
    public var replicationDeferred: Long = 0L,
    public var animPoseEvaluations: Long = 0L,
    public var budgetViolations: Long = 0L,
    public var drawCallsSimulated: Long = 0L,
    public var scriptCalls: Long = 0L,
    public var scriptReloads: Int = 0,
)

/** Final (or snapshot) report of a run; the sample main prints this. */
public data class EmberfallReport(
    public val seed: Long,
    public val ticksRun: Long,
    public val phase: EmberfallPhase,
    public val night: Int,
    public val heroLevel: Int,
    public val heroHealth: Float,
    public val heroMaxHealth: Float,
    public val heroPosition: Vec3,
    public val gold: Int,
    public val enemiesAlive: Int,
    public val questsTurnedIn: Int,
    public val activeQuestId: String?,
    public val stateHash: Long,
    public val stats: EmberfallStats,
    public val profilerReport: String,
    public val budgetReport: String,
    public val replicationReport: String,
    public val replicaDivergence: String,
    public val audioReport: String,
    public val animReport: String,
    public val renderReport: String,
    public val journal: List<String>,
) {
    public val stateHashHex: String
        get() = stateHash.toULong().toString(16).padStart(16, '0')

    public fun summaryLine(): String =
        "emberfall seed=$seed ticks=$ticksRun phase=$phase night=$night " +
            "level=$heroLevel hp=${heroHealth.toInt()}/${heroMaxHealth.toInt()} " +
            "gold=$gold enemies=$enemiesAlive quests=$questsTurnedIn " +
            "kills=${stats.kills} hash=$stateHashHex"
}
