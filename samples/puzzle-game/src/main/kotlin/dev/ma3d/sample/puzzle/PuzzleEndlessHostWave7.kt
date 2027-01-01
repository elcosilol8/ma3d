@file:Suppress("TooManyFunctions") // one cohesive wave-7 host-accessor vocabulary file

package dev.ma3d.sample.puzzle

import dev.ma3d.rotlang.RotValue

/*
 * Wave-7 accessors for [PuzzleEndlessHost], as extensions. Dash, room
 * mutators, key/cache, portals, saws, new foes, star coins and meta
 * upgrades all live in `puzzle/endless.rot`; these only report script
 * globals for HUD tooling, autopilot and tests.
 */

private fun PuzzleEndlessHost.wave7Long(name: String): Long = (global(name) as? RotValue.IntValue)?.value ?: 0L

public fun PuzzleEndlessHost.roomMutator(): Long = wave7Long("roomMutator")

public fun PuzzleEndlessHost.coins(): Long = wave7Long("coins")

public fun PuzzleEndlessHost.keyHeld(): Boolean = wave7Long("keyHeld") == 1L

public fun PuzzleEndlessHost.cachesOpened(): Long = wave7Long("cachesOpened")

public fun PuzzleEndlessHost.portalsUsed(): Long = wave7Long("portalsUsed")

public fun PuzzleEndlessHost.dashesUsed(): Long = wave7Long("dashesUsed")

public fun PuzzleEndlessHost.upgradesBought(): Long = wave7Long("upgradesBought")

public fun PuzzleEndlessHost.upgradeRank(kind: Int): Long =
    (call("upgradeRank", RotValue.IntValue(kind.toLong())) as? RotValue.IntValue)?.value ?: 0L

public fun PuzzleEndlessHost.splittersSlain(): Long = wave7Long("splittersSlain")

public fun PuzzleEndlessHost.dashersSlain(): Long = wave7Long("dashersSlain")

public fun PuzzleEndlessHost.snipersSlain(): Long = wave7Long("snipersSlain")

public fun PuzzleEndlessHost.sawHits(): Long = wave7Long("sawHits")

// --- Relics, elites, cursed rooms (wave 7, second half) ----------------------

public fun PuzzleEndlessHost.draftPending(): Boolean = wave7Long("draftPending") == 1L

public fun PuzzleEndlessHost.draftsTaken(): Long = wave7Long("draftsTaken")

public fun PuzzleEndlessHost.totalRelics(): Long = (call("totalRelics") as? RotValue.IntValue)?.value ?: 0L

public fun PuzzleEndlessHost.elitesSlain(): Long = wave7Long("elitesSlain")

public fun PuzzleEndlessHost.cursedRooms(): Long = wave7Long("cursedRooms")

public fun PuzzleEndlessHost.dailyMode(): Boolean = wave7Long("dailyMode") == 1L

public fun PuzzleEndlessHost.dailyBestRoom(): Long = wave7Long("dailyBestRoom")

public fun PuzzleEndlessHost.ghostRoom(): Long = wave7Long("ghostRoom")

public fun PuzzleEndlessHost.ghostBeatenRooms(): Long = wave7Long("ghostBeatenRooms")
