package dev.ma3d.gameplay

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class AchievementsTest {
    private fun counter(
        id: String,
        tag: String = "kill:goblin",
        required: Int = 3,
        hidden: Boolean = false,
        repeatable: Boolean = false,
        prerequisites: List<String> = emptyList(),
        reward: AchievementReward = AchievementReward(),
        tier: AchievementTier = AchievementTier.BRONZE,
        category: AchievementCategory = AchievementCategory.COMBAT,
    ): AchievementDef =
        AchievementDef(
            id,
            "Title $id",
            "Do $id",
            category,
            tier,
            eventTag = tag,
            requiredCount = required,
            hidden = hidden,
            prerequisiteIds = prerequisites,
            reward = reward,
            repeatable = repeatable,
        )

    private fun composite(
        id: String,
        members: List<String>,
        mode: CompositeMode = CompositeMode.ALL,
    ): AchievementDef = AchievementDef(id, "Title $id", compositeIds = members, compositeMode = mode, tier = AchievementTier.GOLD)

    private fun streak(
        id: String,
        days: Int,
    ): AchievementDef = AchievementDef(id, "Title $id", streakTargetDays = days)

    @Test
    public fun counterProgressesAndUnlocksAtTarget() {
        val system = AchievementSystem(listOf(counter("slayer", required = 3)))
        assertTrue(system.reportEvent("kill:goblin", tick = 10).isEmpty())
        assertEquals(1, system.progress("slayer").count)
        assertEquals(2, system.progress("slayer").remaining())
        val unlocked = system.reportEvent("kill:goblin", amount = 2, tick = 20)
        assertEquals(listOf("slayer"), unlocked.map { it.id })
        assertTrue(system.isUnlocked("slayer"))
        assertEquals(20L, system.progress("slayer").unlockedAtTick)
        assertEquals(1, system.progress("slayer").timesUnlocked)
        assertEquals(1f, system.progress("slayer").progressFraction())
        assertTrue(system.reportEvent("kill:goblin", amount = 99).isEmpty())
        assertEquals(3, system.progress("slayer").count)
        assertEquals(1, system.progress("slayer").timesUnlocked)
    }

    @Test
    public fun sharedTagAdvancesEveryMatchingAchievement() {
        val system = AchievementSystem(listOf(counter("first-blood", required = 1), counter("slayer", required = 3)))
        system.reportEvent("collect:herb", amount = 5)
        assertEquals(0, system.progress("slayer").count)
        assertEquals(listOf("first-blood"), system.reportEvent("kill:goblin").map { it.id })
        assertEquals(1, system.progress("slayer").count)
        assertEquals(2L, system.totalEventsReported)
    }

    @Test
    public fun prerequisitesGateProgress() {
        val system =
            AchievementSystem(
                listOf(counter("novice", required = 1), counter("veteran", required = 1, prerequisites = listOf("novice"))),
            )
        assertEquals(listOf("novice"), system.reportEvent("kill:goblin").map { it.id })
        assertEquals(0, system.progress("veteran").count)
        assertEquals(listOf("veteran"), system.reportEvent("kill:goblin").map { it.id })
    }

    @Test
    public fun compositeAllUnlocksWhenEveryMemberUnlocks() {
        val system =
            AchievementSystem(
                listOf(
                    counter("a", tag = "event:a", required = 1),
                    counter("b", tag = "event:b", required = 1),
                    composite("both", listOf("a", "b")),
                ),
            )
        assertEquals(listOf("a"), system.reportEvent("event:a").map { it.id })
        assertEquals(1, system.progress("both").count)
        assertEquals(2, system.progress("both").definition.target)
        assertEquals(listOf("b", "both"), system.reportEvent("event:b").map { it.id })
        assertTrue(system.isUnlocked("both"))
    }

    @Test
    public fun compositeAnyUnlocksOnFirstMember() {
        val system =
            AchievementSystem(
                listOf(
                    counter("a", tag = "event:a", required = 1),
                    counter("b", tag = "event:b", required = 1),
                    composite("either", listOf("a", "b"), CompositeMode.ANY),
                ),
            )
        assertEquals(1, system.progress("either").definition.target)
        assertEquals(listOf("b", "either"), system.reportEvent("event:b").map { it.id })
    }

    @Test
    public fun nestedCompositesCascadeInOneCall() {
        val system =
            AchievementSystem(
                listOf(counter("a", tag = "event:a", required = 1), composite("mid", listOf("a")), composite("top", listOf("mid"))),
            )
        assertEquals(listOf("a", "mid", "top"), system.reportEvent("event:a", tick = 7).map { it.id })
        assertEquals(7L, system.progress("top").unlockedAtTick)
    }

    @Test
    public fun hiddenAchievementsAreMaskedUntilUnlocked() {
        val system =
            AchievementSystem(listOf(counter("secret", required = 1, hidden = true), counter("open", tag = "event:open", required = 1)))
        assertEquals(listOf("open"), system.visible().map { it.definition.id })
        assertEquals("???", system.progress("secret").displayTitle())
        assertEquals("Hidden achievement", system.progress("secret").displayDescription())
        assertTrue(system.displayLines().any { it.contains("???") })
        system.reportEvent("kill:goblin")
        assertEquals("Title secret", system.progress("secret").displayTitle())
        assertEquals(2, system.visible().size)
        assertEquals(1, system.stats().hiddenUnlockedCount)
    }

    @Test
    public fun streakExtendsOnConsecutiveDaysAndUnlocks() {
        val system = AchievementSystem(listOf(streak("regular", days = 3)))
        assertTrue(system.recordActivityDay(100).isEmpty())
        assertEquals(1, system.currentStreak)
        assertTrue(system.recordActivityDay(100).isEmpty())
        assertEquals(1, system.currentStreak)
        system.recordActivityDay(101)
        assertEquals(listOf("regular"), system.recordActivityDay(102, tick = 5).map { it.id })
        assertEquals(3, system.bestStreak)
        assertEquals(102L, system.lastActiveDay)
    }

    @Test
    public fun streakGapRestartsButBestIsKept() {
        val system = AchievementSystem(listOf(streak("regular", days = 5)))
        system.recordActivityDay(10)
        system.recordActivityDay(11)
        system.recordActivityDay(12)
        system.recordActivityDay(20)
        assertEquals(1, system.currentStreak)
        assertEquals(3, system.bestStreak)
        assertEquals(1, system.progress("regular").count)
        assertFalse(system.isUnlocked("regular"))
        assertFailsWith<IllegalArgumentException> { system.recordActivityDay(19) }
        assertFailsWith<IllegalArgumentException> { system.recordActivityDay(-1) }
    }

    @Test
    public fun streakEventsAreEmitted() {
        val system = AchievementSystem(listOf(streak("regular", days = 2)))
        val events = mutableListOf<AchievementEvent>()
        system.addListener { events.add(it) }
        system.recordActivityDay(1)
        system.recordActivityDay(2)
        assertEquals(listOf(1, 2), events.filterIsInstance<AchievementEvent.StreakChanged>().map { it.currentStreak })
        assertEquals(1, events.filterIsInstance<AchievementEvent.Unlocked>().size)
    }

    @Test
    public fun rewardsAccumulateAndClaimClearsPending() {
        val rewardA = AchievementReward(experience = 50, currency = 10, items = listOf(ItemStack("gem", 1)))
        val rewardB = AchievementReward(experience = 25, title = "Champion", items = listOf(ItemStack("gem", 2)))
        val system =
            AchievementSystem(
                listOf(
                    counter("a", tag = "event:a", required = 1, reward = rewardA),
                    counter("b", tag = "event:b", required = 1, reward = rewardB),
                ),
            )
        system.reportEvent("event:a")
        system.reportEvent("event:b")
        val claimed = system.claimRewards()
        assertEquals(75, claimed.experience)
        assertEquals(10, claimed.currency)
        assertEquals("Champion", claimed.title)
        assertEquals(listOf(ItemStack("gem", 3)), claimed.items)
        assertTrue(system.pendingRewards.isEmpty())
        assertTrue(system.claimRewards().isEmpty())
        assertEquals(75, system.lifetimeRewards.experience)
    }

    @Test
    public fun repeatableAchievementRelocksAndPaysAgain() {
        val reward = AchievementReward(currency = 5)
        val system = AchievementSystem(listOf(counter("daily-grind", required = 2, repeatable = true, reward = reward)))
        system.reportEvent("kill:goblin", amount = 2)
        assertFalse(system.isUnlocked("daily-grind"))
        assertEquals(0, system.progress("daily-grind").count)
        assertEquals(1, system.progress("daily-grind").timesUnlocked)
        system.reportEvent("kill:goblin", amount = 2)
        assertEquals(2, system.progress("daily-grind").timesUnlocked)
        assertEquals(10, system.claimRewards().currency)
    }

    @Test
    public fun milestoneEventsFireOncePerThreshold() {
        val system = AchievementSystem(listOf(counter("grind", required = 100)))
        val milestones = mutableListOf<Int>()
        val progressed = mutableListOf<AchievementEvent.Progressed>()
        system.addListener {
            if (it is AchievementEvent.MilestoneReached) milestones.add(it.percent)
            if (it is AchievementEvent.Progressed) progressed.add(it)
        }
        system.reportEvent("kill:goblin", amount = 30)
        system.reportEvent("kill:goblin", amount = 10)
        system.reportEvent("kill:goblin", amount = 40)
        assertEquals(listOf(25, 50, 75), milestones)
        assertEquals(listOf(30, 40, 80), progressed.map { it.count })
        assertTrue(progressed.all { it.achievementId == "grind" && it.target == 100 })
    }

    @Test
    public fun manualUnlockCascadesAndIsIdempotent() {
        val system =
            AchievementSystem(listOf(counter("story-beat", tag = "event:never", required = 1), composite("chapter", listOf("story-beat"))))
        assertTrue(system.unlock("story-beat", tick = 42))
        assertTrue(system.isUnlocked("chapter"))
        assertFalse(system.unlock("story-beat"))
        assertEquals(1, system.progress("story-beat").timesUnlocked)
    }

    @Test
    public fun resetClearsProgressAndEmitsEvent() {
        val system = AchievementSystem(listOf(counter("slayer", required = 1)))
        val events = mutableListOf<AchievementEvent>()
        system.addListener { events.add(it) }
        system.reportEvent("kill:goblin")
        system.reset("slayer")
        assertFalse(system.isUnlocked("slayer"))
        assertEquals(0, system.progress("slayer").count)
        assertEquals(-1L, system.progress("slayer").unlockedAtTick)
        assertEquals(1, events.filterIsInstance<AchievementEvent.Reset>().size)
        assertEquals(listOf("slayer"), system.reportEvent("kill:goblin").map { it.id })
    }

    @Test
    public fun resetAllClearsStreaksRewardsAndCounters() {
        val reward = AchievementReward(experience = 10, currency = 5)
        val system = AchievementSystem(listOf(counter("a", tag = "event:a", required = 1, reward = reward), streak("regular", days = 2)))
        system.reportEvent("event:a")
        system.recordActivityDay(3)
        system.resetAll()
        assertEquals(0, system.currentStreak)
        assertEquals(0, system.bestStreak)
        assertEquals(-1L, system.lastActiveDay)
        assertEquals(0L, system.totalEventsReported)
        assertTrue(system.pendingRewards.isEmpty())
        assertTrue(system.lifetimeRewards.isEmpty())
        assertEquals(0, system.unlocked().size)
    }

    @Test
    public fun pointsAndCompletionUseTierDefaults() {
        val gold = counter("gold", tag = "event:b", required = 1, tier = AchievementTier.GOLD)
        val system = AchievementSystem(listOf(counter("bronze", tag = "event:a", required = 1), gold))
        assertEquals(60, system.totalPoints())
        assertEquals(0, system.earnedPoints())
        assertEquals(0f, system.completionFraction())
        system.reportEvent("event:b")
        assertEquals(50, system.earnedPoints())
        assertEquals(0.5f, system.completionFraction())
        val custom = AchievementSystem(listOf(counter("odd", required = 1).copy(points = 7)))
        assertEquals(7, custom.totalPoints())
    }

    @Test
    public fun nearestToCompletionRanksByFraction() {
        val system =
            AchievementSystem(
                listOf(
                    counter("half", tag = "event:a", required = 10),
                    counter("nearly", tag = "event:b", required = 10),
                    counter("untouched", tag = "event:c", required = 10),
                    counter("done", tag = "event:d", required = 1),
                ),
            )
        system.reportEvent("event:a", amount = 5)
        system.reportEvent("event:b", amount = 9)
        system.reportEvent("event:d")
        assertEquals(listOf("nearly", "half"), system.nearestToCompletion().map { it.definition.id })
        assertEquals(listOf("nearly"), system.nearestToCompletion(1).map { it.definition.id })
    }

    @Test
    public fun recentlyUnlockedOrdersByTickDescending() {
        val system =
            AchievementSystem(
                listOf(
                    counter("a", tag = "event:a", required = 1),
                    counter("b", tag = "event:b", required = 1),
                    counter("c", tag = "event:c", required = 1),
                ),
            )
        system.reportEvent("event:a", tick = 10)
        system.reportEvent("event:c", tick = 30)
        system.reportEvent("event:b", tick = 20)
        assertEquals(listOf("c", "b", "a"), system.recentlyUnlocked().map { it.definition.id })
        assertEquals(listOf("c"), system.recentlyUnlocked(1).map { it.definition.id })
    }

    @Test
    public fun categoryAndStateQueries() {
        val explore = counter("explore", tag = "event:b", required = 1, category = AchievementCategory.EXPLORATION)
        val system = AchievementSystem(listOf(counter("fight", tag = "event:a", required = 1), explore))
        system.reportEvent("event:a")
        assertEquals(listOf("fight"), system.unlocked().map { it.definition.id })
        assertEquals(listOf("explore"), system.locked().map { it.definition.id })
        assertEquals(listOf("explore"), system.byCategory(AchievementCategory.EXPLORATION).map { it.definition.id })
        assertEquals(2, system.definitions().size)
        val empty = AchievementSystem(emptyList())
        assertEquals(1f, empty.completionFraction())
        assertEquals(0, empty.totalPoints())
        assertEquals(emptyList(), empty.displayLines())
        val restored = AchievementSystem(emptyList())
        restored.deserialize(empty.serialize())
        assertEquals(empty.serialize(), restored.serialize())
    }

    @Test
    public fun statsSnapshotAggregatesEverything() {
        val rewarded = counter("a", tag = "event:a", required = 1, reward = AchievementReward(experience = 10))
        val silver = counter("b", tag = "event:b", required = 1, tier = AchievementTier.SILVER)
        val system = AchievementSystem(listOf(rewarded, silver, streak("regular", days = 2)))
        system.reportEvent("event:a")
        system.recordActivityDay(1)
        system.recordActivityDay(2)
        val stats = system.stats()
        assertEquals(3, stats.total)
        assertEquals(2, stats.unlockedCount)
        assertEquals(45, stats.totalPoints)
        assertEquals(20, stats.earnedPoints)
        assertEquals(2, stats.currentStreak)
        assertEquals(1L, stats.totalEventsReported)
        assertEquals(10, stats.lifetimeRewards.experience)
        assertEquals(2, stats.unlocksByTier[AchievementTier.BRONZE])
        assertEquals(0, stats.unlocksByTier[AchievementTier.SILVER])
        assertEquals(1, stats.unlocksByCategory[AchievementCategory.COMBAT])
        assertEquals(1, stats.unlocksByCategory[AchievementCategory.MASTERY])
    }

    @Test
    public fun serializeRoundTripsProgressStreakAndRewards() {
        val reward = AchievementReward(experience = 30, currency = 7)
        val definitions =
            listOf(
                counter("a", tag = "event:a", required = 4),
                counter("b", tag = "event:b", required = 1, reward = reward),
                streak("regular", days = 9),
            )
        val system = AchievementSystem(definitions)
        system.reportEvent("event:a", amount = 3)
        system.reportEvent("event:b", tick = 99)
        system.recordActivityDay(50)
        system.recordActivityDay(51)
        val restored = AchievementSystem(definitions)
        restored.deserialize(system.serialize())
        assertEquals(3, restored.progress("a").count)
        assertTrue(restored.isUnlocked("b"))
        assertEquals(99L, restored.progress("b").unlockedAtTick)
        assertEquals(2, restored.currentStreak)
        assertEquals(51L, restored.lastActiveDay)
        assertEquals(30, restored.pendingRewards.experience)
        assertEquals(7, restored.lifetimeRewards.currency)
        assertEquals(system.serialize(), restored.serialize())
    }

    @Test
    public fun deserializeRejectsGarbageAndIgnoresBlank() {
        val system = AchievementSystem(listOf(counter("a", required = 1)))
        system.deserialize("")
        assertFailsWith<IllegalArgumentException> { system.deserialize("nope") }
        assertFailsWith<IllegalArgumentException> { system.deserialize("ACH1;1,2,3;unknown|1|1|0|1") }
    }

    @Test
    public fun restoredProgressDoesNotRefireMilestones() {
        val definitions = listOf(counter("grind", required = 100))
        val system = AchievementSystem(definitions)
        system.reportEvent("kill:goblin", amount = 60)
        val restored = AchievementSystem(definitions)
        restored.deserialize(system.serialize())
        val milestones = mutableListOf<Int>()
        restored.addListener { if (it is AchievementEvent.MilestoneReached) milestones.add(it.percent) }
        restored.reportEvent("kill:goblin", amount = 5)
        assertEquals(emptyList(), milestones)
        restored.reportEvent("kill:goblin", amount = 20)
        assertEquals(listOf(75), milestones)
    }

    @Test
    public fun definitionValidationRejectsBadShapes() {
        assertFailsWith<IllegalArgumentException> { AchievementDef(id = "x", title = "X") }
        assertFailsWith<IllegalArgumentException> { AchievementDef(id = "x", title = "X", eventTag = "e", compositeIds = listOf("y")) }
        assertFailsWith<IllegalArgumentException> { counter("x", required = 0) }
        assertFailsWith<IllegalArgumentException> { AchievementDef(id = " ", title = "X", eventTag = "e") }
        assertFailsWith<IllegalArgumentException> { AchievementDef(id = "x", title = "X", compositeIds = listOf("x")) }
        assertFailsWith<IllegalArgumentException> { AchievementDef(id = "x", title = "X", streakTargetDays = 3, repeatable = true) }
        assertFailsWith<IllegalArgumentException> { AchievementReward(experience = -1) }
        assertEquals(AchievementKind.COUNTER, counter("a", required = 7).kind)
        assertEquals(7, counter("a", required = 7).target)
        assertEquals(AchievementKind.COMPOSITE, composite("c", listOf("a", "b")).kind)
        assertEquals(2, composite("c", listOf("a", "b")).target)
        assertEquals(AchievementKind.STREAK, streak("s", days = 14).kind)
        assertEquals(14, streak("s", days = 14).target)
    }

    @Test
    public fun systemValidationRejectsDuplicatesUnknownsAndCycles() {
        assertFailsWith<IllegalArgumentException> { AchievementSystem(listOf(counter("a"), counter("a"))) }
        assertFailsWith<IllegalArgumentException> { AchievementSystem(listOf(counter("a", prerequisites = listOf("ghost")))) }
        assertFailsWith<IllegalArgumentException> { AchievementSystem(listOf(composite("a", listOf("ghost")))) }
        assertFailsWith<IllegalArgumentException> { AchievementSystem(listOf(composite("a", listOf("b")), composite("b", listOf("a")))) }
        val cyclic = listOf(counter("a", prerequisites = listOf("b")), counter("b", prerequisites = listOf("a")))
        assertFailsWith<IllegalArgumentException> { AchievementSystem(cyclic) }
    }

    @Test
    public fun unknownIdsAndBadArgumentsThrow() {
        val system = AchievementSystem(listOf(counter("a", required = 1)))
        assertFailsWith<IllegalArgumentException> { system.progress("ghost") }
        assertFailsWith<IllegalArgumentException> { system.unlock("ghost") }
        assertFailsWith<IllegalArgumentException> { system.reportEvent("kill:goblin", amount = 0) }
        assertFailsWith<IllegalArgumentException> { system.reportEvent(" ") }
        assertFailsWith<IllegalArgumentException> { system.nearestToCompletion(0) }
        assertFailsWith<IllegalArgumentException> { system.recentlyUnlocked(-1) }
    }

    @Test
    public fun listenerRemovalStopsEvents() {
        val system = AchievementSystem(listOf(counter("a", required = 5)))
        val events = mutableListOf<AchievementEvent>()
        val listener: (AchievementEvent) -> Unit = { events.add(it) }
        system.addListener(listener)
        system.reportEvent("kill:goblin")
        assertTrue(system.removeListener(listener))
        assertFalse(system.removeListener(listener))
        system.reportEvent("kill:goblin")
        assertEquals(1, events.filterIsInstance<AchievementEvent.Progressed>().size)
        system.clearListeners()
    }

    @Test
    public fun displayLinesShowMarkerCountAndPoints() {
        val platinum = counter("b", tag = "event:b", required = 1, tier = AchievementTier.PLATINUM)
        val system = AchievementSystem(listOf(counter("a", tag = "event:a", required = 2), platinum))
        system.reportEvent("event:a")
        system.reportEvent("event:b")
        assertEquals(listOf("[ ] Title a (1/2) - 10 pts", "[x] Title b (1/1) - 100 pts"), system.displayLines())
    }
}
