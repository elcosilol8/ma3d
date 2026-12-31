package dev.ma3d.gameplay

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class CompositeQuestsTest {
    private fun rescueQuest(): CompositeQuestDef =
        CompositeQuestDef(
            id = "rescue",
            title = "Rescue the smith",
            root =
                SequenceObjective(
                    id = "root",
                    label = "Rescue",
                    children =
                        listOf(
                            TalkObjective("talk", "Talk to the elder", "elder"),
                            AllOfObjective(
                                id = "fight",
                                label = "Clear the camp",
                                children =
                                    listOf(
                                        KillObjective("goblins", "Slay goblins", "goblin", required = 3),
                                        KillObjective(
                                            "chief",
                                            "Slay the chief (bonus)",
                                            "goblin-chief",
                                            optional = true,
                                        ),
                                    ),
                            ),
                            ReachObjective("escort", "Escort the smith home", "village"),
                        ),
                ),
            rewardGold = 100,
            bonusGoldPerOptional = 40,
        )

    @Test
    public fun sequenceGatesLaterObjectives() {
        val engine = CompositeQuestEngine(listOf(rescueQuest()))
        assertTrue(engine.start("rescue"))
        // Kills before talking do not count.
        engine.dispatch(CompositeQuestEvent.Killed("goblin", 3))
        var progress = assertNotNull(engine.progressOf("rescue"))
        assertEquals(0, progress.counterOf("goblins"))
        engine.dispatch(CompositeQuestEvent.TalkedTo("elder"))
        engine.dispatch(CompositeQuestEvent.Killed("goblin", 2))
        progress = assertNotNull(engine.progressOf("rescue"))
        assertEquals(2, progress.counterOf("goblins"))
        assertEquals(CompositeQuestStatus.ACTIVE, engine.statusOf("rescue"))
        assertTrue(engine.tracker().any { it.contains("Slay goblins 2/3") })
        engine.dispatch(CompositeQuestEvent.Killed("goblin-chief"))
        engine.dispatch(CompositeQuestEvent.Killed("goblin"))
        engine.dispatch(CompositeQuestEvent.Reached("village"))
        assertEquals(CompositeQuestStatus.COMPLETED, engine.statusOf("rescue"))
        val payout = assertNotNull(engine.turnIn("rescue"))
        assertEquals(140, payout.gold)
        assertEquals(1, payout.optionalCompleted)
        assertNull(engine.turnIn("rescue"))
    }

    @Test
    public fun anyOfCompletesOnFirstBranch() {
        val quest =
            CompositeQuestDef(
                id = "bribe-or-fight",
                title = "Get past the guard",
                root =
                    AnyOfObjective(
                        id = "root",
                        label = "Get past",
                        children =
                            listOf(
                                CollectObjective("bribe", "Pay 50 gold", "gold", required = 50),
                                KillObjective("fight", "Defeat the guard", "guard"),
                                TalkObjective("persuade", "Persuade the guard", "guard"),
                            ),
                    ),
            )
        val engine = CompositeQuestEngine(listOf(quest))
        engine.start("bribe-or-fight")
        engine.dispatch(CompositeQuestEvent.Collected("gold", 20))
        assertEquals(CompositeQuestStatus.ACTIVE, engine.statusOf("bribe-or-fight"))
        engine.dispatch(CompositeQuestEvent.TalkedTo("guard"))
        assertEquals(CompositeQuestStatus.COMPLETED, engine.statusOf("bribe-or-fight"))
    }

    @Test
    public fun notObjectiveFailsQuestWhenViolated() {
        val quest =
            CompositeQuestDef(
                id = "stealth",
                title = "Ghost",
                root =
                    AllOfObjective(
                        id = "root",
                        label = "Ghost",
                        children =
                            listOf(
                                ReachObjective("vault", "Reach the vault", "vault"),
                                NotObjective(
                                    id = "no-alarm",
                                    label = "Do not raise the alarm",
                                    child = FlagObjective("alarm", "Alarm raised", "alarm"),
                                ),
                            ),
                    ),
                nextQuestOnFail = "escape",
            )
        val escape =
            CompositeQuestDef(
                id = "escape",
                title = "Escape!",
                root = ReachObjective("exit", "Reach the exit", "exit"),
            )
        val engine = CompositeQuestEngine(listOf(quest, escape))
        engine.start("stealth")
        engine.dispatch(CompositeQuestEvent.FlagSet("alarm", true))
        assertEquals(CompositeQuestStatus.FAILED, engine.statusOf("stealth"))
        assertEquals(CompositeQuestStatus.ACTIVE, engine.statusOf("escape"))
    }

    @Test
    public fun atLeastAndTimersAndPrerequisites() {
        val trials =
            CompositeQuestDef(
                id = "trials",
                title = "Three trials",
                root =
                    AtLeastObjective(
                        id = "root",
                        label = "Pass two of three",
                        required = 2,
                        children =
                            listOf(
                                CustomObjective("trial-a", "Trial of fire", "fire"),
                                CustomObjective("trial-b", "Trial of water", "water"),
                                CustomObjective("trial-c", "Trial of wind", "wind"),
                            ),
                    ),
                timeLimitSeconds = 10f,
            )
        val finale =
            CompositeQuestDef(
                id = "finale",
                title = "Finale",
                root = ReachObjective("throne", "Reach the throne", "throne"),
                prerequisiteQuestIds = listOf("trials"),
            )
        val engine = CompositeQuestEngine(listOf(trials, finale))
        assertFalse(engine.start("finale"))
        assertEquals(listOf("trials"), engine.availableQuestIds())
        engine.start("trials")
        engine.dispatch(CompositeQuestEvent.Custom("fire"))
        assertEquals(CompositeQuestStatus.ACTIVE, engine.statusOf("trials"))
        val failed = engine.update(11f)
        assertEquals(listOf("trials"), failed)
        assertEquals(CompositeQuestStatus.FAILED, engine.statusOf("trials"))
        assertFalse(engine.start("finale"))
    }

    @Test
    public fun completionChainsToNextQuest() {
        val first =
            CompositeQuestDef(
                id = "first",
                title = "First",
                root = KillObjective("rat", "Kill a rat", "rat"),
                nextQuestOnComplete = "second",
            )
        val second =
            CompositeQuestDef(
                id = "second",
                title = "Second",
                root = KillObjective("wolf", "Kill a wolf", "wolf"),
            )
        val engine = CompositeQuestEngine(listOf(first, second))
        engine.start("first")
        val transitioned = engine.dispatch(CompositeQuestEvent.Killed("rat"))
        assertEquals(listOf("first"), transitioned)
        assertEquals(CompositeQuestStatus.ACTIVE, engine.statusOf("second"))
        assertTrue(engine.journal().isNotEmpty())
    }

    @Test
    public fun snapshotRestoreRoundTrip() {
        val engine = CompositeQuestEngine(listOf(rescueQuest()))
        engine.start("rescue")
        engine.dispatch(CompositeQuestEvent.TalkedTo("elder"))
        engine.dispatch(CompositeQuestEvent.Killed("goblin", 2))
        val snapshot = engine.snapshot()
        val restored = CompositeQuestEngine(listOf(rescueQuest()))
        restored.restore(snapshot)
        assertEquals(CompositeQuestStatus.ACTIVE, restored.statusOf("rescue"))
        val progress = assertNotNull(restored.progressOf("rescue"))
        assertEquals(2, progress.counterOf("goblins"))
        assertTrue(progress.completionFraction() > 0.4f)
        restored.dispatch(CompositeQuestEvent.Killed("goblin"))
        restored.dispatch(CompositeQuestEvent.Reached("village"))
        assertEquals(CompositeQuestStatus.COMPLETED, restored.statusOf("rescue"))
    }

    @Test
    public fun wildcardKillsAndValidation() {
        val quest =
            CompositeQuestDef(
                id = "hunt",
                title = "Hunt",
                root = KillObjective("any", "Slay anything", "*", required = 2),
            )
        val engine = CompositeQuestEngine(listOf(quest))
        engine.start("hunt")
        engine.dispatch(CompositeQuestEvent.Killed("rat"))
        engine.dispatch(CompositeQuestEvent.Killed("bat"))
        assertEquals(CompositeQuestStatus.COMPLETED, engine.statusOf("hunt"))

        val invalid =
            AllOfObjective(
                id = "root",
                label = "Bad",
                children =
                    listOf(
                        KillObjective("dup", "A", "rat"),
                        KillObjective("dup", "B", "bat"),
                    ),
            )
        assertTrue(invalid.validateTree().any { it.contains("duplicate") })
    }
}
