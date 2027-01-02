package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotResult
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.aot.AotOptions
import dev.ma3d.rotlang.aot.AotResult
import dev.ma3d.rotlang.aot.RotlangAot
import dev.ma3d.rotlang.vm.CompileOptions
import dev.ma3d.rotlang.vm.LoadResult
import dev.ma3d.rotlang.vm.ScriptModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Wave 9 source-level std modules (std/hex, std/quest, std/dialogue,
 * std/save, std/turn) and the achievements/localization host API, on the
 * VM and through linked AOT generation.
 */
public class StdModulesWave9Test {
    private fun load(source: String): ScriptModule {
        val registry = HostRegistry()
        RotlangStdlib.registerAll(registry)
        val module =
            ScriptModule(
                registry,
                compileOptions =
                    CompileOptions(moduleSource = RotlangStdModules.moduleSource()),
            )
        val result = module.load(source)
        if (result !is LoadResult.Ok) fail("load failed: $result\nsource:\n$source")
        module.coroutines?.runUntilIdle()
        return module
    }

    @Test
    public fun `wave 9 modules are catalogued`() {
        for (name in listOf("std/hex", "std/quest", "std/dialogue", "std/save", "std/turn")) {
            assertTrue(name in RotlangStdModules.names, "$name missing from names")
            assertTrue(name in RotlangStdModules.sources, "$name missing from sources")
        }
        val catalog = RotlangStdModules.catalog()
        assertTrue(catalog.any { it.category == "std/quest" && it.name == "questAdvance" })
        assertTrue(catalog.any { it.category == "std/hex" && it.name == "hexDistance" })
        val hostCatalog = RotlangStdlib.catalog()
        assertTrue(hostCatalog.any { it.name == "achProgress" })
        assertTrue(hostCatalog.any { it.name == "locPlural" })
    }

    @Test
    public fun `std hex geometry`() {
        val module =
            load(
                """
                import { hex, hexDistance, hexNeighbors, hexRing, hexRange,
                    hexLine, hexRotateAround, hexKey, hexFromKey,
                    hexToPixelPointy, pixelToHexPointy, hexAdjacent } from "std/hex"
                print(hexDistance(hex(0, 0), hex(3, -1)))
                print(len(hexNeighbors(hex(2, 2))))
                print(len(hexRing(hex(0, 0), 2)))
                print(len(hexRange(hex(0, 0), 2)))
                print(hexLine(hex(0, 0), hex(3, 0)))
                print(hexRotateAround(hex(2, 0), hex(0, 0), 6))
                print(hexRotateAround(hex(2, 0), hex(0, 0), 1))
                print(hexKey(hex(-1, 4)))
                print(hexFromKey("-1,4").value)
                print(hexFromKey("nope").error.code)
                print(hexAdjacent(hex(0, 0), hex(1, -1)))
                val pixel = hexToPixelPointy(hex(2, 1), 10.0)
                print(pixelToHexPointy(pixel[0], pixel[1], 10.0))
                """.trimIndent(),
            )
        assertEquals(
            listOf(
                "3",
                "6",
                "12",
                "19",
                "[[0, 0], [1, 0], [2, 0], [3, 0]]",
                "[2, 0]",
                "[2, -2]",
                "-1,4",
                "[-1, 4]",
                "hex.bad_key",
                "true",
                "[2, 1]",
            ),
            module.output,
        )
    }

