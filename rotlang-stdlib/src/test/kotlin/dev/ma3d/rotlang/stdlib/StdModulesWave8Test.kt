package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.aot.AotEntry
import dev.ma3d.rotlang.aot.AotOptions
import dev.ma3d.rotlang.aot.AotResult
import dev.ma3d.rotlang.aot.RotlangAot
import dev.ma3d.rotlang.vm.CompileOptions
import dev.ma3d.rotlang.vm.LoadResult
import dev.ma3d.rotlang.vm.ScriptModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Wave 8 source-level std modules (std/option, std/math, std/text,
 * std/grid) plus the typed signatures of std/result, std/seq and
 * std/async, on the VM and through linked AOT generation.
 */
public class StdModulesWave8Test {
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
    public fun `min max keep Int flavour with the full stdlib registered`() {
        // Regression: the host registry used to shadow the numeric
        // builtins with Float versions, so this needed int(min(...)).
        val module =
            load(
                """
                var upMultishot = 5
                fun extraBolts(): Int = min(2, upMultishot)
                fun capped(hp: Int): Int = clamp(hp, 0, 100)
                print(extraBolts())
                print(capped(250))
                print(typeOf(max(1, 2)))
                print(typeOf(max(1.0, 2)))
                print(floor(1.9))
                print(len([1, 2, 3]))
                print(len("rotlang"))
                """.trimIndent(),
            )
        assertEquals(
            listOf("2", "100", "Int", "Float", "1", "3", "7"),
            module.output,
        )
    }

    @Test
    public fun `std option combinators chain`() {
        val module =
            load(
                """
                import { some, none, mapOption, andThenOption, optionValueOr,
                    filterOption, firstSome, collectOptions, toResult,
                    fromResult, optionOf } from "std/option"
                import { valueOr } from "std/result"
                val chained =
                    andThenOption(mapOption(some(20)) { it + 1 }) {
                        if (it > 0) { some(it * 2) } else { none() }
                    }
                print(optionValueOr(chained, -1))
                print(optionValueOr(none(), -1))
                print(optionValueOr(filterOption(some(3)) { it > 5 }, -1))
                print(optionValueOr(firstSome([none(), some(7), some(8)]), -1))
                print(optionValueOr(collectOptions([some(1), some(2)]), []))
                print(valueOr(toResult(none(), "missing"), -1))
                print(optionValueOr(fromResult(toResult(some(9), "x")), -1))
                print(optionValueOr(optionOf(null), -1))
                """.trimIndent(),
            )
        assertEquals(
            listOf("42", "-1", "-1", "7", "[1, 2]", "-1", "9", "-1"),
            module.output,
        )
    }

    @Test
    public fun `std math integer helpers`() {
        val module =
            load(
                """
                import { wrapInt, modPositive, approachInt, gcdInt, lcmInt,
                    divRound, isPowerOfTwo, nextPowerOfTwo, bitCount,
                    factorialResult, fibonacci, quantize, percentOf,
                    triangular } from "std/math"
                import { valueOr } from "std/result"
                print(wrapInt(370, 0, 360))
                print(modPositive(-1, 8))
                print(approachInt(0, 100, 30))
                print(gcdInt(48, 36))
                print(lcmInt(4, 6))
                print(divRound(7, 2))
                print(divRound(-7, 2))
                print(isPowerOfTwo(64))
                print(nextPowerOfTwo(100))
                print(bitCount(0b101101))
                print(valueOr(factorialResult(5), -1))
                print(factorialResult(-1).error.kind)
                print(fibonacci(10))
                print(quantize(13.7, 5.0))
                print(percentOf(1.0, 4.0))
                print(triangular(10))
                """.trimIndent(),
            )
        assertEquals(
            listOf(
                "10",
                "7",
                "30",
                "12",
                "12",
                "4",
                "-4",
                "true",
                "128",
                "4",
                "120",
                "Range",
                "55",
                "15.0",
                "25.0",
                "55",
            ),
            module.output,
        )
    }

