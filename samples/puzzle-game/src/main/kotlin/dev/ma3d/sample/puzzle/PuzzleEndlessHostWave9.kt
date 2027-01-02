@file:Suppress("TooManyFunctions") // one cohesive wave-9 host-accessor vocabulary file

package dev.ma3d.sample.puzzle

import dev.ma3d.rotlang.RotValue

/*
 * Wave-9 accessors for [PuzzleEndlessHost], as extensions. Worlds
 * 11-13 — court banners, sky mines and crown shards — live in
 * `puzzle/endless.rot`; these only report script globals for HUD
 * tooling, autopilot and tests.
 */

private fun PuzzleEndlessHost.wave9Long(name: String): Long = (global(name) as? RotValue.IntValue)?.value ?: 0L

public fun PuzzleEndlessHost.bannersRaised(): Long = wave9Long("bannersRaised")

public fun PuzzleEndlessHost.minesDodged(): Long = wave9Long("minesDodged")

public fun PuzzleEndlessHost.minesHit(): Long = wave9Long("minesHit")

public fun PuzzleEndlessHost.crownsClaimed(): Long = wave9Long("crownsClaimed")
