@file:Suppress("TooManyFunctions") // one cohesive wave-9 host-accessor vocabulary file

package dev.ma3d.sample.rotfall

import dev.ma3d.rotlang.RotValue

/*
 * Wave-9 accessors for [RotfallHost]. Court banners, sky mines and
 * edicts live in `rotfall/game.rot`; these only report script
 * globals for HUD tooling and tests.
 */

private fun RotfallHost.wave9Long(name: String): Long = (global(name) as? RotValue.IntValue)?.value ?: 0L

public fun RotfallHost.courtFavor(): Long = wave9Long("courtFavor")

public fun RotfallHost.courtEdict(): Long = wave9Long("courtEdict")

public fun RotfallHost.edictsIssued(): Long = wave9Long("edictsIssued")

public fun RotfallHost.bannersCaptured(): Long = wave9Long("bannersCaptured")

public fun RotfallHost.minesDefused(): Long = wave9Long("minesDefused")

public fun RotfallHost.minesHit(): Long = wave9Long("minesHit")

public fun RotfallHost.edictName(index: Long): String = (call("edictName", RotValue.IntValue(index)) as? RotValue.StringValue)?.value ?: ""

public fun RotfallHost.issueEdict(index: Long): Boolean =
    (call("issueEdict", RotValue.IntValue(index)) as? RotValue.BoolValue)?.value ?: false

public fun RotfallHost.courtLine(): String = (call("courtLine") as? RotValue.StringValue)?.value ?: ""