    @Test
    public fun `std text helpers`() {
        val module =
            load(
                """
                import { words, lines, slugify, titleCase, wrapText,
                    formatIntGrouped, plural, truncate, initials,
                    levenshtein, isBlank, repeatJoin } from "std/text"
                print(words("  the  quick   fox "))
                print(lines("a\r\nb\nc"))
                print(slugify("Hello, Rotlang World!"))
                print(titleCase("the quick FOX"))
                print(wrapText("the quick brown fox jumps", 10))
                print(formatIntGrouped(1234567, ","))
                print(formatIntGrouped(-42000, "."))
                print(plural(1, "coin", "coins"))
                print(plural(5, "coin", "coins"))
                print(truncate("a very long nameplate", 10))
                print(initials("Ada Lovelace"))
                print(levenshtein("kitten", "sitting"))
                print(isBlank("   "))
                print(repeatJoin("ha", "-", 3))
                """.trimIndent(),
            )
        assertEquals(
            listOf(
                "[the, quick, fox]",
                "[a, b, c]",
                "hello-rotlang-world",
                "The Quick Fox",
                "[the quick, brown fox, jumps]",
                "1,234,567",
                "-42.000",
                "1 coin",
                "5 coins",
                "a very ...",
                "AL",
                "3",
                "true",
                "ha-ha-ha",
            ),
            module.output,
        )
    }

    @Test
    public fun `std grid flood fill and bfs path`() {
        val module =
            load(
                """
                import { makeGrid, gridSet, gridGet, gridRows, neighbors4,
                    floodFill, bfsPath, gridCountWhere, gridFindAll,
                    gridMap } from "std/grid"
                var grid = makeGrid(4, 3, 0)
                grid = gridSet(grid, 1, 0, 9)
                grid = gridSet(grid, 1, 1, 9)
                print(gridRows(grid))
                print(gridGet(grid, 1, 1, -1))
                print(gridGet(grid, 99, 0, -1))
                print(len(neighbors4(grid, 0, 0)))
                print(len(floodFill(grid, 0, 0)))
                print(bfsPath(grid, 0, 0, 3, 0) { it == 0 })
                print(len(bfsPath(grid, 0, 0, 3, 2) { it != 9 }))
                print(gridCountWhere(grid) { it == 9 })
                print(gridFindAll(grid, 9))
                val doubled = gridMap(grid) { value, x, y -> value * 2 }
                print(gridGet(doubled, 1, 0, -1))
                """.trimIndent(),
            )
        assertEquals(
            listOf(
                "[[0, 9, 0, 0], [0, 9, 0, 0], [0, 0, 0, 0]]",
                "9",
                "-1",
                "2",
                "10",
                "[[0, 0], [0, 1], [0, 2], [1, 2], [2, 2], [2, 1], [2, 0], [3, 0]]",
                "6",
                "2",
                "[[1, 0], [1, 1]]",
                "18",
            ),
            module.output,
        )
    }

    @Test
    public fun `typed std seq signatures infer at call sites`() {
        val module =
            load(
                """
                import { fold, scan, sumByInt, sumByFloat, maxByOr,
                    flatMap, zipWith } from "std/seq"
                data class Enemy(val name: String, val hp: Int)
                val enemies = [Enemy("bat", 10), Enemy("brute", 50)]
                fun totalHp(): Int = sumByInt(enemies) { it.hp }
                fun strongest(): Enemy =
                    maxByOr(enemies, { float(it.hp) }, Enemy("none", 0))
                print(totalHp())
                print(strongest().name)
                print(fold([1, 2, 3, 4], 0) { acc, n -> acc + n })
                print(scan([1, 2, 3], 0) { acc, n -> acc + n })
                print(sumByFloat([1, 2, 3]) { float(it) * 0.5 })
                print(flatMap([1, 2]) { [it, it * 10] })
                val numbers = [1, 2]
                val letters = ["a", "b"]
                print(zipWith(numbers, letters) { n, s -> s + str(n) })
                """.trimIndent(),
            )
        assertEquals(
            listOf("60", "brute", "10", "[0, 1, 3, 6]", "3.0", "[1, 10, 2, 20]", "[a1, b2]"),
            module.output,
        )
    }

