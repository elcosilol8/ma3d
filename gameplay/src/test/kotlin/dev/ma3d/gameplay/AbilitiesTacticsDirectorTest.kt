package dev.ma3d.gameplay

import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AbilitiesTacticsDirectorTest {
    private fun caster(): AbilityCaster {
        val mana = ResourcePool("mana", maxValue = 100f)
        return AbilityCaster(
            listOf(
                AbilityDef("fireball", "Fireball", cooldownSeconds = 4f, resourceCost = 20f, castSeconds = 1f, range = 30f),
                AbilityDef("dash", "Dash", cooldownSeconds = 3f, maxCharges = 2),
                AbilityDef(
                    "beam",
                    "Beam",
                    cooldownSeconds = 8f,
                    channelSeconds = 2f,
                    channelTickSeconds = 0.5f,
                ),
                AbilityDef("jab", "Jab", cooldownSeconds = 0.5f, globalCooldownSeconds = 1f, comboTag = "melee"),
            ),
            resource = mana,
        )
    }

    @Test
    fun `cast lifecycle consumes resource charge and completes`() {
        val caster = caster()
        val (failure, events) = caster.cast("fireball", distanceToTarget = 10f)
        assertNull(failure)
        assertEquals(listOf(AbilityEvent.CastStarted("fireball")), events)
        assertTrue(caster.isCasting)
        assertEquals(80f, caster.resource!!.current, 1e-5f)
        assertEquals(CastFailure.ALREADY_CASTING, caster.cast("dash").first)
        val updateEvents = caster.update(1.1f)
        assertTrue(updateEvents.any { it is AbilityEvent.CastCompleted })
        assertFalse(caster.isCasting)
        assertEquals(CastFailure.ON_COOLDOWN, caster.cast("fireball").first)
        caster.update(4f)
        assertTrue(caster.isReady("fireball"))
        assertEquals(0f, caster.cooldownFraction("fireball"), 1e-6f)
    }

    @Test
    fun `charges recharge one at a time`() {
        val caster = caster()
        assertNull(caster.cast("dash").first)
        assertNull(caster.cast("dash").first)
        assertEquals(CastFailure.NO_CHARGES, caster.cast("dash").first)
        val events = caster.update(3.1f)
        assertTrue(events.any { it is AbilityEvent.ChargeRestored })
        assertEquals(1, caster.chargesOf("dash"))
        caster.update(3f)
        assertEquals(2, caster.chargesOf("dash"))
    }

    @Test
    fun `channel ticks and interruption`() {
        val caster = caster()
        assertNull(caster.cast("beam").first)
        assertTrue(caster.isChannelling)
        var ticks = 0
        repeat(4) {
            ticks += caster.update(0.5f).count { it is AbilityEvent.ChannelTick }
        }
        assertTrue(ticks >= 3, "ticks=$ticks")
        assertFalse(caster.isChannelling)
        // Interrupt a fresh channel.
        caster.update(8f)
        caster.cast("beam")
        caster.update(0.6f)
        val interrupted = caster.interrupt("moved")
        assertTrue(interrupted.any { it is AbilityEvent.ChannelEnded && !it.completed })
        assertTrue(interrupted.any { it is AbilityEvent.CastInterrupted })
        assertFalse(caster.isChannelling)
    }

    @Test
    fun `silence gcd range and resource failures`() {
        val caster = caster()
        assertEquals(CastFailure.OUT_OF_RANGE, caster.cast("fireball", distanceToTarget = 100f).first)
        assertEquals(CastFailure.UNKNOWN_ABILITY, caster.cast("nope").first)
        assertNull(caster.cast("jab").first)
        assertEquals(CastFailure.GLOBAL_COOLDOWN, caster.cast("dash").first)
        caster.update(1.1f)
        caster.silence(2f)
        assertEquals(CastFailure.SILENCED, caster.cast("dash").first)
        caster.update(2.1f)
        caster.resource!!.setTo(5f)
        assertEquals(CastFailure.NOT_ENOUGH_RESOURCE, caster.cast("fireball").first)
        caster.reset()
        assertEquals(2, caster.chargesOf("dash"))
    }

    @Test
    fun `combo tracker builds multiplier and expires`() {
        val combo = ComboTracker(windowSeconds = 2f, stepBonus = 0.1f)
        assertEquals(1f, combo.registerHit("melee"), 1e-6f)
        assertEquals(1.1f, combo.registerHit("melee"), 1e-5f)
        assertEquals(1.2f, combo.registerHit("melee"), 1e-5f)
        assertEquals(3, combo.chainLength)
        // Different tag restarts the chain.
        assertEquals(1f, combo.registerHit("ranged"), 1e-6f)
        combo.update(2.1f)
        assertFalse(combo.isActive)
        assertEquals(0, combo.chainLength)
        assertEquals(1f, combo.multiplier, 1e-6f)
    }

    @Test
    fun `cover scoring prefers protection facing the threat`() {
        val threats = listOf(Combatant(1, Vec3(0f, 0f, -20f), isPlayer = true))
        val goodCover = CoverPoint(Vec3(0f, 0f, 0f), facing = Vec3(0f, 0f, -1f), quality = 0.9f)
        val wrongWay = CoverPoint(Vec3(2f, 0f, 0f), facing = Vec3(0f, 0f, 1f), quality = 0.9f)
        val farCover = CoverPoint(Vec3(50f, 0f, 0f), facing = Vec3(0f, 0f, -1f), quality = 0.9f)
        val options =
            TacticalAi.scoreCover(
                agentPosition = Vec3(0f, 0f, 2f),
                coverPoints = listOf(wrongWay, farCover, goodCover),
                threats = threats,
            )
        assertEquals(goodCover, options.first().cover)
        assertTrue(goodCover.protectionFrom(threats[0].position) > 0.8f)
        assertEquals(0f, wrongWay.protectionFrom(threats[0].position), 1e-6f)
        // Occupied cover is penalised.
        val occupied =
            TacticalAi.bestCover(
                Vec3(0f, 0f, 2f),
                listOf(goodCover, wrongWay),
                threats,
                occupiedPositions = listOf(goodCover.position),
            )
        assertNotNull(occupied)
        assertTrue(occupied.score < options.first().score)
    }

    @Test
    fun `flank positions favour behind the target`() {
        val target = Combatant(1, Vec3.ZERO, isPlayer = true)
        // Target faces -Z; behind is +Z.
        val options = TacticalAi.flankPositions(Vec3(0f, 0f, 15f), target, Vec3.FORWARD, radius = 10f)
        val best = options.first()
        assertTrue(best.position.z > 5f, "best flank should be behind: ${best.position}")
        val worst = options.last()
        assertTrue(worst.position.z < best.position.z)
    }

    @Test
    fun `target selection weighs distance health and player priority`() {
        val agent = Vec3.ZERO
        val nearFull = Combatant(1, Vec3(5f, 0f, 0f), healthFraction = 1f)
        val farHurt = Combatant(2, Vec3(30f, 0f, 0f), healthFraction = 0.1f)
        val player = Combatant(3, Vec3(6.5f, 0f, 0f), healthFraction = 1f, isPlayer = true)
        val dead = Combatant(4, Vec3(1f, 0f, 0f), healthFraction = 0f)
        val chosen = TacticalAi.selectTarget(agent, listOf(nearFull, farHurt, player, dead))
        assertEquals(3, chosen!!.id, "player priority at similar range")
        assertEquals(1, TacticalAi.selectTarget(agent, listOf(nearFull, farHurt))!!.id)
        assertNull(TacticalAi.selectTarget(agent, listOf(dead)))
        // Stickiness keeps current target against a slightly better option.
        val sticky =
            TacticalAi.selectTarget(
                agent,
                listOf(Combatant(1, Vec3(6f, 0f, 0f)), Combatant(2, Vec3(5.5f, 0f, 0f))),
                currentTargetId = 1,
            )
        assertEquals(1, sticky!!.id)
    }

    @Test
    fun `suppression builds decays and degrades accuracy`() {
        var suppression = 0f
        suppression = TacticalAi.applySuppression(suppression, shotsFired = 10, closestMissDistance = 0.2f, dt = 0.1f)
        assertTrue(suppression > 0.5f, "suppression=$suppression")
        assertTrue(TacticalAi.shouldStayInCover(suppression))
        assertTrue(TacticalAi.accuracyUnderSuppression(suppression) < 0.7f)
        repeat(20) {
            suppression = TacticalAi.applySuppression(suppression, shotsFired = 0, closestMissDistance = 10f, dt = 0.5f)
        }
        assertEquals(0f, suppression, 1e-6f)
        assertEquals(1f, TacticalAi.accuracyUnderSuppression(0f), 1e-6f)
    }

    @Test
    fun `squad roles cover assault flank and support`() {
        val squad =
            listOf(
                Combatant(1, Vec3(0f, 0f, 0f), healthFraction = 1f),
                Combatant(2, Vec3(30f, 0f, 0f), healthFraction = 0.9f),
                Combatant(3, Vec3(5f, 0f, 0f), healthFraction = 0.8f),
                Combatant(4, Vec3(6f, 0f, 0f), healthFraction = 0.7f),
                Combatant(5, Vec3(7f, 0f, 0f), healthFraction = 0f),
            )
        val roles = TacticalAi.assignRoles(squad, targetPosition = Vec3(0f, 0f, -10f))
        assertEquals(SquadRole.ASSAULT, roles[1])
        assertEquals(SquadRole.FLANKER, roles[2])
        assertEquals(4, roles.size)
        assertFalse(5 in roles)
        val threat = TacticalAi.threatAt(Vec3(0f, 0f, 0f), squad)
        assertTrue(threat > 0f)
        assertEquals(0f, TacticalAi.threatAt(Vec3(500f, 0f, 0f), squad), 1e-6f)
    }

    @Test
    fun `director cycles phases and bounds adaptation`() {
        val director = DifficultyDirector(baseDifficulty = 1f, peakIntensity = 50f, relaxSeconds = 5f)
        // Dominating player: difficulty rises but capped at +40%.
        repeat(20) {
            director.observePerformance(
                PerformanceSample(
                    damageDealt = 1000f,
                    damageTaken = 10f,
                    kills = 20,
                    deaths = 0,
                    windowSeconds = 60f,
                    resourcesRemaining = 1f,
                ),
            )
        }
        assertTrue(director.effectiveDifficulty <= 1.4f + 1e-5f)
        assertTrue(director.effectiveDifficulty > 1.2f)
        // Struggling player: floor at -40%.
        val easy = DifficultyDirector(baseDifficulty = 1f)
        repeat(20) {
            easy.observePerformance(
                PerformanceSample(10f, 1000f, kills = 0, deaths = 5, windowSeconds = 60f, resourcesRemaining = 0.05f),
            )
        }
        assertTrue(easy.effectiveDifficulty >= 0.6f - 1e-5f)
        assertTrue(easy.effectiveDifficulty < 0.8f)
        // Phase cycle: build up -> peak -> relax -> build up.
        director.addIntensity(60f)
        val peakOrder = director.update(0.1f, aliveEnemies = 0)
        assertEquals(DirectorPhase.PEAK, director.phase)
        assertNotNull(peakOrder)
        assertTrue(peakOrder.allowSpecials)
        assertTrue(peakOrder.budget > 30)
        var guard = 0
        while (director.phase != DirectorPhase.RELAX && guard < 1000) {
            director.update(0.5f, aliveEnemies = 0)
            guard++
        }
        assertEquals(DirectorPhase.RELAX, director.phase)
        guard = 0
        while (director.phase != DirectorPhase.BUILD_UP && guard < 1000) {
            director.update(0.5f, aliveEnemies = 0)
            guard++
        }
        assertEquals(DirectorPhase.BUILD_UP, director.phase)
        // Full arena: no orders.
        val capped = DifficultyDirector()
        assertNull(capped.update(0.1f, aliveEnemies = 24, maxAliveEnemies = 24))
        val scaling = director.enemyScaling()
        assertTrue(scaling.healthMultiplier > 1f)
        assertTrue(scaling.reactionTimeMultiplier < 1f)
    }

    @Test
    fun `director spawner respects specials gate and budget`() {
        val catalogue =
            listOf(
                BudgetWaveGenerator.CatalogueEntry("grunt", cost = 10),
                BudgetWaveGenerator.CatalogueEntry("special_brute", cost = 50),
            )
        val rng = DeterministicRng(4L)
        val calmOrder =
            DirectorOrder(DirectorPhase.BUILD_UP, budget = 100, aggression = 1f, nextOrderInSeconds = 10f, allowSpecials = false)
        val calmSpawns = DirectorSpawner.spawnsForOrder(calmOrder, catalogue, waveIndex = 1, rng = rng)
        assertTrue(calmSpawns.none { it.archetypeId.startsWith("special") })
        assertTrue(calmSpawns.sumOf { it.cost * it.count } <= 100)
        val peakOrder = calmOrder.copy(phase = DirectorPhase.PEAK, allowSpecials = true)
        val peakSpawns = DirectorSpawner.spawnsForOrder(peakOrder, catalogue, waveIndex = 1, rng = rng)
        assertTrue(peakSpawns.isNotEmpty())
        assertTrue(DirectorSpawner.spawnsForOrder(calmOrder.copy(budget = 0), catalogue, 1, rng).isEmpty())
    }
}
