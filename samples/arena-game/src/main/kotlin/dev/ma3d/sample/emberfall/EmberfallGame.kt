package dev.ma3d.sample.emberfall

import dev.ma3d.animation.AnimCondition
import dev.ma3d.animation.AnimLayer
import dev.ma3d.animation.AnimLodScheduler
import dev.ma3d.animation.AnimState
import dev.ma3d.animation.AnimTransition
import dev.ma3d.animation.AnimationClip
import dev.ma3d.animation.Animator
import dev.ma3d.animation.Pose
import dev.ma3d.animation.PoseEvaluator
import dev.ma3d.audio.AudioBusKind
import dev.ma3d.audio.AudioEventDef
import dev.ma3d.audio.AudioEventDirector
import dev.ma3d.audio.AudioPlayResult
import dev.ma3d.bench.BudgetEnforcer
import dev.ma3d.bench.BudgetPolicy
import dev.ma3d.bench.FrameSnapshot
import dev.ma3d.bench.ManualClock
import dev.ma3d.bench.Profiler
import dev.ma3d.bench.SystemBudget
import dev.ma3d.ecs.Entity
import dev.ma3d.ecs.World
import dev.ma3d.gameplay.DeterministicRng
import dev.ma3d.gameplay.DifficultyDirector
import dev.ma3d.gameplay.DirectorPhase
import dev.ma3d.gameplay.EquipSlot
import dev.ma3d.gameplay.GridCell
import dev.ma3d.gameplay.Inventory
import dev.ma3d.gameplay.ItemDatabase
import dev.ma3d.gameplay.ItemDef
import dev.ma3d.gameplay.ItemRarity
import dev.ma3d.gameplay.LootEntry
import dev.ma3d.gameplay.LootTable
import dev.ma3d.gameplay.Pathfinding
import dev.ma3d.gameplay.QuestDef
import dev.ma3d.gameplay.QuestLog
import dev.ma3d.gameplay.QuestObjective
import dev.ma3d.gameplay.QuestReward
import dev.ma3d.gameplay.QuestState
import dev.ma3d.gameplay.StateHasher
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import dev.ma3d.net.ClientReplica
import dev.ma3d.net.EntitySnapshot
import dev.ma3d.net.LoopbackTransport
import dev.ma3d.net.ReplicationCandidate
import dev.ma3d.net.ReplicationScheduler
import dev.ma3d.net.WorldSnapshot
import dev.ma3d.physics.PhysicsWorld
import dev.ma3d.physics.Plane
import dev.ma3d.physics.ProjectileSweep
import dev.ma3d.physics.RigidBody
import dev.ma3d.physics.SweepTarget
import dev.ma3d.rotlang.stdlib.RotGame
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Internal actor record joining ECS components, physics body and animator. */
@Suppress("LongParameterList") // join record of ECS+physics+anim components
internal class Actor(
    val seq: Int,
    val entity: Entity,
    val kind: ActorKind,
    val body: RigidBody,
    val transform: CTransform,
    val health: CHealth,
    val ai: CAi,
    val combat: CCombat,
    var level: Int,
    var damage: Float,
    var speed: Float,
    var armor: Float,
) {
    var path: List<Vec3> = emptyList()
    var pathIndex: Int = 0
    var hitFlashTicks: Int = 0
    var lastDamageTick: Long = -10_000L
    var damageDealtToHero: Float = 0f
    val position: Vec3 get() = body.position
    val alive: Boolean get() = health.alive
}

internal class Projectile(
    val seq: Int,
    var position: Vec3,
    var velocity: Vec3,
    val damage: Float,
    val fromHero: Boolean,
    var lifeTicks: Int,
    val radius: Float = 0.22f,
)

internal class Pickup(
    val seq: Int,
    val kind: PickupKind,
    var position: Vec3,
    var amount: Int,
    var lifeTicks: Int = 60 * 90,
)

/**
 * The Emberfall simulation. One [step] is one fixed 60 Hz tick; the same
 * seed and input sequence always produce the same [stateHash], including
 * budget enforcement, because the profiler runs on a deterministic cost
 * model ([ManualClock] charges) rather than wall time.
 */
