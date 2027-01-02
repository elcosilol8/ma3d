@file:Suppress("TooManyFunctions") // one cohesive wave-8 host-accessor vocabulary file

package dev.ma3d.sample.rotfall

import dev.ma3d.rotlang.RotValue

/*
 * Wave-8 accessors for [RotfallHost]. Wave contracts, arena pylons
 * and weapon mods live in `rotfall/game.rot`; these only report
 * script globals for HUD tooling and tests.
 */

private fun RotfallHost.wave8Long(name: String): Long = (global(name) as? RotValue.IntValue)?.value ?: 0L

public fun RotfallHost.contractsDone(): Long = wave8Long("contractsDone")

public fun RotfallHost.contractsFailed(): Long = wave8Long("contractsFailed")

public fun RotfallHost.contractKind(): Long = wave8Long("contractKind")

public fun RotfallHost.contractState(): Long = wave8Long("contractState")

public fun RotfallHost.contractProgress(): Long = wave8Long("contractProgress")

public fun RotfallHost.pylonsCaptured(): Long = wave8Long("pylonsCaptured")

public fun RotfallHost.activePylon(): Long = wave8Long("activePylon")

public fun RotfallHost.modPierce(): Long = wave8Long("modPierce")

public fun RotfallHost.modNova(): Long = wave8Long("modNova")

public fun RotfallHost.modMagnet(): Long = wave8Long("modMagnet")

public fun RotfallHost.modsBought(): Long = wave8Long("modsBought")

public fun RotfallHost.contractTitle(): String = (call("contractTitle") as? RotValue.StringValue)?.value ?: ""

public fun RotfallHost.buyMod(kind: Long): Boolean = (call("buyMod", RotValue.IntValue(kind)) as? RotValue.BoolValue)?.value ?: false

public fun RotfallHost.overchargesEarned(): Long = wave8Long("overchargesEarned")

public fun RotfallHost.pylonMask(): Long = wave8Long("pylonMask")
