package dev.ma3d.gameplay

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class ExpansionGameplaySystemsTest {
    private fun assertClose(
        expected: Float,
        actual: Float,
        epsilon: Float = 1e-4f,
    ) {
        assertTrue(abs(expected - actual) <= epsilon, "expected $expected, got $actual")
    }

    // ---- FSM ----

    @Test
    public fun fsmTransitionsAndHooks() {
        data class Ctx(
            var health: Float = 100f,
            var enemyNear: Boolean = false,
        )
        val log = mutableListOf<String>()
        val fsm =
            FsmBuilder<Ctx>()
                .state("patrol", onEnter = { log.add("enter-patrol") })
                .state("combat", onEnter = { log.add("enter-combat") })
                .state("flee", onEnter = { log.add("enter-flee") })
                .transition("patrol", "combat") { it.enemyNear }
                .transition("combat", "flee") { it.health < 25f }
                .transition("flee", "patrol", minTimeInState = 2f) { it.health > 80f }
                .build()
        val ctx = Ctx()
        fsm.update(ctx, 0.1f)
        assertEquals("patrol", fsm.currentStateName)
        ctx.enemyNear = true
        assertTrue(fsm.update(ctx, 0.1f))
        assertEquals("combat", fsm.currentStateName)
        ctx.health = 10f
        fsm.update(ctx, 0.1f)
        assertEquals("flee", fsm.currentStateName)
        ctx.health = 90f
        fsm.update(ctx, 0.5f)
        assertEquals("flee", fsm.currentStateName)
        fsm.update(ctx, 2f)
        assertEquals("patrol", fsm.currentStateName)
        assertEquals(3, fsm.transitionCount)
        assertTrue(log.contains("enter-combat"))
    }

    @Test
    public fun pushdownAutomatonStacks() {
        val log = mutableListOf<String>()
        val automaton =
            PushdownAutomaton(
                listOf(
                    FsmState<Unit>("game", onEnter = { log.add("game") }),
                    FsmState<Unit>("pause", onEnter = { log.add("pause") }),
                    FsmState<Unit>("settings", onEnter = { log.add("settings") }),
                ),
                initialState = "game",
            )
        automaton.update(Unit, 0.1f)
        automaton.push(Unit, "pause")
        automaton.push(Unit, "settings")
        assertEquals(3, automaton.depth)
        assertEquals("settings", automaton.pop(Unit))
        assertEquals("pause", automaton.currentStateName())
        assertEquals("pause", automaton.pop(Unit))
        assertNull(automaton.pop(Unit))
        assertEquals("game", automaton.currentStateName())
    }

    // ---- Perception ----

    @Test
    public fun visionConeAndOcclusion() {
        val perception = Perception(viewDistance = 20f, viewHalfAngle = 0.6f)
        val eye = Vec3.ZERO
        val facing = Vec3(0f, 0f, -1f)
        assertTrue(perception.canSee(eye, facing, Vec3(0f, 0f, -10f)))
        assertFalse(perception.canSee(eye, facing, Vec3(0f, 0f, 10f)))
        assertFalse(perception.canSee(eye, facing, Vec3(0f, 0f, -30f)))
        assertTrue(perception.canSee(eye, facing, Vec3(0f, 0f, 1f)))
        val wall =
            Occlusion.blocker(
                boxes = listOf(Vec3(-2f, -2f, -6f) to Vec3(2f, 2f, -5f)),
            )
        assertFalse(perception.canSee(eye, facing, Vec3(0f, 0f, -10f), wall))
        assertTrue(
            perception.visibilityStrength(eye, facing, Vec3(0f, 0f, -3f)) >
                perception.visibilityStrength(eye, facing, Vec3(0f, 0f, -15f)),
        )
    }

    @Test
    public fun awarenessBuildsDecaysAndAlerts() {
        val perception = Perception(awarenessGainRate = 2f, awarenessDecayRate = 0.5f)
        val eye = Vec3.ZERO
        val facing = Vec3(0f, 0f, -1f)
        var now = 0f
        repeat(30) {
            now += 1f / 30f
            perception.updateVision(
                eye,
                facing,
                listOf(1 to Vec3(0f, 0f, -5f)),
                now,
                1f / 30f,
            )
        }
        assertTrue(perception.awareness > 0.7f, "awareness ${perception.awareness}")
        assertTrue(
            perception.alertLevel == AlertLevel.ALERTED ||
                perception.alertLevel == AlertLevel.COMBAT,
        )
        assertNotNull(perception.primaryTarget())
        repeat(300) {
            now += 1f / 30f
            perception.updateVision(eye, facing, emptyList(), now, 1f / 30f)
        }
        assertClose(0f, perception.awareness, 0.01f)
        assertEquals(AlertLevel.UNAWARE, perception.alertLevel)
    }

    @Test
    public fun hearingAttenuatesWithDistance() {
        val perception = Perception(hearingRadius = 20f)
        assertTrue(perception.hearingStrength(2f, 1f) > 0.8f)
        assertClose(0f, perception.hearingStrength(25f, 1f))
        assertClose(0f, perception.hearingStrength(15f, 0.5f))
        val heard =
            perception.hearSound(
                sourceId = 9,
                position = Vec3(3f, 0f, 0f),
                listenerPosition = Vec3.ZERO,
                loudness = 1f,
                now = 0f,
                dt = 0.5f,
            )
        assertTrue(heard)
        assertNotNull(perception.memoryOf(9))
        assertTrue(perception.awareness > 0f)
        assertTrue(perception.awareness <= 0.75f)
    }

    // ---- Inventory ----

    private fun itemDatabase(): ItemDatabase =
        ItemDatabase(
            listOf(
                ItemDef("potion", "Potion", maxStack = 10, weight = 0.5f, value = 25),
                ItemDef(
                    "sword",
                    "Sword",
                    maxStack = 1,
                    weight = 3f,
                    value = 100,
                    equipSlot = EquipSlot.MAIN_HAND,
                ),
                ItemDef(
                    "shield",
                    "Shield",
                    maxStack = 1,
                    weight = 4f,
                    value = 80,
                    equipSlot = EquipSlot.OFF_HAND,
                ),
                ItemDef(
                    "gem",
                    "Gem",
                    maxStack = 99,
                    weight = 0.1f,
                    value = 200,
                    rarity = ItemRarity.RARE,
                    tags = setOf("treasure"),
                ),
            ),
        )

    @Test
    public fun inventoryStackingAndCapacity() {
        val inventory = Inventory(itemDatabase(), slotCapacity = 3)
        assertEquals(25, inventory.add("potion", 25))
        assertEquals(25, inventory.countOf("potion"))
        assertEquals(3, inventory.usedSlots())
        assertEquals(0, inventory.add("gem", 5))
        assertEquals(10, inventory.remove("potion", 10))
        assertEquals(15, inventory.countOf("potion"))
        assertEquals(5, inventory.add("gem", 5))
        assertTrue(inventory.has("gem", 5))
        assertFalse(inventory.removeExact("gem", 99))
        assertTrue(inventory.removeExact("gem", 5))
    }

    @Test
    public fun inventoryWeightLimitAndTransfer() {
        val database = itemDatabase()
        val bag = Inventory(database, slotCapacity = 10, weightCapacity = 5f)
        assertEquals(1, bag.add("sword", 5))
        val other = Inventory(database, slotCapacity = 10)
        other.add("potion", 10)
        val moved = other.transferTo(bag, "potion", 4)
        assertEquals(4, moved)
        assertEquals(6, other.countOf("potion"))
        assertEquals(4, bag.countOf("potion"))
    }

    @Test
    public fun equipUnequipAndSplit() {
        val inventory = Inventory(itemDatabase(), slotCapacity = 5)
        inventory.add("sword", 1)
        inventory.add("potion", 8)
        assertTrue(inventory.equip("sword"))
        assertEquals(0, inventory.stacks().count { it.itemId == "sword" })
        assertEquals(1, inventory.countOf("sword"))
        assertNotNull(inventory.equippedIn(EquipSlot.MAIN_HAND))
        assertTrue(inventory.unequip(EquipSlot.MAIN_HAND))
        assertNull(inventory.equippedIn(EquipSlot.MAIN_HAND))
        val potionSlot = inventory.stacks().indexOfFirst { it.itemId == "potion" }
        val slotIndex = (0 until 5).first { inventory.slot(it)?.itemId == "potion" }
        assertTrue(potionSlot >= 0)
        assertTrue(inventory.splitStack(slotIndex, 3))
        assertEquals(8, inventory.countOf("potion"))
        inventory.sortAndCompact()
        assertEquals(8, inventory.countOf("potion"))
        val serialized = inventory.serialize()
        val restored = Inventory.deserialize(itemDatabase(), serialized, slotCapacity = 5)
        assertEquals(inventory.countOf("potion"), restored.countOf("potion"))
        assertEquals(inventory.countOf("sword"), restored.countOf("sword"))
    }

    @Test
    public fun lootTableDeterministicAndExpected() {
        val table =
            LootTable(
                listOf(
                    LootEntry("potion", weight = 3f, minCount = 1, maxCount = 2),
                    LootEntry("gem", weight = 1f),
                    LootEntry("sword", chance = 0.1f),
                ),
                rolls = 2,
            )
        val first = table.roll(DeterministicRng(42L))
        val second = table.roll(DeterministicRng(42L))
        assertEquals(first, second)
        assertTrue(first.isNotEmpty())
        assertClose(0.5f, table.expectedCount("gem"), 0.001f)
        assertClose(0.1f, table.expectedCount("sword"), 0.001f)
        var gemTotal = 0
        val rng = DeterministicRng(8L)
        repeat(4000) {
            gemTotal +=
                table
                    .roll(rng)
                    .filter { it.itemId == "gem" }
                    .sumOf { it.count }
        }
        assertClose(0.5f, gemTotal / 4000f, 0.05f)
    }

    // ---- Quests ----

    private fun questLog(): QuestLog =
        QuestLog(
            listOf(
                QuestDef(
                    id = "rats",
                    title = "Rat Problem",
                    objectives =
                        listOf(
                            QuestObjective("kill-rats", "Kill rats", "kill:rat", requiredCount = 3),
                            QuestObjective("bonus", "Find cheese", "collect:cheese", optional = true),
                        ),
                    reward = QuestReward(experience = 50, currency = 20),
                ),
                QuestDef(
                    id = "boss",
                    title = "Rat King",
                    objectives =
                        listOf(
                            QuestObjective("kill-king", "Kill the Rat King", "kill:rat-king"),
                        ),
                    prerequisiteQuestIds = listOf("rats"),
                    reward = QuestReward(experience = 200),
                ),
            ),
        )

    @Test
    public fun questLifecycleAndPrerequisites() {
        val log = questLog()
        assertEquals(QuestState.AVAILABLE, log.stateOf("rats"))
        assertEquals(QuestState.LOCKED, log.stateOf("boss"))
        assertFalse(log.accept("boss"))
        assertTrue(log.accept("rats"))
        log.reportEvent("kill:rat", 2)
        assertEquals(QuestState.ACTIVE, log.stateOf("rats"))
        val completed = log.reportEvent("kill:rat", 1)
        assertEquals(listOf("rats"), completed)
        assertEquals(QuestState.COMPLETED, log.stateOf("rats"))
        assertEquals(QuestState.AVAILABLE, log.stateOf("boss"))
        val reward = log.turnIn("rats")
        assertNotNull(reward)
        assertEquals(50, reward.experience)
        assertEquals(QuestState.TURNED_IN, log.stateOf("rats"))
    }

    @Test
    public fun sequentialObjectivesAndJournal() {
        val log =
            QuestLog(
                listOf(
                    QuestDef(
                        id = "story",
                        title = "Story",
                        objectives =
                            listOf(
                                QuestObjective("talk", "Talk to elder", "talk:elder"),
                                QuestObjective("go", "Go to cave", "reach:cave"),
                            ),
                        sequential = true,
                    ),
                ),
            )
        log.accept("story")
        log.reportEvent("reach:cave")
        assertEquals(0, log.progress("story").countOf("go"))
        log.reportEvent("talk:elder")
        log.reportEvent("reach:cave")
        assertEquals(QuestState.COMPLETED, log.stateOf("story"))
        val serialized = log.serialize()
        val restored =
            QuestLog(
                listOf(
                    QuestDef(
                        id = "story",
                        title = "Story",
                        objectives =
                            listOf(
                                QuestObjective("talk", "Talk to elder", "talk:elder"),
                                QuestObjective("go", "Go to cave", "reach:cave"),
                            ),
                        sequential = true,
                    ),
                ),
            )
        restored.deserialize(serialized)
        assertEquals(QuestState.COMPLETED, restored.stateOf("story"))
    }

    @Test
    public fun questEventsEmitted() {
        val log = questLog()
        val events = mutableListOf<QuestEvent>()
        log.addListener { events.add(it) }
        log.accept("rats")
        log.reportEvent("kill:rat", 3)
        assertTrue(events.any { it is QuestEvent.ObjectiveCompleted })
        assertTrue(
            events.any {
                it is QuestEvent.StateChanged && it.to == QuestState.COMPLETED
            },
        )
        assertTrue(log.journalLines().isEmpty())
    }

    // ---- Stats ----

    @Test
    public fun attributeModifierStackingOrder() {
        val stats = StatBlock()
        val strength = stats.define("strength", 10f)
        strength.addModifier(StatModifier("gear", ModifierKind.FLAT, 5f))
        strength.addModifier(StatModifier("buff", ModifierKind.PERCENT_ADD, 0.2f))
        strength.addModifier(StatModifier("buff2", ModifierKind.PERCENT_ADD, 0.3f))
        strength.addModifier(StatModifier("curse", ModifierKind.PERCENT_MULTIPLY, -0.5f))
        // (10 + 5) * 1.5 * 0.5 = 11.25
        assertClose(11.25f, strength.value(), 0.001f)
        stats.removeModifiersFrom("curse")
        assertClose(22.5f, strength.value(), 0.001f)
    }

    @Test
    public fun resourcePoolBehaviour() {
        val health = ResourcePool("health", 100f, regenPerSecond = 5f)
        assertTrue(health.isFull)
        assertClose(30f, health.damage(30f))
        assertClose(0.7f, health.fraction)
        health.update(2f)
        assertClose(80f, health.current)
        assertFalse(health.spend(100f))
        assertTrue(health.spend(80f))
        assertTrue(health.isEmpty)
        assertClose(50f, health.restore(50f))
        assertClose(50f, health.restore(100f))
        assertTrue(health.isFull)
    }

    @Test
    public fun resistancesMitigate() {
        val resistances = Resistances()
        resistances.setResistance(DamageType.FIRE, 0.5f)
        resistances.flatArmour = 100f
        assertClose(
            50f,
            resistances.mitigate(DamagePacket(100f, DamageType.FIRE)),
        )
        assertClose(
            50f,
            resistances.mitigate(DamagePacket(100f, DamageType.PHYSICAL)),
        )
        assertClose(
            100f,
            resistances.mitigate(DamagePacket(100f, DamageType.TRUE)),
        )
        resistances.setResistance(DamageType.FROST, 0.99f)
        assertClose(0.75f, resistances.resistance(DamageType.FROST))
        assertClose(2f, Resistances.effectiveHealthMultiplier(0.5f))
    }

    @Test
    public fun statusEffectsStackTickAndExpire() {
        val stats = StatBlock()
        stats.define("speed", 10f)
        val effects = StatusEffects(stats)
        val slow =
            StatusEffectDef(
                id = "slow",
                name = "Slow",
                durationSeconds = 3f,
                stacking = EffectStacking.STACK,
                maxStacks = 3,
                modifiers =
                    mapOf(
                        "speed" to listOf(StatModifier("x", ModifierKind.PERCENT_ADD, -0.1f)),
                    ),
            )
        effects.apply(slow)
        effects.apply(slow)
        assertEquals(2, effects.stacksOf("slow"))
        assertClose(8f, stats.value("speed"), 0.001f)
        val poison =
            StatusEffectDef(
                id = "poison",
                name = "Poison",
                durationSeconds = 3f,
                damagePerSecond = 5f,
                tickIntervalSeconds = 1f,
            )
        effects.apply(poison)
        var totalDamage = 0f
        repeat(3) {
            val packets = effects.update(1f)
            totalDamage += packets.sumOf { it.amount.toDouble() }.toFloat()
        }
        assertClose(15f, totalDamage)
        assertFalse(effects.has("poison"))
        assertFalse(effects.has("slow"))
        assertClose(10f, stats.value("speed"), 0.001f)
    }

    @Test
    public fun experienceCurveAndLevels() {
        val curve = ExperienceCurve(baseExperience = 100, growthFactor = 1.5f)
        assertEquals(100, curve.experienceForNextLevel(1))
        assertEquals(150, curve.experienceForNextLevel(2))
        assertEquals(250, curve.totalExperienceForLevel(3))
        assertEquals(3, curve.levelForTotalExperience(250))
        val tracker = LevelTracker(curve)
        assertEquals(2, tracker.addExperience(250))
        assertEquals(3, tracker.level)
        assertClose(0f, tracker.progressFraction())
    }

    // ---- Dialogue ----

    @Test
    public fun dialogueBranchingAndConditions() {
        val graph =
            DialogueGraph(
                listOf(
                    DialogueNode(
                        id = "start",
                        speaker = "Elder",
                        text = "Help us, {name}.",
                        choices =
                            listOf(
                                DialogueChoice(
                                    "I will help",
                                    "accept",
                                    effects = listOf(DialogueEffect.SetFlag("accepted")),
                                ),
                                DialogueChoice(
                                    "Show me the reward",
                                    "reward",
                                    condition = DialogueCondition.IntAtLeast("gold", 10),
                                ),
                                DialogueChoice("Goodbye", "bye"),
                            ),
                    ),
                    DialogueNode("accept", "Elder", "Thank you!", nextNodeId = "bye"),
                    DialogueNode("reward", "Elder", "Here is gold.", nextNodeId = "bye"),
                    DialogueNode("bye", "Elder", "Farewell."),
                    DialogueNode("orphan", "Nobody", "Unreachable"),
                ),
                startNodeId = "start",
            )
        assertEquals(listOf("orphan"), graph.unreachableNodeIds())
        val variables = DialogueVariables()
        variables.setString("name", "Emanuel")
        val runner = DialogueRunner(graph, variables)
        assertEquals("Help us, Emanuel.", runner.renderedText())
        assertEquals(2, runner.availableChoices().size)
        assertTrue(runner.chooseByText("I will help"))
        assertTrue(variables.getBoolean("accepted"))
        assertEquals("accept", runner.currentNodeId)
        assertTrue(runner.advance())
        assertEquals("bye", runner.currentNodeId)
        assertTrue(runner.advance())
        assertTrue(runner.isFinished)
        val richVariables = DialogueVariables()
        richVariables.setInt("gold", 50)
        val richRunner = DialogueRunner(graph, richVariables)
        assertEquals(3, richRunner.availableChoices().size)
    }

    // ---- Spawners ----

    @Test
    public fun waveSpawnerEmitsAndAdvances() {
        val spawner =
            WaveSpawner(
                waves =
                    listOf(
                        WaveDef(
                            entries =
                                listOf(
                                    SpawnEntry("goblin", count = 3, intervalSeconds = 0.5f),
                                ),
                            restSeconds = 1f,
                        ),
                        WaveDef(
                            entries = listOf(SpawnEntry("orc", count = 2, intervalSeconds = 0f)),
                        ),
                    ),
                spawnPoints = listOf(Vec3.ZERO, Vec3(5f, 0f, 0f)),
                seed = 5L,
            )
        var spawned = 0
        var guard = 0
        while (!spawner.finished && guard < 1000) {
            val requests = spawner.update(0.25f)
            spawned += requests.size
            if (requests.isNotEmpty()) {
                spawner.notifyDeath(requests.size)
            }
            guard++
        }
        assertTrue(spawner.finished)
        assertEquals(5, spawned)
        assertEquals(5, spawner.totalSpawned)
    }

    @Test
    public fun budgetWaveGeneratorSpendsBudget() {
        val catalogue =
            listOf(
                BudgetWaveGenerator.CatalogueEntry("goblin", cost = 1, weight = 3f),
                BudgetWaveGenerator.CatalogueEntry("orc", cost = 3, weight = 2f),
                BudgetWaveGenerator.CatalogueEntry(
                    "troll",
                    cost = 10,
                    maxPerWave = 1,
                    weight = 1f,
                    minWave = 2,
                ),
            )
        val wave = BudgetWaveGenerator.generate(catalogue, 30, waveIndex = 3, DeterministicRng(2L))
        assertTrue(wave.totalCost() <= 30)
        assertTrue(wave.totalCost() >= 27)
        assertTrue(wave.entries.none { it.archetypeId == "troll" && it.count > 1 })
        val early = BudgetWaveGenerator.generate(catalogue, 30, waveIndex = 0, DeterministicRng(2L))
        assertTrue(early.entries.none { it.archetypeId == "troll" })
    }

    @Test
    public fun difficultyScalingCurves() {
        assertClose(20f, DifficultyScaling.linear(10f, 2f, 5))
        assertTrue(
            DifficultyScaling.exponential(10f, 1.1f, 10) >
                DifficultyScaling.linear(10f, 1f, 10),
        )
        assertTrue(DifficultyScaling.waveBudget(5) > DifficultyScaling.waveBudget(1))
        assertClose(1f, DifficultyScaling.levelMultiplier(0))
        assertTrue(DifficultyScaling.levelMultiplier(5) > 1f)
        assertTrue(DifficultyScaling.levelMultiplier(-20) >= 0.25f)
    }

    @Test
    public fun encounterDirectorPacing() {
        val director =
            EncounterDirector(
                archetypes = listOf("goblin", "orc"),
                spawnPoints = listOf(Vec3.ZERO),
                baseTargetAlive = 6,
                spawnCooldownSeconds = 1f,
                seed = 3L,
            )
        assertClose(0f, director.intensityAt(0f))
        assertClose(1f, director.intensityAt(director.cycleSeconds * 0.5f))
        var spawned = 0
        repeat(200) {
            spawned += director.update(0.5f).size
            if (it % 3 == 0) director.notifyDeath(1)
        }
        assertTrue(spawned > 5)
        assertTrue(director.aliveCount <= director.baseTargetAlive + 3)
    }
}
