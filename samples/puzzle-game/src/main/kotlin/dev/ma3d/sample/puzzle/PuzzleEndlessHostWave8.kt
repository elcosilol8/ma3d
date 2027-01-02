@file:Suppress("TooManyFunctions") // one cohesive wave-8 host-accessor vocabulary file

package dev.ma3d.sample.puzzle

import dev.ma3d.rotlang.RotValue

/*
 * Wave-8 accessors for [PuzzleEndlessHost], as extensions. The ten
 * endless worlds — gravity wells, ember vents, ice, updrafts, lantern
 * dark, conveyors, star shards, echoes and the oath shrine — live in
 * `puzzle/endless.rot`; these only report script globals for HUD
 * tooling, autopilot and tests.
 */

private fun PuzzleEndlessHost.wave8Long(name: String): Long = (global(name) as? RotValue.IntValue)?.value ?: 0L

private fun PuzzleEndlessHost.wave8CallLong(
    name: String,
    vararg args: RotValue,
): Long = (call(name, *args) as? RotValue.IntValue)?.value ?: 0L

private fun PuzzleEndlessHost.wave8CallText(
    name: String,
    vararg args: RotValue,
): String = (call(name, *args) as? RotValue.StringValue)?.value ?: ""

public fun PuzzleEndlessHost.currentWorld(): Long = wave8CallLong("currentWorld")

public fun PuzzleEndlessHost.roomInWorld(): Long = wave8CallLong("roomInWorld")

public fun PuzzleEndlessHost.worldName(world: Long): String = wave8CallText("worldName", RotValue.IntValue(world))

public fun PuzzleEndlessHost.worldRule(world: Long): String = wave8CallText("worldRule", RotValue.IntValue(world))

public fun PuzzleEndlessHost.worldLine(): String = wave8CallText("worldLine")

public fun PuzzleEndlessHost.worldsCleared(): Long = wave8Long("worldsCleared")

public fun PuzzleEndlessHost.bestWorld(): Long = wave8Long("bestWorld")

public fun PuzzleEndlessHost.depthTier(): Long = wave8Long("depthTier")

public fun PuzzleEndlessHost.shardsCollected(): Long = wave8Long("shardsCollected")

public fun PuzzleEndlessHost.shrinesTouched(): Long = wave8Long("shrinesTouched")

public fun PuzzleEndlessHost.echoesSpawned(): Long = wave8Long("echoesSpawned")

public fun PuzzleEndlessHost.worldsMastered(): Long = wave8Long("worldsMastered")

public fun PuzzleEndlessHost.hurtThisWorld(): Long = wave8Long("hurtThisWorld")
