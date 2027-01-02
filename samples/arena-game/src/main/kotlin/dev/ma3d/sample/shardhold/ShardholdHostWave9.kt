@file:Suppress("TooManyFunctions") // one cohesive wave-9 host-accessor vocabulary file

package dev.ma3d.sample.shardhold

import dev.ma3d.rotlang.RotValue

/*
 * Wave-9 accessors for [ShardholdHost]. Court edicts, the siege
 * wave and crown forging live in `shardhold/shardhold.rot`; these
 * only report script globals for HUD tooling and tests.
 */

public fun ShardholdHost.courtFavor(): Long = longGlobal("courtFavor")

public fun ShardholdHost.courtEdict(): Long = longGlobal("courtEdict")

public fun ShardholdHost.edictsIssued(): Long = longGlobal("edictsIssued")

public fun ShardholdHost.crownShards(): Long = longGlobal("crownShards")

public fun ShardholdHost.crownLevel(): Long = longGlobal("crownLevel")

public fun ShardholdHost.siegesSurvived(): Long = longGlobal("siegesSurvived")

public fun ShardholdHost.siegeState(): Long = longGlobal("siegeState")

public fun ShardholdHost.edictName(index: Long): String =
    (call("edictName", RotValue.IntValue(index)) as? RotValue.StringValue)?.value ?: ""

public fun ShardholdHost.issueEdict(index: Long): Boolean =
    (call("issueEdict", RotValue.IntValue(index)) as? RotValue.BoolValue)?.value ?: false

public fun ShardholdHost.forgeCrown(): Boolean = (call("forgeCrown") as? RotValue.BoolValue)?.value ?: false

public fun ShardholdHost.courtLine(): String = (call("courtLine") as? RotValue.StringValue)?.value ?: ""

public fun ShardholdHost.courtTaxGold(): Long = longGlobal("courtTaxGold")
