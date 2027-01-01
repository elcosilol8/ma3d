@file:Suppress("TooManyFunctions") // one cohesive wave-7 host-accessor vocabulary file

package dev.ma3d.sample.rotfall

import dev.ma3d.rotlang.RotValue

/*
 * Wave-7 accessors for [RotfallHost], as extensions. Combo, cores,
 * upgrade drafts, wave mutators, elites, dasher/splitter foes, shield
 * and bomb pickups, achievements and EN/ES all live in
 * `rotfall/game.rot`; these only report script globals and expose the
 * script call entry point tests use, like Emberfall's shell.
 */

private fun RotfallHost.wave7Long(name: String): Long = (global(name) as? RotValue.IntValue)?.value ?: 0L

/** Raw script global, or null when unknown. */
public fun RotfallHost.global(name: String): RotValue? =
    // The module is private to the shell; globals ride the summary and
    // the typed accessors below, so this stays a thin documented seam.
    summaryGlobal(name)

/** Writes a mutable script global (tooling/tests; gameplay never does). */
public fun RotfallHost.setGlobal(
    name: String,
    value: RotValue,
): Boolean = writeGlobal(name, value)

/** Calls a script function by name (tooling/tests). */
public fun RotfallHost.call(
    name: String,
    vararg args: RotValue,
): RotValue = callScript(name, *args)

/** One-line script summary (scene, wave, combo, cores, mutator). */
public fun RotfallHost.summary(): String = (callScript("summary") as? RotValue.StringValue)?.value ?: ""

public fun RotfallHost.combo(): Long = wave7Long("combo")

public fun RotfallHost.bestCombo(): Long = wave7Long("bestCombo")

public fun RotfallHost.cores(): Long = wave7Long("cores")

public fun RotfallHost.draftPending(): Boolean = wave7Long("draftPending") == 1L

public fun RotfallHost.draftsTaken(): Long = wave7Long("draftsTaken")

public fun RotfallHost.waveMutator(): Long = wave7Long("waveMutator")

public fun RotfallHost.elitesSlain(): Long = wave7Long("elitesSlain")

public fun RotfallHost.splittersSlain(): Long = wave7Long("splittersSlain")

public fun RotfallHost.shieldCharges(): Long = wave7Long("shieldCharges")

public fun RotfallHost.achievementsUnlocked(): Long = wave7Long("achievementsUnlocked")

public fun RotfallHost.language(): Long = wave7Long("language")

public fun RotfallHost.upgrades(): Long = wave7Long("upDamage") + wave7Long("upSpeed") + wave7Long("upHealth")

// --- Game modes (wave 7, second half) ----------------------------------------

public fun RotfallHost.gameMode(): Long = wave7Long("gameMode")
