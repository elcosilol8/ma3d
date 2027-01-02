@file:Suppress("TooManyFunctions") // one cohesive wave-9 host-accessor vocabulary file

package dev.ma3d.sample.emberfall.rot

import dev.ma3d.rotlang.RotValue

/*
 * Wave-9 accessors for [EmberfallRotHost], as extensions like the
 * wave-6/7/8 ones. Act IV — the Ashen Court, its six edicts, favour
 * and rank, champion duels, the third-night siege, greater relics
 * and the tithe — lives in `emberfall.rot`; these only report script
 * globals for HUD tooling, autopilot and tests. No gameplay decision
 * is made on this side of the host boundary.
 */

private fun EmberfallRotHost.wave9Long(name: String): Long = (global(name) as? RotValue.IntValue)?.value ?: 0L

private fun EmberfallRotHost.wave9CallLong(
    name: String,
    vararg args: RotValue,
): Long = (call(name, *args) as? RotValue.IntValue)?.value ?: 0L

private fun EmberfallRotHost.wave9CallText(
    name: String,
    vararg args: RotValue,
): String = (call(name, *args) as? RotValue.StringValue)?.value ?: ""

private fun EmberfallRotHost.wave9CallBool(
    name: String,
    vararg args: RotValue,
): Boolean = (call(name, *args) as? RotValue.BoolValue)?.value ?: false

// --- the Court -----------------------------------------------------------------

public fun EmberfallRotHost.courtState(): Long = wave9Long("courtState")

public fun EmberfallRotHost.courtFavor(): Long = wave9Long("courtFavor")

public fun EmberfallRotHost.courtRank(): Long = wave9CallLong("courtRank")

public fun EmberfallRotHost.courtRankName(rank: Long): String = wave9CallText("courtRankName", RotValue.IntValue(rank))

public fun EmberfallRotHost.act4Unlocked(): Boolean = wave9CallBool("act4Unlocked")

public fun EmberfallRotHost.act4Name(): String = wave9CallText("act4Name")

public fun EmberfallRotHost.courtLine(): String = wave9CallText("courtLine")

public fun EmberfallRotHost.openAct4(): Boolean = wave9CallBool("openAct4")

public fun EmberfallRotHost.defyCourt(): Boolean = wave9CallBool("defyCourt")

public fun EmberfallRotHost.courtNights(): Long = wave9Long("courtNights")

// --- edicts ----------------------------------------------------------------------

public fun EmberfallRotHost.courtEdict(): Long = wave9Long("courtEdict")

public fun EmberfallRotHost.edictsIssued(): Long = wave9Long("edictsIssued")

public fun EmberfallRotHost.edictName(index: Long): String = wave9CallText("edictName", RotValue.IntValue(index))

public fun EmberfallRotHost.edictFavour(index: Long): String = wave9CallText("edictFavour", RotValue.IntValue(index))

public fun EmberfallRotHost.edictPrice(index: Long): String = wave9CallText("edictPrice", RotValue.IntValue(index))

public fun EmberfallRotHost.issueEdict(index: Long): Boolean = wave9CallBool("issueEdict", RotValue.IntValue(index))

public fun EmberfallRotHost.courtTaxesPaid(): Long = wave9Long("courtTaxesPaid")

public fun EmberfallRotHost.courtTaxGold(): Long = wave9Long("courtTaxGold")

// --- duels and siege ---------------------------------------------------------------

public fun EmberfallRotHost.duelState(): Long = wave9Long("duelState")

public fun EmberfallRotHost.courtDuelsWon(): Long = wave9Long("courtDuelsWon")

public fun EmberfallRotHost.courtDuelsLost(): Long = wave9Long("courtDuelsLost")

public fun EmberfallRotHost.callDuel(): Boolean = wave9CallBool("callDuel")

public fun EmberfallRotHost.duelChampionName(index: Long): String = wave9CallText("duelChampionName", RotValue.IntValue(index))

public fun EmberfallRotHost.siegeState(): Long = wave9Long("siegeState")

public fun EmberfallRotHost.siegesSurvived(): Long = wave9Long("siegesSurvived")

public fun EmberfallRotHost.siegeQuota(): Long = wave9Long("siegeQuota")

public fun EmberfallRotHost.siegeKills(): Long = wave9Long("siegeKills")

// --- greater relics ------------------------------------------------------------------

public fun EmberfallRotHost.greaterRelics(): Long = wave9Long("greaterRelics")

public fun EmberfallRotHost.greaterRelicMask(): Long = wave9Long("greaterRelicMask")

public fun EmberfallRotHost.greaterRelicName(index: Long): String = wave9CallText("greaterRelicName", RotValue.IntValue(index))

public fun EmberfallRotHost.hasGreaterRelic(index: Long): Boolean = wave9CallBool("hasGreaterRelic", RotValue.IntValue(index))

public fun EmberfallRotHost.forgeGreaterRelic(index: Long): Boolean = wave9CallBool("forgeGreaterRelic", RotValue.IntValue(index))