    @Test
    public fun `wave8 std modules aot generate through linked export`() {
        val source =
            """
            import { some, mapOption, optionValueOr } from "std/option"
            import { wrapInt, fibonacci } from "std/math"
            import { slugify, levenshtein } from "std/text"
            import { makeGrid, gridSet, floodFill } from "std/grid"
            print(optionValueOr(mapOption(some(41)) { it + 1 }, -1))
            print(wrapInt(370, 0, 360) + fibonacci(10))
            print(slugify("Hello World"))
            print(levenshtein("cat", "cut"))
            var grid = gridSet(makeGrid(3, 3, 0), 1, 1, 9)
            print(len(floodFill(grid, 0, 0)))
            """.trimIndent()
        val generated =
            RotlangAot.generateLinked(
                source,
                RotlangStdModules.moduleSource(),
                AotOptions(entry = AotEntry.INITIALIZER_ONLY),
            )
        assertTrue(generated is AotResult.Ok, "$generated")
        val output = (generated as AotResult.Ok).output
        assertEquals(
            listOf("std/grid", "std/math", "std/option", "std/result", "std/text"),
            output.linkedModules.map { it.name }.sorted(),
        )
        // The same program on the VM prints the same values.
        val module = load(source)
        assertEquals(
            listOf("42", "65", "hello-world", "1", "8"),
            module.output,
        )
    }

    @Test
    public fun `catalog covers wave8 modules`() {
        val catalog = RotlangStdModules.catalog()
        for (module in listOf(
            "std/option",
            "std/math",
            "std/text",
            "std/grid",
            "std/easing",
            "std/vec",
            "std/random",
            "std/color",
            "std/fsm",
            "std/timer",
        )) {
            assertTrue(
                catalog.any { it.category == module },
                "no catalog entries for $module",
            )
        }
        assertEquals(
            listOf(
                "std/async",
                "std/behavior",
                "std/color",
                "std/dialogue",
                "std/easing",
                "std/fsm",
                "std/grid",
                "std/hex",
                "std/inventory",
                "std/math",
                "std/option",
                "std/quest",
                "std/random",
                "std/result",
                "std/save",
                "std/seq",
                "std/text",
                "std/timer",
                "std/turn",
                "std/vec",
            ),
            RotlangStdModules.names,
        )
    }

    @Test
    public fun `easing curves clamp ends and hit known values`() {
        val module =
            load(
                """
                import { easeOutQuad, easeInCubic, easeOutBounce, smoothstep, pingPong, tweenValue, easeOutCubic } from "std/easing"
                print(easeOutQuad(0.0))
                print(easeOutQuad(1.0))
                print(easeOutQuad(2.0))
                print(easeOutQuad(-1.0))
                print(easeInCubic(0.5))
                print(smoothstep(0.5))
                print(pingPong(0.25))
                print(pingPong(0.75))
                print(easeOutBounce(1.0))
                print(tweenValue(10.0, 20.0, 0.5, easeOutCubic))
                """.trimIndent(),
            )
        assertEquals(
            listOf("0.0", "1.0", "1.0", "0.0", "0.125", "0.5", "0.5", "0.5", "1.0", "18.75"),
            module.output,
        )
    }

    @Test
    public fun `vec math is immutable and zero-safe`() {
        val module =
            load(
                """
                import {
                    vec2, vecAdd, vecLength, vecNormalize, vecZero, vecDot,
                    vecMoveToward, vecReflect, vecPerp, vecDistance, vecEquals
                } from "std/vec"
                val a = vec2(3.0, 4.0)
                print(vecLength(a))
                print(vecNormalize(vecZero()).x)
                print(vecDot(a, vec2(1.0, 0.0)))
                print(vecAdd(a, vec2(1.0, 1.0)).y)
                print(a.y)
                val moved = vecMoveToward(vecZero(), vec2(10.0, 0.0), 3.0)
                print(moved.x)
                val bounced = vecReflect(vec2(1.0, -1.0), vec2(0.0, 1.0))
                print(bounced.y)
                print(vecPerp(vec2(1.0, 0.0)).y)
                print(vecDistance(vecZero(), a))
                print(vecEquals(a, vec2(3.0, 4.0), 0.001))
                """.trimIndent(),
            )
        assertEquals(
            listOf("5.0", "0.0", "3.0", "5.0", "4.0", "3.0", "1.0", "1.0", "5.0", "true"),
            module.output,
        )
    }

    @Test
    public fun `random is deterministic per seed and replay-safe`() {
        val module =
            load(
                """
                import { rng, nextInt, nextInt32, shuffle, pick, weightedPick } from "std/random"
                val first = nextInt(rng(1), 100)
                print(first.value)
                val second = nextInt(first.rng, 100)
                print(second.value)
                print(nextInt(rng(1), 100).value)
                print(nextInt32(rng(1)).value)
                print(shuffle(rng(7), [1, 2, 3, 4]).value)
                print(pick(rng(1), []).error.kind)
                print(weightedPick(rng(1), ["a"], [0]).error.kind)
                """.trimIndent(),
            )
        assertEquals(
            listOf("69", "89", "69", "270369", "[1, 3, 2, 4]", "random.empty", "random.weights"),
            module.output,
        )
    }