    @Test
    public fun `std quest lifecycle with prerequisites`() {
        val module =
            load(
                """
                import { makeQuest, questStart, questAdvance, questProgress,
                    questSummary, makeQuestLog, questLogAdd, questLogAdvance,
                    questLogCompletedIds } from "std/quest"
                import { valueOr } from "std/result"
                val rats = makeQuest("rats", "Rat problem",
                    [{id: "slay", label: "Slay rats", target: 3}], []).value
                val boss = makeQuest("boss", "The Rat King",
                    [{id: "kill", label: "Kill the king", target: 1}], ["rats"]).value
                print(questStart(boss, []).error.code)
                var log = makeQuestLog()
                log = questLogAdd(log, questStart(rats, []).value).value
                log = questLogAdd(log, boss).value
                log = questLogAdvance(log, "rats", "slay", 2).value
                print(questLogAdvance(log, "rats", "dance", 1).error.code)
                log = questLogAdvance(log, "rats", "slay", 5).value
                print(questLogCompletedIds(log))
                val started = questStart(boss, questLogCompletedIds(log))
                print(started.value.status)
                val advanced = questAdvance(started.value, "kill", 1)
                print(advanced.value.status)
                print(questProgress(advanced.value))
                print(questSummary(advanced.value))
                print(makeQuest("bad", "Bad", [], []).error.code)
                print(makeQuest("dup", "Dup",
                    [{id: "a", label: "A", target: 1},
                     {id: "a", label: "A2", target: 1}], []).error.code)
                """.trimIndent(),
            )
        assertEquals(
            listOf(
                "quest.prerequisite_missing",
                "quest.unknown_objective",
                "[rats]",
                "active",
                "completed",
                "1.0",
                "The Rat King [completed] 1/1",
                "quest.no_objectives",
                "quest.duplicate_objective",
            ),
            module.output,
        )
    }

    @Test
    public fun `std dialogue branching with flags`() {
        val module =
            load(
                """
                import { makeDialogue, dialogueStart, dialogueCurrent,
                    dialogueChoices, dialogueChoose, dialogueHasVisited,
                    dialogueUnreachable, dialogueChoice } from "std/dialogue"
                val graph = makeDialogue("gate", [
                    {id: "gate", speaker: "Guard", text: "Halt!", choices: [
                        dialogueChoice("Show pass", "inside", "hasPass", ""),
                        dialogueChoice("Bribe", "inside", "", "bribed"),
                        dialogueChoice("Leave", "", "", "")
                    ]},
                    {id: "inside", speaker: "Guard", text: "Welcome.", choices: [
                        dialogueChoice("Thanks", "", "", "")
                    ]},
                    {id: "secret", speaker: "?", text: "Unused.", choices: []}
                ]).value
                var session = dialogueStart(graph).value
                print(dialogueCurrent(graph, session)?.speaker)
                print(len(dialogueChoices(graph, session)))
                print(dialogueChoose(graph, session, 0).error.code)
                session = dialogueChoose(graph, session, 1).value
                print(dialogueCurrent(graph, session)?.id)
                print(dialogueHasVisited(session, "inside"))
                session = dialogueChoose(graph, session, 0).value
                print(session.ended)
                print(session.flags.bribed)
                print(dialogueUnreachable(graph))
                print(makeDialogue("nowhere", [
                    {id: "a", speaker: "A", text: "x", choices: []}
                ]).error.code)
                """.trimIndent(),
            )
        assertEquals(
            listOf(
                "Guard",
                "2",
                "dialogue.choice_locked",
                "inside",
                "true",
                "true",
                "true",
                "[secret]",
                "dialogue.missing_start",
            ),
            module.output,
        )
    }

    @Test
    public fun `std save envelope checksum and migrations`() {
        val module =
            load(
                """
                import { saveWrap, saveValidate, saveMigrate, savePayload,
                    saveNeedsMigration } from "std/save"
                val v1 = saveWrap(1, 120, {hp: 50, name: "Ember"})
                print(saveValidate(v1).ok)
                val tampered = {version: 1, tick: 120,
                    payload: {hp: 9999, name: "Ember"}, checksum: v1.checksum}
                print(saveValidate(tampered).error.code)
                print(saveNeedsMigration(v1, 3))
                val migrations = {
                    "1": { payload ->
                        {hp: payload.hp, name: payload.name, gold: 0}
                    },
                    "2": { payload ->
                        {hp: payload.hp, name: payload.name,
                         gold: payload.gold, level: 1}
                    }
                }
                val v3 = saveMigrate(v1, 3, migrations)
                print(v3.value.version)
                print(savePayload(v3.value).level)
                print(savePayload(v3.value).gold)
                print(saveValidate(v3.value).ok)
                print(saveMigrate(v1, 4, migrations).error.code)
                print(saveMigrate(v3.value, 1, migrations).error.code)
                val reordered = saveWrap(1, 120, {name: "Ember", hp: 50})
                print(reordered.checksum == v1.checksum)
                """.trimIndent(),
            )
        assertEquals(
            listOf(
                "true",
                "save.corrupt",
                "true",
                "3",
                "1",
                "0",
                "true",
                "save.missing_migration",
                "save.downgrade",
                "true",
            ),
            module.output,
        )
    }