@Suppress("TooManyFunctions") // complete game orchestration in one deterministic class
public class EmberfallGame(
    public val seed: Long = 42L,
    public val config: EmberfallConfig = EmberfallConfig(),
    scriptSource: String = EMBERFALL_TUNING_SCRIPT,
) {
    public val map: EmberfallMap = EmberfallMap.generate(seed, config)
    public val scripts: EmberfallScripts = EmberfallScripts(scriptSource, seed)

    internal val rng: DeterministicRng = DeterministicRng(seed xor 0x5EED_1234L)
    internal val ecs: World = World()
    internal val physics: PhysicsWorld =
        PhysicsWorld(gravity = Vec3(0f, -22f, 0f), fixedTimeStep = config.tickSeconds)

    internal val actors: MutableList<Actor> = mutableListOf()
    internal val projectiles: MutableList<Projectile> = mutableListOf()
    internal val pickups: MutableList<Pickup> = mutableListOf()
    internal var nextSeq: Int = 0

    public var tick: Long = 0L
        internal set

    public var phase: EmberfallPhase = EmberfallPhase.EXPLORING
        internal set

    public var night: Int = 1
        internal set

    internal var spawnQueue: Int = 0
    internal var spawnTimerTicks: Int = 0
    internal var bossSpawned: Boolean = false
    internal var bossPhase: Int = 0
    internal var shrineChannelTicks: Int = 0
    internal var shrineCleansed: Boolean = false

    public val stats: EmberfallStats = EmberfallStats()

    // Hero progression.
    public var heroLevel: Int = 1
        internal set

    public var heroXp: Int = 0
        internal set

    public var gold: Int = 0
        internal set

    internal val itemDatabase: ItemDatabase = buildItemDatabase()
    public val inventory: Inventory = Inventory(itemDatabase, slotCapacity = 24)
    public val questLog: QuestLog = QuestLog(questDefinitions())

    // Profiling and budgets (deterministic cost model).
    internal val profilerClock: ManualClock = ManualClock()
    public val profiler: Profiler = Profiler(profilerClock, historyCapacity = 300)
    public val budgets: BudgetEnforcer =
        BudgetEnforcer(
            listOf(
                SystemBudget("input", maxMillisPerFrame = 0.5),
                SystemBudget(
                    "ai",
                    maxMillisPerFrame = 2.5,
                    counterLimits = mapOf("paths" to 6L),
                    gaugeLimits = mapOf(SystemBudget.GAUGE_ENTITIES to config.maxEnemiesAlive.toLong()),
                ),
                SystemBudget(
                    "physics",
                    maxMillisPerFrame = 3.0,
                    gaugeLimits = mapOf("bodies" to (config.maxEnemiesAlive + 16).toLong()),
                ),
                SystemBudget("combat", maxMillisPerFrame = 1.5),
                SystemBudget(
                    "animation",
                    maxMillisPerFrame = 2.0,
                    counterLimits = mapOf("evaluations" to config.maxAnimUpdatesPerFrame.toLong()),
                ),
                SystemBudget(
                    "audio",
                    maxMillisPerFrame = 1.0,
                    gaugeLimits = mapOf("voices" to config.maxAudioVoices.toLong()),
                ),
                SystemBudget(
                    "net",
                    maxMillisPerFrame = 1.0,
                    counterLimits = mapOf("bytes" to config.replicationByteBudget.toLong()),
                ),
                SystemBudget(
                    "render",
                    maxMillisPerFrame = 6.0,
                    counterLimits = mapOf(SystemBudget.COUNTER_DRAW_CALLS to config.drawCallBudget),
                ),
                SystemBudget("script", maxMillisPerFrame = 1.0),
            ),
            policy = BudgetPolicy.DEGRADE,
            recoveryFrames = 45,
        )

    internal val animScheduler: AnimLodScheduler =
        AnimLodScheduler(maxUpdatesPerFrame = config.maxAnimUpdatesPerFrame)
    internal val audio: AudioEventDirector =
        AudioEventDirector(maxVoices = config.maxAudioVoices, seed = seed)
    internal val replication: ReplicationScheduler =
        ReplicationScheduler(byteBudgetPerSnapshot = config.replicationByteBudget)
    internal val transport: LoopbackTransport<ByteArray> =
        LoopbackTransport(latencyTicks = config.replicationLatencyTicks)
    public val replica: ClientReplica = ClientReplica()

    public val director: DifficultyDirector =
        DifficultyDirector(baseDifficulty = 1f, peakIntensity = 70f, relaxSeconds = 14f)

    internal var lastFrame: FrameSnapshot? = null
    internal var audioChecksum: Long = 0L
    internal var poseChecksum: Long = 0L
    internal var renderViewDistance: Float = 42f
    internal var lastRenderList: RenderList? = null
    private var scriptCallsAtFrameStart: Long = 0L

    internal lateinit var hero: Actor
    internal lateinit var elder: Actor

    public val isFinished: Boolean
        get() = phase == EmberfallPhase.VICTORY || phase == EmberfallPhase.DEFEAT

    public val heroPosition: Vec3 get() = hero.position
    public val heroHealth: Float get() = hero.health.current
    public val heroMaxHealth: Float get() = hero.health.max
    public val enemiesAlive: Int get() = actors.count { it.kind.isEnemy && it.alive }

    init {
        physics.addStaticPlane(Plane.ground(0f), friction = 0.9f)
        for (wall in map.wallBoxes) {
            physics.addStaticBox(wall, friction = 0.2f)
        }
        defineAudioBank()
        hero =
            spawnActor(
                kind = ActorKind.HERO,
                position = map.heroSpawn,
                level = 1,
                healthOverride = config.heroMaxHealth,
            )
        elder =
            spawnActor(
                kind = ActorKind.NPC_ELDER,
                position = map.elderPosition,
                level = 1,
                healthOverride = 999f,
            )
        inventory.add("potion", 2)
        inventory.add("ember-sword", 1)
        inventory.equip("ember-sword")
        // Shard pickups scattered through the dungeon (quest 1).
        for (position in map.shardPositions.take(14)) {
            addPickup(PickupKind.EMBER_SHARD, position + Vec3(0f, 0.5f, 0f), 1)
        }
        for (position in map.treasurePositions) {
            addPickup(PickupKind.GOLD, position + Vec3(0f, 0.5f, 0f), 60)
            addPickup(PickupKind.POTION, position + Vec3(1f, 0.5f, 0f), 1)
        }
        // Ambient dungeon population, patrolling their rooms.
        val ambientKinds =
            listOf(
                ActorKind.HUSK,
                ActorKind.WISP,
                ActorKind.HUSK,
                ActorKind.STALKER,
                ActorKind.HUSK,
                ActorKind.WISP,
                ActorKind.BRUTE,
                ActorKind.HUSK,
            )
        for ((index, spawnPoint) in map.enemySpawnPoints.withIndex()) {
            if (index >= ambientKinds.size) break
            spawnEnemy(ambientKinds[index], spawnPoint, level = 1 + index / 3)
        }
        spawnQueue = scripts.nightBudget(night)
    }

    private fun buildItemDatabase(): ItemDatabase {
        val database = ItemDatabase()
        database.register(ItemDef("ember-shard", "Ember Shard", maxStack = 99, weight = 0.05f, value = 8))
        database.register(ItemDef("potion", "Ember Potion", maxStack = 20, weight = 0.2f, value = 25))
        database.register(
            ItemDef(
                "ember-sword",
                "Ember Sword",
                maxStack = 1,
                weight = 2f,
                value = 80,
                rarity = ItemRarity.UNCOMMON,
                equipSlot = EquipSlot.MAIN_HAND,
            ),
        )
        database.register(
            ItemDef(
                "dawnblade",
                "Dawnblade",
                maxStack = 1,
                weight = 2.2f,
                value = 320,
                rarity = ItemRarity.EPIC,
                equipSlot = EquipSlot.MAIN_HAND,
            ),
        )
        database.register(
            ItemDef(
                "ashen-mail",
                "Ashen Mail",
                maxStack = 1,
                weight = 6f,
                value = 260,
                rarity = ItemRarity.RARE,
                equipSlot = EquipSlot.CHEST,
            ),
        )
        return database
    }

    internal fun questDefinitions(): List<QuestDef> =
        listOf(
            QuestDef(
                id = "ember-shards",
                title = "Embers for the Elder",
                description = "Collect 5 ember shards from the dungeon.",
                objectives =
                    listOf(
                        QuestObjective("shards", "Collect ember shards", "shard", requiredCount = 5),
                    ),
                reward = QuestReward(experience = 0, currency = 0),
            ),
            QuestDef(
                id = "cull-the-dark",
                title = "Cull the Dark",
                description = "Slay 8 dungeon creatures.",
                objectives =
                    listOf(
                        QuestObjective("slay", "Slay creatures", "slay", requiredCount = 8),
                    ),
                prerequisiteQuestIds = listOf("ember-shards"),
            ),
            QuestDef(
                id = "cleanse-shrine",
                title = "Cleanse the Shrine",
                description = "Channel at the shrine to break the seal.",
                objectives =
                    listOf(
                        QuestObjective("shrine", "Cleanse the shrine", "shrine", requiredCount = 1),
                    ),
                prerequisiteQuestIds = listOf("cull-the-dark"),
            ),
            QuestDef(
                id = "slay-the-emberlord",
                title = "Slay the Emberlord",
                description = "Defeat the Emberlord and return to the Elder.",
                objectives =
                    listOf(
                        QuestObjective("boss", "Slay the Emberlord", "boss", requiredCount = 1),
                    ),
                prerequisiteQuestIds = listOf("cleanse-shrine"),
            ),
        )

    internal val questIds: List<String> =
        listOf("ember-shards", "cull-the-dark", "cleanse-shrine", "slay-the-emberlord")

    private fun defineAudioBank() {
        audio.defineAll(
            listOf(
                AudioEventDef("swing", priority = 40, maxInstances = 3, cooldownTicks = 4, durationTicks = 8, toneHz = 320.0),
                AudioEventDef(
                    "hit",
                    priority = 60,
                    maxInstances = 4,
                    cooldownTicks = 3,
                    durationTicks = 10,
                    minPitch = 0.9f,
                    maxPitch = 1.15f,
                    toneHz = 190.0,
                ),
                AudioEventDef("hurt", priority = 75, maxInstances = 2, cooldownTicks = 8, durationTicks = 14, toneHz = 140.0),
                AudioEventDef("bolt", priority = 55, maxInstances = 4, cooldownTicks = 5, durationTicks = 16, toneHz = 620.0),
                AudioEventDef(
                    "pickup",
                    bus = AudioBusKind.UI,
                    priority = 50,
                    maxInstances = 3,
                    cooldownTicks = 4,
                    durationTicks = 10,
                    toneHz = 880.0,
                ),
                AudioEventDef("quest", bus = AudioBusKind.UI, priority = 85, maxInstances = 1, durationTicks = 40, toneHz = 523.0),
                AudioEventDef("roar", priority = 98, maxInstances = 1, durationTicks = 100, maxDistance = 200f, toneHz = 72.0),
                AudioEventDef("death", priority = 65, maxInstances = 4, cooldownTicks = 4, durationTicks = 24, toneHz = 110.0),
                AudioEventDef("dash", priority = 45, maxInstances = 2, cooldownTicks = 10, durationTicks = 10, toneHz = 440.0),
                AudioEventDef("shrine", bus = AudioBusKind.AMBIENCE, priority = 70, maxInstances = 1, durationTicks = 60, toneHz = 392.0),
                AudioEventDef("levelup", bus = AudioBusKind.UI, priority = 90, maxInstances = 1, durationTicks = 50, toneHz = 784.0),
            ),
        )
    }

    // --- spawning ---------------------------------------------------------

    internal fun spawnActor(
        kind: ActorKind,
        position: Vec3,
        level: Int,
        healthOverride: Float? = null,
    ): Actor {
        val radius =
            when (kind) {
                ActorKind.BOSS -> 1.05f
                ActorKind.BRUTE -> 0.75f
                else -> config.heroRadius
            }
        val snapped = map.snapToWalkable(position)
        val body =
            physics.addSphere(
                position = Vec3(snapped.x, radius, snapped.z),
                radius = radius,
                mass = if (kind == ActorKind.NPC_ELDER) Float.POSITIVE_INFINITY else 1f,
                restitution = 0f,
                friction = 0.4f,
                // The Elder is a quest NPC: visible and grounded, but a
                // ghost for dynamic bodies so he never blocks a doorway.
                collisionLayer = if (kind == ActorKind.NPC_ELDER) 2 else 1,
                collisionMask = if (kind == ActorKind.NPC_ELDER) 0 else 1,
            )
        val maxHealth =
            healthOverride ?: if (kind.isEnemy) scripts.enemyHealth(kind, level) else 100f
        val entity = ecs.createEntity()
        val transform = CTransform(body.position, yawRadians = 0f)
        val health = CHealth(maxHealth, maxHealth)
        val ai =
            CAi(
                state = if (kind.isEnemy) AiState.PATROL else AiState.IDLE,
                homePosition = body.position,
                patrolTarget = body.position,
                repathCooldownTicks = (nextSeq * 7) % 30,
            )
        val combat = CCombat()
        ecs.set(entity, CActor(kind, level))
        ecs.set(entity, transform)
        ecs.set(entity, health)
        ecs.set(entity, ai)
        ecs.set(entity, combat)
        val actor =
            Actor(
                seq = nextSeq++,
                entity = entity,
                kind = kind,
                body = body,
                transform = transform,
                health = health,
                ai = ai,
                combat = combat,
                level = level,
                damage = if (kind.isEnemy) scripts.enemyDamage(kind, level) else 0f,
                speed = if (kind.isEnemy) scripts.enemySpeed(kind) else config.heroSpeed,
                armor = if (kind.isEnemy) scripts.enemyArmor(kind) else 0f,
            )
        actors.add(actor)
        animScheduler.register(
            actor.seq,
            buildAnimator(kind),
            importance =
                when (kind) {
                    ActorKind.HERO -> 1f
                    ActorKind.BOSS -> 0.95f
                    ActorKind.NPC_ELDER -> 0.6f
                    else -> 0.2f
                },
        )
        return actor
    }

    internal fun spawnEnemy(
        kind: ActorKind,
        position: Vec3,
        level: Int,
    ): Actor {
        val actor = spawnActor(kind, position, level)
        stats.enemiesSpawned++
        return actor
    }

    internal fun addPickup(
        kind: PickupKind,
        position: Vec3,
        amount: Int,
    ): Pickup {
        val pickup = Pickup(nextSeq++, kind, position, amount)
        pickups.add(pickup)
        return pickup
    }

    private fun buildAnimator(kind: ActorKind): Animator {
        val rig = PoseEvaluator.placeholderRig()

        fun pose(
            bob: Float,
            lean: Float,
            armSwing: Float,
        ): Pose =
            Pose(
                rig.bones.mapIndexed { index, bone ->
                    val base = bone.bindPose
                    val offset =
                        when (bone.name) {
                            "root" -> Vec3(0f, bob, lean)
                            "armL" -> Vec3(0f, armSwing, 0f)
                            "armR" -> Vec3(0f, -armSwing, 0f)
                            "legL" -> Vec3(0f, -armSwing * 0.6f, 0f)
                            "legR" -> Vec3(0f, armSwing * 0.6f, 0f)
                            else -> Vec3.ZERO
                        }
                    Transform(base.position + offset, base.rotation, base.scale)
                },
            )

        fun clip(
            name: String,
            duration: Float,
            frames: List<Pose>,
            loop: Boolean = true,
        ): AnimationClip {
            val keyframes =
                frames.mapIndexed { index, framePose ->
                    (duration * index / max(1, frames.size - 1)) to framePose
                }
            return AnimationClip(name, duration, keyframes, loop)
        }
        val scale = if (kind == ActorKind.BOSS) 1.8f else 1f
        val idle = clip("idle", 1.6f, listOf(pose(0f, 0f, 0.02f * scale), pose(0.03f, 0f, -0.02f * scale), pose(0f, 0f, 0.02f * scale)))
        val run = clip("run", 0.55f, listOf(pose(0f, 0.08f, 0.3f * scale), pose(0.07f, 0.1f, -0.3f * scale), pose(0f, 0.08f, 0.3f * scale)))
        val attack =
            clip("attack", 0.38f, listOf(pose(0f, -0.05f, -0.5f * scale), pose(0f, 0.16f, 0.55f * scale), pose(0f, 0f, 0f)), loop = false)
        val hit = clip("hit", 0.3f, listOf(pose(0f, -0.18f, 0.1f), pose(0f, 0f, 0f)), loop = false)
        val death = clip("death", 0.9f, listOf(pose(0f, 0f, 0f), pose(-0.55f, -0.4f, 0.2f)), loop = false)
        val layer =
            AnimLayer(
                name = "base",
                states =
                    listOf(
                        AnimState.ofClip("idle", idle),
                        AnimState.ofClip("run", run),
                        AnimState.ofClip("attack", attack),
                        AnimState.ofClip("hit", hit),
                        AnimState.ofClip("death", death),
                    ),
                transitions =
                    listOf(
                        AnimTransition("idle", "run", listOf(AnimCondition.FloatGreater("speed", 0.4f)), 0.12f),
                        AnimTransition("run", "idle", listOf(AnimCondition.FloatLess("speed", 0.3f)), 0.15f),
                        AnimTransition("attack", "idle", emptyList(), 0.1f, exitTimeNormalized = 0.9f),
                        AnimTransition("hit", "idle", emptyList(), 0.1f, exitTimeNormalized = 0.9f),
                    ),
                initialState = "idle",
            )
        layer.addAnyTransition(
            AnimTransition("idle", "attack", listOf(AnimCondition.Trigger("attack")), 0.05f),
        )
        layer.addAnyTransition(
            AnimTransition("idle", "hit", listOf(AnimCondition.Trigger("hit")), 0.05f),
        )
        layer.addAnyTransition(
            AnimTransition("idle", "death", listOf(AnimCondition.Trigger("death")), 0.2f),
        )
        return Animator(listOf(layer))
    }

    // --- main step --------------------------------------------------------

    /** Advances the simulation one fixed tick under [input]. */
    public fun step(input: EmberfallInput) {
        if (isFinished) return
        scriptCallsAtFrameStart = scripts.callCount
        profiler.beginFrame(tick)
        profiler.measure("input") { applyHeroInput(input) }
        profiler.charge("input", 12_000L)
        val aiStartPaths = stats.pathsComputed
        profiler.measure("ai") { updateAi() }
        profiler.charge(
            "ai",
            40_000L + enemiesAlive * 6_000L + (stats.pathsComputed - aiStartPaths) * 90_000L,
        )
        profiler.count("ai", "paths", (stats.pathsComputed - aiStartPaths).toLong())
        profiler.gauge("ai", SystemBudget.GAUGE_ENTITIES, enemiesAlive.toLong())
        profiler.measure("combat") { updateCombat(input) }
        profiler.charge("combat", 25_000L + projectiles.size * 3_000L + pickups.size * 800L)
        profiler.measure("physics") { stepPhysics() }
        profiler.charge("physics", 30_000L + physics.aliveBodyCount * 9_000L)
        profiler.gauge("physics", "bodies", physics.aliveBodyCount.toLong())
        profiler.measure("animation") { updateAnimation() }
        profiler.measure("audio") { updateAudio() }
        profiler.measure("net") { updateReplication() }
        profiler.measure("render") { updateRenderBudget() }
        val scriptCalls = scripts.callCount - scriptCallsAtFrameStart
        profiler.charge("script", 8_000L + scriptCalls * 14_000L)
        profiler.count("script", "calls", scriptCalls)
        stats.scriptCalls = scripts.callCount
        val frame = profiler.endFrame()
        lastFrame = frame
        val budgetReport = budgets.check(frame)
        stats.budgetViolations += budgetReport.violations.size
        tick++
    }

    /** Runs [ticks] ticks, pulling input from [inputFor] by absolute tick. */
    public fun run(
        ticks: Int,
        inputFor: (Long) -> EmberfallInput,
    ) {
        require(ticks >= 0) { "ticks must be >= 0" }
        repeat(ticks) {
            if (isFinished) return
            step(inputFor(tick))
        }
    }

    // --- hero -------------------------------------------------------------

    private fun applyHeroInput(input: EmberfallInput) {
        val combat = hero.combat
        if (combat.attackCooldownTicks > 0) combat.attackCooldownTicks--
        if (combat.dashCooldownTicks > 0) combat.dashCooldownTicks--
        if (combat.invulnerableTicks > 0) combat.invulnerableTicks--
        if (combat.comboWindowTicks > 0) {
            combat.comboWindowTicks--
            if (combat.comboWindowTicks == 0) combat.comboCount = 0
        }
        combat.mana = min(combat.maxMana, combat.mana + 9f * config.tickSeconds)
        val move = Vec2(input.move.x, input.move.y)
        val moveLength = move.length()
        val direction =
            if (moveLength > 1f) Vec2(move.x / moveLength, move.y / moveLength) else move
        var speed = config.heroSpeed
        if (input.dash && combat.dashCooldownTicks == 0 && moveLength > 0.1f) {
            combat.dashTicks = 11
            combat.dashCooldownTicks = 95
            combat.invulnerableTicks = max(combat.invulnerableTicks, 13)
            stats.dashes++
            playAudio("dash", hero.position)
        }
        if (combat.dashTicks > 0) {
            combat.dashTicks--
            speed *= 2.6f
        }
        val velocity = hero.body.velocity
        hero.body.velocity = Vec3(direction.x * speed, velocity.y, direction.y * speed)
        if (input.aim.length() > 0.1f) {
            hero.transform.yawRadians = atan2(input.aim.y, input.aim.x)
        } else if (moveLength > 0.1f) {
            hero.transform.yawRadians = atan2(direction.y, direction.x)
        }
        if (input.usePotion) usePotion()
        if (input.interact) interact()
    }

    private fun usePotion() {
        if (hero.health.current >= hero.health.max) return
        if (inventory.removeExact("potion", 1)) {
            hero.health.current = min(hero.health.max, hero.health.current + 55f)
            stats.potionsUsed++
            playAudio("pickup", hero.position)
        }
    }

    private fun interact() {
        val elderDistance = hero.position.distanceTo(elder.position)
        if (elderDistance <= 3.2f) {
            // Turn in first, then accept the next available quest.
            for ((index, questId) in questIds.withIndex()) {
                if (questLog.stateOf(questId) == QuestState.COMPLETED) {
                    turnInQuest(index, questId)
                    return
                }
            }
            for (questId in questIds) {
                if (questLog.accept(questId, heroLevel)) {
                    playAudio("quest", elder.position)
                    return
                }
            }
        }
    }

    private fun turnInQuest(
        index: Int,
        questId: String,
    ) {
        val reward = questLog.turnIn(questId) ?: return
        stats.questsCompleted++
        gold += scripts.questRewardGold(index) + reward.currency
        gainXp(scripts.questRewardXp(index) + reward.experience)
        when (questId) {
            "ember-shards" -> inventory.add("potion", 2)
            "cull-the-dark" -> {
                inventory.add("dawnblade", 1)
                inventory.equip("dawnblade")
            }
            "cleanse-shrine" -> {
                inventory.add("ashen-mail", 1)
                inventory.equip("ashen-mail")
            }
            "slay-the-emberlord" -> {
                phase = EmberfallPhase.VICTORY
            }
        }
        playAudio("quest", elder.position)
    }

    internal fun gainXp(amount: Int) {
        if (amount <= 0) return
        heroXp += amount
        while (heroXp >= scripts.heroXpForLevel(heroLevel)) {
            heroXp -= scripts.heroXpForLevel(heroLevel)
            heroLevel++
            hero.health.current = min(hero.health.max, hero.health.current + 35f)
            playAudio("levelup", hero.position)
        }
    }

    internal fun heroArmor(): Float = if (inventory.equippedIn(EquipSlot.CHEST)?.itemId == "ashen-mail") 42f else 8f

    internal fun heroWeaponBonus(): Float =
        when (inventory.equippedIn(EquipSlot.MAIN_HAND)?.itemId) {
            "dawnblade" -> 13f
            "ember-sword" -> 5f
            else -> 0f
        }

    // --- AI ---------------------------------------------------------------

    private fun updateAi() {
        // ECS query drives the AI pass: every actor with AI + health.
        val aiActors = mutableListOf<Actor>()
        ecs.query2<CAi, CHealth> { entity, _, _ ->
            actors.firstOrNull { it.entity == entity }?.let { aiActors.add(it) }
        }
        for (actor in aiActors.sortedBy { it.seq }) {
            if (!actor.kind.isEnemy || !actor.alive) continue
            updateEnemyAi(actor)
        }
    }

    @Suppress("CyclomaticComplexMethod") // AI state machine, branches are the states
    private fun updateEnemyAi(actor: Actor) {
        val ai = actor.ai
        ai.stateTicks++
        if (ai.attackCooldownTicks > 0) ai.attackCooldownTicks--
        if (ai.repathCooldownTicks > 0) ai.repathCooldownTicks--
        if (actor.combat.stunTicks > 0) {
            actor.combat.stunTicks--
            ai.state = AiState.STUNNED
            setActorVelocity(actor, Vec3.ZERO)
            return
        }
        val toHero = hero.position - actor.position
        val heroDistance = sqrt(toHero.x * toHero.x + toHero.z * toHero.z)
        val perceptionRange =
            when (actor.kind) {
                ActorKind.BOSS -> 60f
                ActorKind.WISP -> 26f
                else -> 22f
            }
        val canSeeHero =
            hero.alive &&
                heroDistance <= perceptionRange &&
                (heroDistance < 7f || hasLineOfSight(actor.position, hero.position))
        if (canSeeHero) ai.alerted = true
        if (!hero.alive) ai.alerted = false

        val fleeing =
            actor.kind == ActorKind.WISP && actor.health.fraction < 0.25f && heroDistance < 6f
        when {
            fleeing -> {
                ai.state = AiState.FLEE
                val away = normalizeXZ(actor.position - hero.position)
                setActorVelocity(actor, away * actor.speed * 1.15f)
            }
            ai.alerted && hero.alive -> updateCombatAi(actor, heroDistance, toHero)
            else -> updatePatrolAi(actor)
        }
        // Separation: soft push from neighbours so packs do not stack.
        var separation = Vec3.ZERO
        for (other in actors) {
            if (other === actor || !other.alive || !other.kind.isEnemy) continue
            val delta = actor.position - other.position
            val distanceSquared = delta.x * delta.x + delta.z * delta.z
            if (distanceSquared in 0.0001f..2.9f) {
                separation += normalizeXZ(delta) * (1.7f - sqrt(distanceSquared)) * 1.6f
            }
        }
        if (separation.lengthSquared() > 0.001f) {
            val velocity = actor.body.velocity
            actor.body.velocity =
                Vec3(velocity.x + separation.x, velocity.y, velocity.z + separation.z)
        }
        if (actor.body.velocity.x != 0f || actor.body.velocity.z != 0f) {
            actor.transform.yawRadians =
                atan2(actor.body.velocity.z, actor.body.velocity.x)
        }
    }

    @Suppress("CyclomaticComplexMethod") // combat AI decision table
    private fun updateCombatAi(
        actor: Actor,
        heroDistance: Float,
        toHero: Vec3,
    ) {
        val ai = actor.ai
        val attackRange =
            when (actor.kind) {
                ActorKind.WISP -> 13f
                ActorKind.BOSS -> 3.4f
                ActorKind.BRUTE -> 2.7f
                else -> 2.1f
            }
        val preferredRange =
            when (actor.kind) {
                ActorKind.WISP -> 10f
                else -> attackRange * 0.8f
            }
        when (actor.kind) {
            ActorKind.WISP -> {
                ai.state = if (heroDistance < 7f) AiState.STRAFE else AiState.ATTACK
                val radial = normalizeXZ(toHero)
                val tangent = Vec3(-radial.z, 0f, radial.x) * ai.strafeSign
                val radialSpeed =
                    when {
                        heroDistance > preferredRange + 1.5f -> actor.speed
                        heroDistance < preferredRange - 2f -> -actor.speed * 0.8f
                        else -> 0f
                    }
                setActorVelocity(actor, radial * radialSpeed + tangent * actor.speed * 0.45f)
                if (ai.stateTicks % 140 == 0) ai.strafeSign = -ai.strafeSign
                if (heroDistance <= attackRange &&
                    ai.attackCooldownTicks == 0 &&
                    hasLineOfSight(actor.position, hero.position)
                ) {
                    ai.attackCooldownTicks = 105
                    fireProjectile(actor, hero.position, actor.damage, fromHero = false)
                    triggerAnim(actor, "attack")
                }
            }
            ActorKind.STALKER -> {
                if (heroDistance <= 6.5f && ai.attackCooldownTicks == 0) {
                    // Telegraphed lunge: burst toward the hero, then cooldown.
                    ai.state = AiState.ATTACK
                    ai.attackCooldownTicks = 130
                    val direction = normalizeXZ(toHero)
                    setActorVelocity(actor, direction * actor.speed * 3.1f)
                    triggerAnim(actor, "attack")
                    if (heroDistance <= 2.4f) damageHero(actor.damage, actor)
                } else {
                    ai.state = AiState.CHASE
                    followPathTo(actor, hero.position, actor.speed)
                    if (heroDistance <= attackRange && ai.attackCooldownTicks <= 40) {
                        ai.attackCooldownTicks = max(ai.attackCooldownTicks, 55)
                        damageHero(actor.damage * 0.8f, actor)
                        triggerAnim(actor, "attack")
                    }
                }
            }
            else -> {
                // Husk / Brute / Boss melee.
                val phaseSpeed =
                    if (actor.kind == ActorKind.BOSS) {
                        scripts.bossSpeedMultiplier(max(1, bossPhase))
                    } else {
                        1f
                    }
                if (heroDistance <= attackRange) {
                    ai.state = AiState.ATTACK
                    setActorVelocity(actor, Vec3.ZERO)
                    if (ai.attackCooldownTicks == 0) {
                        ai.attackCooldownTicks =
                            when (actor.kind) {
                                ActorKind.BOSS -> 68
                                ActorKind.BRUTE -> 92
                                else -> 76
                            }
                        damageHero(actor.damage, actor)
                        triggerAnim(actor, "attack")
                        if (actor.kind == ActorKind.BOSS && bossPhase >= 2) {
                            // Phase 2+: radial ember burst around the boss.
                            repeat(6) { index ->
                                val angle = index * (Math.PI * 2.0 / 6.0)
                                val target =
                                    actor.position +
                                        Vec3(
                                            kotlin.math.cos(angle).toFloat() * 9f,
                                            0f,
                                            kotlin.math.sin(angle).toFloat() * 9f,
                                        )
                                fireProjectile(actor, target, actor.damage * 0.55f, fromHero = false)
                            }
                        }
                    }
                } else {
                    ai.state = AiState.CHASE
                    followPathTo(actor, hero.position, actor.speed * phaseSpeed)
                }
            }
        }
    }

    private fun updatePatrolAi(actor: Actor) {
        val ai = actor.ai
        ai.state = AiState.PATROL
        val toTarget = ai.patrolTarget - actor.position
        val distance = sqrt(toTarget.x * toTarget.x + toTarget.z * toTarget.z)
        if (distance < 1.2f || ai.stateTicks > 60 * 14) {
            ai.stateTicks = 0
            val room = map.roomAt(actor.ai.homePosition)
            ai.patrolTarget =
                if (room != null) {
                    map.worldOf(
                        GridCell(
                            rng.nextIntInRange(room.minCell.x, room.maxCell.x),
                            rng.nextIntInRange(room.minCell.y, room.maxCell.y),
                        ),
                    )
                } else {
                    ai.homePosition
                }
        }
        followPathTo(actor, ai.patrolTarget, actor.speed * 0.45f)
    }

    internal fun followPathTo(
        actor: Actor,
        target: Vec3,
        speed: Float,
    ) {
        val ai = actor.ai
        val needsPath =
            actor.path.isEmpty() ||
                actor.pathIndex >= actor.path.size ||
                (ai.repathCooldownTicks == 0 && actor.path.last().distanceTo(target) > 4f)
        if (needsPath) {
            if (ai.repathCooldownTicks > 0 && actor.path.isNotEmpty()) {
                // Budget: repaths are staggered; keep following the old path.
            } else {
                actor.path = findPath(actor.position, target)
                actor.pathIndex = 0
                ai.repathCooldownTicks = 36 + (actor.seq % 17)
            }
        }
        while (actor.pathIndex < actor.path.size &&
            actor.position.distanceTo(actor.path[actor.pathIndex]) < 0.9f
        ) {
            actor.pathIndex++
        }
        val waypoint =
            if (actor.pathIndex < actor.path.size) actor.path[actor.pathIndex] else target
        val direction = normalizeXZ(waypoint - actor.position)
        setActorVelocity(actor, direction * speed)
    }

    internal fun findPath(
        from: Vec3,
        to: Vec3,
    ): List<Vec3> {
        val startCell = map.grid.nearestWalkable(map.cellOf(from), 12) ?: return listOf(to)
        val goalCell = map.grid.nearestWalkable(map.cellOf(to), 12) ?: return listOf(to)
        val result = Pathfinding.aStar(map.grid, startCell, goalCell, maxExpanded = 2600)
        stats.pathsComputed++
        stats.pathNodesExpanded += result.expandedNodes
        if (!result.found) return listOf(to)
        val smoothed = Pathfinding.smoothPath(map.grid, result.cells)
        return smoothed.map { map.worldOf(it) } + to
    }

    internal fun hasLineOfSight(
        from: Vec3,
        to: Vec3,
    ): Boolean {
        val fromCell = map.cellOf(from)
        val toCell = map.cellOf(to)
        if (!map.grid.isWalkable(fromCell) || !map.grid.isWalkable(toCell)) {
            return from.distanceTo(to) < 5f
        }
        return Pathfinding.hasLineOfSight(map.grid, fromCell, toCell)
    }

    internal fun setActorVelocity(
        actor: Actor,
        velocityXZ: Vec3,
    ) {
        val current = actor.body.velocity
        actor.body.velocity = Vec3(velocityXZ.x, current.y, velocityXZ.z)
    }

    internal fun normalizeXZ(vector: Vec3): Vec3 {
        val length = sqrt(vector.x * vector.x + vector.z * vector.z)
        if (length < 0.0001f) return Vec3.ZERO
        return Vec3(vector.x / length, 0f, vector.z / length)
    }

    // --- combat -----------------------------------------------------------

    private fun updateCombat(input: EmberfallInput) {
        heroMelee(input)
        heroBolt(input)
        updateProjectiles()
        updatePickups()
        updateShrineChannel(input)
        updateSpawnDirector()
        updateBossPhase()
        // Cooldowns that live on enemy combat components.
        for (actor in actors) {
            if (actor.hitFlashTicks > 0) actor.hitFlashTicks--
        }
    }

    private fun heroMelee(input: EmberfallInput) {
        if (!input.attack || hero.combat.attackCooldownTicks > 0 || !hero.alive) return
        hero.combat.attackCooldownTicks = 24
        stats.swings++
        playAudio("swing", hero.position)
        triggerAnim(hero, "attack")
        val facing = Vec3(kotlin.math.cos(hero.transform.yawRadians), 0f, kotlin.math.sin(hero.transform.yawRadians))
        var hitAny = false
        for (actor in actors.filter { it.kind.isEnemy && it.alive }.sortedBy { it.seq }) {
            val delta = actor.position - hero.position
            val distance = sqrt(delta.x * delta.x + delta.z * delta.z)
            val reach = 2.6f + actor.body.radius
            if (distance > reach) continue
            val direction = normalizeXZ(delta)
            if (distance > 0.9f && direction.dot(facing) < 0.25f) continue
            hero.combat.comboCount++
            hero.combat.comboWindowTicks = 150
            val raw =
                scripts.meleeDamage(heroLevel, hero.combat.comboCount) + heroWeaponBonus()
            val dealt = damageEnemy(actor, raw, knockbackFrom = hero.position, knockbackForce = 5.5f)
            if (dealt > 0f) hitAny = true
        }
        if (hitAny) stats.swingsHit++
    }

    private fun heroBolt(input: EmberfallInput) {
        if (!input.castBolt || !hero.alive) return
        if (hero.combat.mana < 12f || hero.combat.attackCooldownTicks > 8) return
        hero.combat.mana -= 12f
        hero.combat.attackCooldownTicks = max(hero.combat.attackCooldownTicks, 16)
        stats.boltsCast++
        val aim = Vec3(input.aim.x, 0f, input.aim.y)
        val direction = if (aim.length() > 0.1f) normalizeXZ(aim) else Vec3(1f, 0f, 0f)
        val target = hero.position + direction * 24f
        fireProjectile(hero, target, damage = -1f, fromHero = true)
        playAudio("bolt", hero.position)
        triggerAnim(hero, "attack")
    }

    internal fun fireProjectile(
        from: Actor,
        target: Vec3,
        damage: Float,
        fromHero: Boolean,
    ) {
        val origin = from.position + Vec3(0f, 0.55f, 0f)
        val direction = normalizeXZ(target - from.position)
        val speed = if (fromHero) 21f else 12.5f
        projectiles.add(
            Projectile(
                seq = nextSeq++,
                position = origin,
                velocity = direction * speed,
                damage = damage,
                fromHero = fromHero,
                lifeTicks = 150,
            ),
        )
        stats.projectilesFired++
    }

    @Suppress("NestedBlockDepth") // iterator + sweep + hit resolution
    private fun updateProjectiles() {
        val iterator = projectiles.iterator()
        while (iterator.hasNext()) {
            val projectile = iterator.next()
            val previous = projectile.position
            projectile.position += projectile.velocity * config.tickSeconds
            projectile.lifeTicks--
            var consumed = projectile.lifeTicks <= 0
            if (!consumed) {
                // Swept step: ordered hits, walls occlude targets behind
                // them, fast bolts cannot tunnel through actors or walls.
                val targets =
                    if (projectile.fromHero) {
                        actors
                            .filter { it.kind.isEnemy && it.alive }
                            .map { SweepTarget(it.seq, it.position, it.body.radius) }
                    } else if (hero.alive) {
                        listOf(SweepTarget(hero.seq, hero.position, config.heroRadius))
                    } else {
                        emptyList()
                    }
                val hits =
                    ProjectileSweep.resolveStep(
                        from = previous,
                        to = projectile.position,
                        radius = projectile.radius,
                        targets = targets,
                        walls = map.wallBoxes,
                    )
                val first = hits.firstOrNull()
                if (first != null) {
                    consumed = true
                    if (!first.isWall) {
                        if (projectile.fromHero) {
                            val actor = actors.firstOrNull { it.seq == first.targetId }
                            if (actor != null && actor.alive) {
                                val distance = hero.position.distanceTo(actor.position)
                                val raw =
                                    scripts.boltDamage(heroLevel, distance) +
                                        heroWeaponBonus() * 0.5f
                                damageEnemy(
                                    actor,
                                    raw,
                                    knockbackFrom = previous,
                                    knockbackForce = 3f,
                                )
                            }
                        } else {
                            damageHero(projectile.damage, source = null)
                        }
                    }
                }
            }
            if (consumed) iterator.remove()
        }
    }

    internal fun segmentHitsCircle(
        from: Vec3,
        to: Vec3,
        center: Vec3,
        radius: Float,
    ): Boolean {
        val segment = Vec2(to.x - from.x, to.z - from.z)
        val toCenter = Vec2(center.x - from.x, center.z - from.z)
        val lengthSquared = segment.x * segment.x + segment.y * segment.y
        val t =
            if (lengthSquared < 0.000001f) {
                0f
            } else {
                ((toCenter.x * segment.x + toCenter.y * segment.y) / lengthSquared)
                    .coerceIn(0f, 1f)
            }
        val closest = Vec2(from.x + segment.x * t, from.z + segment.y * t)
        val dx = center.x - closest.x
        val dz = center.z - closest.y
        return dx * dx + dz * dz <= radius * radius
    }

    internal fun damageEnemy(
        actor: Actor,
        rawDamage: Float,
        knockbackFrom: Vec3,
        knockbackForce: Float,
    ): Float {
        if (!actor.alive) return 0f
        val dealt = rawDamage * RotGame.armorMitigation(actor.armor.toDouble(), 60.0).toFloat()
        actor.health.current -= dealt
        actor.hitFlashTicks = 7
        actor.lastDamageTick = tick
        actor.ai.alerted = true
        stats.damageDealt += dealt
        playAudio("hit", actor.position)
        triggerAnim(actor, "hit")
        val knockback = normalizeXZ(actor.position - knockbackFrom) * knockbackForce
        val velocity = actor.body.velocity
        actor.body.velocity = Vec3(velocity.x + knockback.x, velocity.y, velocity.z + knockback.z)
        if (actor.kind != ActorKind.BOSS && dealt > actor.health.max * 0.22f) {
            actor.combat.stunTicks = max(actor.combat.stunTicks, 22)
        }
        if (!actor.alive) killEnemy(actor)
        return dealt
    }

    private fun killEnemy(actor: Actor) {
        actor.ai.state = AiState.DEAD
        stats.kills++
        director.addIntensity(2.2f)
        if (actor.kind == ActorKind.BOSS) stats.bossKills++
        playAudio("death", actor.position)
        triggerAnim(actor, "death")
        gainXp(scripts.xpReward(actor.kind, actor.level))
        gold += scripts.goldReward(actor.kind, actor.level) / 2
        // Loot roll through the gameplay loot table.
        val lootTable =
            LootTable(
                entries =
                    listOf(
                        LootEntry("potion", weight = 3f, minCount = 1, maxCount = 1),
                        LootEntry("ember-shard", weight = 4f, minCount = 1, maxCount = 2),
                        LootEntry("gold", weight = 5f, minCount = 6, maxCount = 18),
                    ),
                rolls = 1,
            )
        if (rng.chance(scripts.lootChance(actor.kind))) {
            for (stack in lootTable.roll(rng)) {
                val kind =
                    when (stack.itemId) {
                        "potion" -> PickupKind.POTION
                        "ember-shard" -> PickupKind.EMBER_SHARD
                        else -> PickupKind.GOLD
                    }
                val offset =
                    Vec3(rng.nextFloatInRange(-0.8f, 0.8f), 0.5f, rng.nextFloatInRange(-0.8f, 0.8f))
                addPickup(kind, actor.position + offset, stack.count)
            }
        }
        if (actor.kind == ActorKind.BOSS) {
            questLog.reportEvent("boss")
            addPickup(PickupKind.HEART, actor.position + Vec3(0f, 0.5f, 0f), 1)
        } else {
            questLog.reportEvent("slay")
        }
        physics.removeBody(actor.body)
        ecs.destroyEntity(actor.entity)
        animScheduler.unregister(actor.seq)
        actors.remove(actor)
    }

    internal fun damageHero(
        rawDamage: Float,
        source: Actor?,
    ) {
        if (!hero.alive || hero.combat.invulnerableTicks > 0) return
        val dealt = rawDamage * RotGame.armorMitigation(heroArmor().toDouble(), 60.0).toFloat()
        hero.health.current -= dealt
        hero.combat.invulnerableTicks = 26
        stats.damageTaken += dealt
        director.addIntensity(dealt * 0.55f)
        if (source != null) source.damageDealtToHero += dealt
        playAudio("hurt", hero.position)
        triggerAnim(hero, "hit")
        if (!hero.alive) {
            hero.health.current = 0f
            stats.heroDeaths++
            phase = EmberfallPhase.DEFEAT
            triggerAnim(hero, "death")
        }
    }

    private fun updatePickups() {
        val iterator = pickups.iterator()
        while (iterator.hasNext()) {
            val pickup = iterator.next()
            pickup.lifeTicks--
            val distance = hero.position.distanceTo(pickup.position)
            val collected = hero.alive && distance <= 1.35f
            if (collected) {
                stats.pickupsCollected++
                when (pickup.kind) {
                    PickupKind.EMBER_SHARD -> {
                        val added = inventory.add("ember-shard", pickup.amount)
                        stats.shardsCollected += added
                        repeat(added) { questLog.reportEvent("shard") }
                    }
                    PickupKind.POTION -> inventory.add("potion", pickup.amount)
                    PickupKind.GOLD -> {
                        gold += pickup.amount
                        stats.goldCollected += pickup.amount
                    }
                    PickupKind.SWORD -> {
                        inventory.add("dawnblade", 1)
                        inventory.equip("dawnblade")
                    }
                    PickupKind.ARMOR -> {
                        inventory.add("ashen-mail", 1)
                        inventory.equip("ashen-mail")
                    }
                    PickupKind.HEART -> {
                        hero.health.current = hero.health.max
                    }
                }
                playAudio("pickup", pickup.position)
            }
            if (collected || pickup.lifeTicks <= 0) iterator.remove()
        }
    }

    private fun updateShrineChannel(input: EmberfallInput) {
        if (shrineCleansed) return
        val nearShrine = hero.position.distanceTo(map.shrinePosition) <= 3f
        val questActive = questLog.stateOf("cleanse-shrine") == QuestState.ACTIVE
        if (nearShrine && questActive && input.interact) {
            shrineChannelTicks++
            if (shrineChannelTicks == 1) playAudio("shrine", map.shrinePosition)
            if (shrineChannelTicks >= 150) {
                shrineCleansed = true
                questLog.reportEvent("shrine")
                spawnBoss()
            }
        } else if (shrineChannelTicks > 0 && !nearShrine) {
            shrineChannelTicks = max(0, shrineChannelTicks - 2)
        }
    }

    private fun spawnBoss() {
        if (bossSpawned) return
        bossSpawned = true
        bossPhase = 1
        phase = EmberfallPhase.BOSS_FIGHT
        val boss = spawnEnemy(ActorKind.BOSS, map.bossPosition, level = 3 + night / 2)
        boss.ai.alerted = true
        playAudio("roar", boss.position)
    }

    private fun updateBossPhase() {
        val boss = actors.firstOrNull { it.kind == ActorKind.BOSS && it.alive } ?: return
        val phaseNow = scripts.bossPhase(boss.health.fraction)
        if (phaseNow != bossPhase) {
            bossPhase = phaseNow
            playAudio("roar", boss.position)
            // Phase transition summons wisps (budget-admitted).
            repeat(phaseNow) {
                if (budgets.admitGauge("ai", SystemBudget.GAUGE_ENTITIES, (enemiesAlive + 1).toLong())) {
                    val offset =
                        Vec3(rng.nextFloatInRange(-4f, 4f), 0f, rng.nextFloatInRange(-4f, 4f))
                    val wisp = spawnEnemy(ActorKind.WISP, boss.position + offset, level = boss.level)
                    wisp.ai.alerted = true
                }
            }
        }
    }

    private fun updateSpawnDirector() {
        director.update(config.tickSeconds, enemiesAlive, config.maxEnemiesAlive)
        if (phase != EmberfallPhase.EXPLORING) return
        if (spawnQueue > 0) {
            if (spawnTimerTicks > 0) {
                spawnTimerTicks--
                return
            }
            spawnTimerTicks = 80
            val admitted =
                budgets.admitGauge("ai", SystemBudget.GAUGE_ENTITIES, (enemiesAlive + 1).toLong())
            if (!admitted) return
            // Pacing: no fresh spawns during the director's relax phase,
            // and a lower concurrency cap while intensity is high.
            if (director.phase == DirectorPhase.RELAX) return
            val intensityCap =
                when {
                    director.intensity >= 70f -> config.maxEnemiesAlive / 3
                    director.intensity >= 42f -> config.maxEnemiesAlive * 3 / 5
                    else -> config.maxEnemiesAlive
                }
            if (enemiesAlive >= max(2, intensityCap)) return
            // Spawn far from the hero so nights pressure exploration.
            val candidates =
                map.enemySpawnPoints
                    .filter { it.distanceTo(hero.position) > 18f }
                    .ifEmpty { map.enemySpawnPoints }
            val spawnPoint = candidates[rng.nextInt(candidates.size)]
            val kindRoll = rng.nextFloat()
            val kind =
                when {
                    night >= 2 && kindRoll > 0.92f -> ActorKind.BRUTE
                    kindRoll > 0.72f -> ActorKind.STALKER
                    kindRoll > 0.45f -> ActorKind.WISP
                    else -> ActorKind.HUSK
                }
            val level = 1 + (night - 1) + if (rng.chance(0.25f)) 1 else 0
            spawnEnemy(kind, spawnPoint, level)
            spawnQueue--
        } else if (enemiesAlive == 0 && hero.alive) {
            night++
            spawnQueue = scripts.nightBudget(night)
            playAudio("roar", map.farthestEnemySpawn(hero.position))
        }
    }

    // --- physics / animation / audio / net / render -----------------------

    private fun stepPhysics() {
        physics.step()
        for (actor in actors) {
            actor.transform.position = actor.body.position
        }
        // Impact audio from physics contacts (throttled by event cooldown).
        for (contact in physics.contacts()) {
            if (contact.impactSpeed > 4.5f) {
                playAudio("hit", contact.point)
                break
            }
        }
    }

    private fun triggerAnim(
        actor: Actor,
        trigger: String,
    ) {
        runCatching { animScheduler.actor(actor.seq).animator.setTrigger(trigger) }
    }

    private fun updateAnimation() {
        for (actor in actors) {
            runCatching {
                val lod = animScheduler.actor(actor.seq)
                val velocity = actor.body.velocity
                val speed = sqrt(velocity.x * velocity.x + velocity.z * velocity.z)
                lod.animator.setFloat("speed", speed)
                animScheduler.setDistance(actor.seq, actor.position.distanceTo(hero.position))
            }
        }
        val poses = animScheduler.update(tick, config.tickSeconds)
        stats.animPoseEvaluations = animScheduler.totalPoseEvaluations
        profiler.count("animation", "evaluations", poses.size.toLong())
        profiler.charge("animation", 15_000L + poses.size * 26_000L)
        if (tick % 30L == 0L) {
            var hash = poseChecksum
            for ((_, pose) in poses) {
                for (transform in pose.localTransforms) {
                    hash = StateHasher(hash).foldFloat(transform.position.y).result()
                }
            }
            poseChecksum = hash
        }
    }

    internal fun playAudio(
        eventName: String,
        position: Vec3,
    ) {
        val result =
            audio.play(
                eventName = eventName,
                tick = tick,
                position = position,
                listenerPosition = hero.position,
                listenerRight =
                    Vec3(
                        -kotlin.math.sin(hero.transform.yawRadians),
                        0f,
                        kotlin.math.cos(hero.transform.yawRadians),
                    ),
            )
        when (result) {
            is AudioPlayResult.Played -> stats.audioEventsPlayed++
            is AudioPlayResult.Rejected -> stats.audioEventsRejected++
        }
    }

    private fun updateAudio() {
        audio.expire(tick)
        val threat =
            actors
                .filter { it.kind.isEnemy && it.alive && it.ai.alerted }
                .sumOf { actor ->
                    val proximity =
                        (1f - actor.position.distanceTo(hero.position) / 30f).coerceIn(0f, 1f)
                    scripts
                        .threatOf(actor.damageDealtToHero, proximity, actor.health.fraction)
                        .toDouble()
                }
        val intensity =
            when {
                phase == EmberfallPhase.BOSS_FIGHT -> 1f
                threat > 60.0 -> 0.75f
                threat > 15.0 -> 0.45f
                enemiesAlive > 0 -> 0.2f
                else -> 0f
            }
        audio.music.setTarget(intensity)
        audio.music.update()
        if (tick % 60L == 0L) {
            audioChecksum = audio.renderChecksum(256)
        }
        profiler.gauge("audio", "voices", audio.activeVoiceCount().toLong())
        profiler.charge("audio", 10_000L + audio.activeVoiceCount() * 4_000L)
    }

    private fun updateReplication() {
        // Deliver due packets first so the replica tick advances in order.
        for (payload in transport.poll(tick)) {
            replica.applyDelta(payload)
        }
        if (tick % config.replicationEveryTicks != 0L) {
            profiler.charge("net", 6_000L)
            return
        }
        if (!budgets.shouldRunSliced("net", tick)) {
            // Degraded net budget: replicate at a sliced rate this frame.
            profiler.charge("net", 6_000L)
            profiler.count("net", "bytes", 0L)
            return
        }
        val candidates =
            actors
                .filter { it.alive }
                .sortedBy { it.seq }
                .map { actor ->
                    ReplicationCandidate(
                        snapshot =
                            EntitySnapshot(
                                entityIndex = actor.seq,
                                position = actor.position,
                                yawRadians = actor.transform.yawRadians,
                                health = actor.health.current.toInt(),
                            ),
                        importance =
                            when (actor.kind) {
                                ActorKind.HERO -> 1f
                                ActorKind.BOSS -> 0.95f
                                ActorKind.NPC_ELDER -> 0.5f
                                else -> 0.35f
                            },
                        distanceToViewer = actor.position.distanceTo(hero.position),
                    )
                }
        val plan = replication.plan(tick, candidates)
        transport.send(tick, plan.payload)
        stats.snapshotsSent++
        stats.replicationBytes += plan.bytesUsed
        stats.replicationDeferred += plan.deferred.size
        profiler.count("net", "bytes", plan.bytesUsed.toLong())
        profiler.count("net", "entities", plan.sent.size.toLong())
        profiler.charge("net", 12_000L + plan.bytesUsed * 220L)
    }

    private fun updateRenderBudget() {
        // Degraded render scale shrinks the simulated view distance, which
        // genuinely shortens the culled draw list next frame.
        val scale = budgets.scaleFor("render")
        renderViewDistance = 42f * (0.55f + 0.45f * scale.toFloat())
        val renderList =
            EmberfallRenderer.buildRenderList(
                game = this,
                viewer = hero.position,
                yawRadians = hero.transform.yawRadians,
                viewDistance = renderViewDistance,
            )
        lastRenderList = renderList
        val drawCalls = renderList.drawCalls.toLong()
        stats.drawCallsSimulated += drawCalls
        profiler.count("render", SystemBudget.COUNTER_DRAW_CALLS, drawCalls)
        profiler.count("render", "items", renderList.items.size.toLong())
        profiler.count("render", "culled", renderList.culledCount.toLong())
        profiler.charge("render", 20_000L + drawCalls * 42_000L + renderList.items.size * 900L)
    }

    // --- hash / report ------------------------------------------------------

    /** Deterministic hash of simulation state (presentation excluded). */
    public fun stateHash(): Long {
        val hasher = StateHasher()
        hasher.foldLong(tick)
        hasher.foldInt(phase.ordinal)
        hasher.foldInt(night)
        hasher.foldInt(spawnQueue)
        hasher.foldInt(spawnTimerTicks)
        hasher.foldDouble(scripts.difficulty())
        hasher.foldLong(scripts.bossEnrages())
        hasher.foldInt(bossPhase)
        hasher.foldBoolean(shrineCleansed)
        hasher.foldInt(shrineChannelTicks)
        hasher.foldLong(rng.stateSnapshot())
        hasher.foldInt(heroLevel)
        hasher.foldInt(heroXp)
        hasher.foldInt(gold)
        hasher.foldString(inventory.serialize())
        hasher.foldString(
            inventory
                .equippedItems()
                .entries
                .sortedBy { it.key.ordinal }
                .joinToString(",") { "${it.key}:${it.value.itemId}" },
        )
        hasher.foldString(questLog.serialize())
        for (actor in actors.sortedBy { it.seq }) {
            hasher.foldInt(actor.seq)
            hasher.foldInt(actor.kind.ordinal)
            hasher.foldInt(actor.level)
            hasher.foldFloat(actor.position.x)
            hasher.foldFloat(actor.position.y)
            hasher.foldFloat(actor.position.z)
            hasher.foldFloat(actor.body.velocity.x)
            hasher.foldFloat(actor.body.velocity.y)
            hasher.foldFloat(actor.body.velocity.z)
            hasher.foldFloat(actor.health.current)
            hasher.foldFloat(actor.health.max)
            hasher.foldFloat(actor.transform.yawRadians)
            hasher.foldFloat(actor.damage)
            hasher.foldFloat(actor.speed)
            hasher.foldFloat(actor.armor)
            hasher.foldInt(actor.ai.state.ordinal)
            hasher.foldBoolean(actor.ai.alerted)
            hasher.foldInt(actor.ai.stateTicks)
            hasher.foldInt(actor.ai.repathCooldownTicks)
            hasher.foldInt(actor.ai.attackCooldownTicks)
            hasher.foldFloat(actor.ai.strafeSign)
            hasher.foldFloat(actor.ai.patrolTarget.x)
            hasher.foldFloat(actor.ai.patrolTarget.y)
            hasher.foldFloat(actor.ai.patrolTarget.z)
            hasher.foldInt(actor.combat.attackCooldownTicks)
            hasher.foldInt(actor.combat.dashCooldownTicks)
            hasher.foldInt(actor.combat.dashTicks)
            hasher.foldInt(actor.combat.invulnerableTicks)
            hasher.foldInt(actor.combat.stunTicks)
            hasher.foldInt(actor.combat.comboCount)
            hasher.foldInt(actor.combat.comboWindowTicks)
            hasher.foldFloat(actor.combat.mana)
            hasher.foldLong(actor.lastDamageTick)
            hasher.foldFloat(actor.damageDealtToHero)
            hasher.foldInt(actor.pathIndex)
            hasher.foldInt(actor.path.size)
            for (waypoint in actor.path) {
                hasher.foldFloat(waypoint.x)
                hasher.foldFloat(waypoint.y)
                hasher.foldFloat(waypoint.z)
            }
        }
        for (projectile in projectiles.sortedBy { it.seq }) {
            hasher.foldInt(projectile.seq)
            hasher.foldFloat(projectile.position.x)
            hasher.foldFloat(projectile.position.z)
            hasher.foldFloat(projectile.velocity.x)
            hasher.foldFloat(projectile.velocity.z)
            hasher.foldInt(projectile.lifeTicks)
            hasher.foldBoolean(projectile.fromHero)
        }
        for (pickup in pickups.sortedBy { it.seq }) {
            hasher.foldInt(pickup.seq)
            hasher.foldInt(pickup.kind.ordinal)
            hasher.foldFloat(pickup.position.x)
            hasher.foldFloat(pickup.position.z)
            hasher.foldInt(pickup.amount)
        }
        hasher.foldInt(director.phase.ordinal)
        hasher.foldFloat(director.intensity)
        hasher.foldFloat(director.skillEstimate)
        hasher.foldInt(stats.kills)
        hasher.foldInt(stats.questsCompleted)
        return hasher.result()
    }

    public fun activeQuestId(): String? = questIds.firstOrNull { questLog.stateOf(it) == QuestState.ACTIVE }

    public fun questsTurnedIn(): Int = questIds.count { questLog.stateOf(it) == QuestState.TURNED_IN }

    public fun authoritativeSnapshot(): WorldSnapshot =
        WorldSnapshot(
            tick,
            actors.filter { it.alive }.sortedBy { it.seq }.map { actor ->
                EntitySnapshot(
                    actor.seq,
                    actor.position,
                    actor.transform.yawRadians,
                    actor.health.current.toInt(),
                )
            },
        )

    public fun report(ticksRun: Long = tick): EmberfallReport =
        EmberfallReport(
            seed = seed,
            ticksRun = ticksRun,
            phase = phase,
            night = night,
            heroLevel = heroLevel,
            heroHealth = hero.health.current,
            heroMaxHealth = hero.health.max,
            heroPosition = hero.position,
            gold = gold,
            enemiesAlive = enemiesAlive,
            questsTurnedIn = questsTurnedIn(),
            activeQuestId = activeQuestId(),
            stateHash = stateHash(),
            stats = stats.copy(),
            profilerReport = profiler.report(),
            budgetReport = budgets.report(),
            replicationReport = replication.report(ticksPerSecond = 20.0),
            replicaDivergence = replica.divergenceFrom(authoritativeSnapshot()).toLine(),
            audioReport = audio.report(),
            animReport = animScheduler.report(),
            renderReport = lastRenderList?.toLine() ?: "render (no frames yet)",
            journal = questLog.journalLines(),
        )

    /** Hot-reloads tuning scripts mid-run; see [EmberfallScripts.hotReload]. */
    public fun hotReloadScripts(source: String): ScriptReloadOutcome {
        val outcome = scripts.hotReload(source)
        if (outcome.reloaded) stats.scriptReloads++
        return outcome
    }

    internal fun bossActor(): Actor? = actors.firstOrNull { it.kind == ActorKind.BOSS && it.alive }

    internal fun nearestEnemy(
        from: Vec3,
        maxDistance: Float = Float.MAX_VALUE,
    ): Actor? =
        actors
            .filter { it.kind.isEnemy && it.alive }
            .minByOrNull { it.position.distanceTo(from) }
            ?.takeIf { it.position.distanceTo(from) <= maxDistance }

    internal fun absFloat(value: Float): Float = abs(value)
}

internal fun StateHasher.foldLong(value: Long): StateHasher = fold(value)