    @Test
    public fun `color hex round-trips and composites`() {
        val module =
            load(
                """
                import { rgb, rgba, toHex, parseHex, colorOver, colorWhite, colorBlack, hsl, luminance } from "std/color"
                print(toHex(rgb(1.0, 0.0, 0.0)))
                print(toHex(parseHex("#0f8").value))
                print(parseHex("red").error.kind)
                print(parseHex("#zz0000").error.kind)
                val half = colorOver(rgba(1.0, 1.0, 1.0, 0.5), colorBlack())
                print(toHex(half))
                print(toHex(hsl(120.0, 1.0, 0.5)))
                print(luminance(colorWhite()))
                """.trimIndent(),
            )
        assertEquals(
            listOf("#ff0000", "#00ff88", "color.hex", "color.hex", "#808080", "#00ff00", "1.0"),
            module.output,
        )
    }

    @Test
    public fun `fsm transitions are immutable with typed errors`() {
        val module =
            load(
                """
                import { fsm, fsmOn, fsmSend, fsmSendAll, fsmState, fsmEvents, fsmHistory } from "std/fsm"
                var enemy = fsm("idle")
                enemy = fsmOn(enemy, "idle", "see_player", "chase")
                enemy = fsmOn(enemy, "chase", "in_range", "attack")
                enemy = fsmOn(enemy, "attack", "player_gone", "idle")
                print(fsmEvents(enemy))
                val chasing = fsmSend(enemy, "see_player").value
                print(fsmState(chasing))
                print(fsmState(enemy))
                print(fsmSend(enemy, "in_range").error.kind)
                val done = fsmSendAll(enemy, ["see_player", "in_range", "player_gone"])
                print(fsmState(done.value))
                print(fsmHistory(done.value))
                """.trimIndent(),
            )
        assertEquals(
            listOf(
                "[see_player]",
                "chase",
                "idle",
                "fsm.no_transition",
                "idle",
                "[idle, chase, attack, idle]",
            ),
            module.output,
        )
    }

    @Test
    public fun `timers are explicit-time and fire once`() {
        val module =
            load(
                """
                import {
                    cooldown, cooldownUse, cooldownTick, cooldownProgress,
                    countdown, countdownTick, interval, intervalTick
                } from "std/timer"
                val dash = cooldownUse(cooldown(30)).value
                print(cooldownUse(dash).error.remaining)
                val half = cooldownTick(dash, 15)
                print(half.justReady)
                print(cooldownProgress(half.timer))
                val done = cooldownTick(half.timer, 20)
                print(done.justReady)
                print(cooldownTick(done.timer, 5).justReady)
                val fuse = countdownTick(countdown(1.5), 2.0)
                print(fuse.justDone)
                val spawn = intervalTick(interval(10), 35)
                print(spawn.firings)
                print(spawn.timer.elapsed)
                """.trimIndent(),
            )
        assertEquals(
            listOf("30", "false", "0.5", "true", "false", "true", "3", "5"),
            module.output,
        )
    }

    @Test
    public fun `inventory stacks and reports full or missing as data`() {
        val module =
            load(
                """
                import {
                    inventory, inventoryAdd, inventoryRemove, inventoryCount,
                    inventoryItems, inventoryFreeSlots, inventoryTotal
                } from "std/inventory"
                val bag = inventory(3, 10)
                val withPotions = inventoryAdd(bag, "potion", 25).value
                print(inventoryCount(withPotions, "potion"))
                print(inventoryFreeSlots(withPotions))
                print(inventoryAdd(withPotions, "sword", 1).error.kind)
                print(inventoryAdd(withPotions, "potion", 6).error.fits)
                val spent = inventoryRemove(withPotions, "potion", 12).value
                print(inventoryCount(spent, "potion"))
                print(inventoryRemove(spent, "potion", 99).error.available)
                val mixed = inventoryAdd(spent, "arrow", 5).value
                print(inventoryItems(mixed))
                print(inventoryTotal(mixed))
                print(inventoryCount(bag, "potion"))
                """.trimIndent(),
            )
        assertEquals(
            listOf(
                "25",
                "0",
                "inventory.full",
                "5",
                "13",
                "13",
                "[arrow, potion]",
                "18",
                "0",
            ),
            module.output,
        )
    }
}