    @Test
    public fun `std turn order initiative`() {
        val module =
            load(
                """
                import { makeTurnOrder, turnCurrent, turnAdvance, turnPeek,
                    turnOrderIds, turnRound, turnAdd, turnRemove,
                    turnDelay, turnSetSpeed } from "std/turn"
                var order = makeTurnOrder(
                    [["hero", 10], ["goblin", 14], ["mage", 10]]).value
                print(turnOrderIds(order))
                print(turnCurrent(order))
                order = turnAdvance(order)
                print(turnCurrent(order))
                print(turnPeek(order, 3))
                order = turnAdvance(turnAdvance(order))
                print(turnCurrent(order))
                print(turnRound(order))
                order = turnAdd(order, "wolf", 20).value
                print(turnOrderIds(order))
                print(turnCurrent(order))
                order = turnRemove(order, turnCurrent(order)).value
                print(turnCurrent(order))
                val delayed = turnDelay(order, turnCurrent(order), 1).value
                print(turnCurrent(delayed))
                val hasted = turnSetSpeed(order, "mage", 30).value
                print(turnOrderIds(hasted)[0])
                print(makeTurnOrder([["a", 1], ["a", 2]]).error.code)
                print(turnRemove(order, "ghost").error.code)
                """.trimIndent(),
            )
        assertEquals(
            listOf(
                "[goblin, hero, mage]",
                "goblin",
                "hero",
                "[mage, goblin, hero]",
                "goblin",
                "2",
                "[wolf, goblin, hero, mage]",
                "goblin",
                "hero",
                "mage",
                "mage",
                "turn.duplicate",
                "turn.unknown",
            ),
            module.output,
        )
    }

    @Test
    public fun `wave 9 modules generate through linked AOT`() {
        val source =
            """
            import { hex, hexDistance } from "std/hex"
            import { makeQuest, questStart, questAdvance } from "std/quest"
            import { saveWrap, saveValidate } from "std/save"
            import { makeTurnOrder, turnCurrent } from "std/turn"
            fun main() {
                print(hexDistance(hex(0, 0), hex(2, 1)))
                val quest = makeQuest("q", "Quest",
                    [{id: "a", label: "A", target: 1}], []).value
                val done = questAdvance(questStart(quest, []).value, "a", 1)
                print(done.value.status)
                print(saveValidate(saveWrap(1, 0, {hp: 10})).ok)
                print(turnCurrent(makeTurnOrder([["a", 5], ["b", 9]]).value))
            }
            """.trimIndent()
        val generated =
            RotlangAot.generateLinked(
                source,
                RotlangStdModules.moduleSource(),
                AotOptions(),
            )
        if (generated !is AotResult.Ok) {
            fail("AOT generation failed: ${(generated as AotResult.Failed).diagnostics}")
        }
        assertTrue(generated.output.rustSource.isNotEmpty())
        val module = load(source + "\nmain()\n")
        assertEquals(listOf("3", "completed", "true", "b"), module.output)
    }

    @Test
    public fun `achievements host api through scripts`() {
        val module =
            load(
                """
                print(achDefine("slayer", "Slayer", 3, false).ok)
                print(achDefine("slayer", "Again", 1, false).error.code)
                print(achDefine("secretEnding", "True Ending", 1, true).ok)
                print(achProgress("slayer", 2).value.justUnlocked)
                print(achFraction("slayer"))
                print(achProgress("slayer", 5).value.justUnlocked)
                print(achProgress("slayer", 1).value.justUnlocked)
                print(achUnlocked("slayer"))
                print(achProgress("ghost", 1).error.code)
                val listed = achList()
                print(listed[1].title)
                print(achUnlock("secretEnding").value.title)
                val snapshot = achSnapshot()
                print(snapshot.slayer.unlocked)
                """.trimIndent(),
            )
        assertEquals(
            listOf(
                "true",
                "validation.duplicate",
                "true",
                "false",
                "0.6666666666666666",
                "true",
                "false",
                "true",
                "validation.not_found",
                "???",
                "True Ending",
                "true",
            ),
            module.output,
        )
    }

    @Test
    public fun `localization host api through scripts`() {
        val module =
            load(
                """
                locSetTable("en", {
                    "menu.play": "Play",
                    "hud.gold.one": "{count} coin",
                    "hud.gold.other": "{count} coins",
                    "hud.greet": "Hello {name}"
                })
                locSetTable("es", {
                    "menu.play": "Jugar",
                    "hud.gold.one": "{count} moneda",
                    "hud.gold.other": "{count} monedas"
                })
                locSetLocale("es-AR")
                print(locText("menu.play"))
                print(locTextParams("hud.greet", {name: "Ember"}))
                print(locPlural("hud.gold", 1))
                print(locPlural("hud.gold", 25))
                print(locText("missing.key"))
                print(locMissing())
                print(locCoverage("es"))
                print(locHas("menu.play"))
                """.trimIndent(),
            )
        assertEquals(
            listOf(
                "Jugar",
                "Hello Ember",
                "1 moneda",
                "25 monedas",
                "missing.key",
                "[missing.key]",
                "0.75",
                "true",
            ),
            module.output,
        )
    }

    @Test
    public fun `achievements and localization units`() {
        val achievements = GameAchievements()
        assertTrue(achievements.define("a", "A", target = 10) is RotResult.Ok)
        val progressed = achievements.progress("a", 4)
        assertTrue(progressed is RotResult.Ok)
        assertEquals(0.4, achievements.fraction("a"))
        val snapshot = achievements.snapshot()
        val other = GameAchievements()
        other.define("a", "A", target = 10)
        other.define("b", "B")
        val restored = other.restore(snapshot)
        assertTrue(restored is RotResult.Ok)
        assertEquals(0.4, other.fraction("a"))
        assertFalse(other.isUnlocked("a"))
        achievements.reset()
        assertEquals(0.0, achievements.fraction("a"))

        val localization = GameLocalization()
        localization.setTable("en", mapOf("a" to "A", "b" to "B {x}"))
        localization.setTable("es", mapOf("a" to "Una"))
        localization.setLocale("es-MX")
        assertEquals(listOf("es-MX", "es", "en"), localization.fallbackChain())
        assertEquals("Una", localization.text("a"))
        assertEquals("B 7", localization.text("b", mapOf("x" to "7")))
        assertEquals(0.5, localization.coverage("es"))
        assertEquals(listOf("b"), localization.untranslatedKeys("es"))
        assertEquals("nope", localization.text("nope"))
        assertEquals(listOf("nope"), localization.missingKeys())
        val map = RotValue.MapValue(mapOf("k" to RotValue.IntValue(1)))
        assertEquals("Map", map.typeName)
    }

    @Test
    public fun `std behavior tree ticks with a blackboard`() {
        val module =
            load(
                """
                import { btCondition, btAction, btSequence, btSelector,
                    btParallel, btInvert, btValidate, btTick,
                    btNodeCount, btLeafNames } from "std/behavior"
                val tree = btSelector("root", [
                    btSequence("attack", [
                        btCondition("seesPlayer"),
                        btAction("chase")
                    ]),
                    btAction("patrol")
                ])
                val conditions = {
                    "seesPlayer": { board -> board.alert == true }
                }
                val actions = {
                    "chase": { board ->
                        {status: "running",
                         blackboard: mapPut(board, "chasing", true)}
                    },
                    "patrol": { board ->
                        {status: "success", blackboard: board}
                    }
                }
                print(btValidate(tree, conditions, actions).ok)
                print(btNodeCount(tree))
                print(btLeafNames(tree))
                val calm = btTick(tree, {alert: false}, conditions, actions)
                print(calm.status)
                val alert = btTick(tree, {alert: true}, conditions, actions)
                print(alert.status)
                print(alert.blackboard.chasing)
                val inverted = btTick(
                    btInvert(btCondition("seesPlayer")),
                    {alert: false}, conditions, actions)
                print(inverted.status)
                val parallel = btTick(
                    btParallel("both", [btAction("patrol"),
                        btCondition("seesPlayer")], 1),
                    {alert: false}, conditions, actions)
                print(parallel.status)
                print(btValidate(btAction("dance"), conditions, actions)
                    .error.code)
                """.trimIndent(),
            )
        assertEquals(
            listOf(
                "true",
                "5",
                "[seesPlayer, chase, patrol]",
                "success",
                "running",
                "true",
                "success",
                "success",
                "behavior.unknown_action",
            ),
            module.output,
        )
    }
}
