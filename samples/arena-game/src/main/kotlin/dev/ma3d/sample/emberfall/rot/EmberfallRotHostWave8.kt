@file:Suppress("TooManyFunctions") // one cohesive wave-8 host-accessor vocabulary file

package dev.ma3d.sample.emberfall.rot

import dev.ma3d.rotlang.RotValue

/*
 * Wave-8 accessors for [EmberfallRotHost], as extensions like the
 * wave-6/7 ones. Act III — oaths, the shard forge, set bonuses, night
 * contracts, ember rifts, the Emberlord's echo ladder and companion
 * bond quests — lives in `emberfall.rot`; these only report script
 * globals for HUD tooling, autopilot and tests. No gameplay decision
 * is made on this side of the host boundary.
 */

private fun EmberfallRotHost.wave8Long(name: String): Long = (global(name) as? RotValue.IntValue)?.value ?: 0L

private fun EmberfallRotHost.wave8CallLong(
    name: String,
    vararg args: RotValue,
): Long = (call(name, *args) as? RotValue.IntValue)?.value ?: 0L

private fun EmberfallRotHost.wave8CallText(
    name: String,
    vararg args: RotValue,
): String = (call(name, *args) as? RotValue.StringValue)?.value ?: ""

// --- oaths ---------------------------------------------------------------------

public fun EmberfallRotHost.oath(): Long = wave8Long("oath")

public fun EmberfallRotHost.oathsSworn(): Long = wave8Long("oathsSworn")

public fun EmberfallRotHost.oathKills(): Long = wave8Long("oathKills")

public fun EmberfallRotHost.oathName(index: Long): String = wave8CallText("oathName", RotValue.IntValue(index))

public fun EmberfallRotHost.swearOath(index: Long): Boolean =
    (call("swearOath", RotValue.IntValue(index)) as? RotValue.BoolValue)?.value ?: false

// --- forge and set bonuses -------------------------------------------------------

public fun EmberfallRotHost.forgeWeapon(): Long = wave8Long("forgeWeapon")

public fun EmberfallRotHost.forgeArmor(): Long = wave8Long("forgeArmor")

public fun EmberfallRotHost.forgeTrinket(): Long = wave8Long("forgeTrinket")

public fun EmberfallRotHost.forgeCount(): Long = wave8Long("forgeCount")

public fun EmberfallRotHost.setBonusTier(): Long = wave8CallLong("setBonusTier")

public fun EmberfallRotHost.forgeEquipped(slot: Long): Boolean =
    (call("forgeEquipped", RotValue.IntValue(slot)) as? RotValue.BoolValue)?.value ?: false

// --- night contracts ---------------------------------------------------------------

public fun EmberfallRotHost.contractKind(): Long = wave8Long("contractKind")

public fun EmberfallRotHost.contractTarget(): Long = wave8Long("contractTarget")

public fun EmberfallRotHost.contractProgress(): Long = wave8Long("contractProgress")

public fun EmberfallRotHost.contractState(): Long = wave8Long("contractState")

public fun EmberfallRotHost.contractsDone(): Long = wave8Long("contractsDone")

public fun EmberfallRotHost.contractsFailed(): Long = wave8Long("contractsFailed")

public fun EmberfallRotHost.contractTitle(): String = wave8CallText("contractTitle")

// --- ember rifts ---------------------------------------------------------------------

public fun EmberfallRotHost.riftState(): Long = wave8Long("riftState")

public fun EmberfallRotHost.riftsOpened(): Long = wave8Long("riftsOpened")

public fun EmberfallRotHost.riftsClosed(): Long = wave8Long("riftsClosed")

public fun EmberfallRotHost.riftQuota(): Long = wave8Long("riftQuota")

public fun EmberfallRotHost.riftKilled(): Long = wave8Long("riftKilled")

// --- Emberlord echo ladder -------------------------------------------------------------

public fun EmberfallRotHost.echoTier(): Long = wave8Long("echoTier")

public fun EmberfallRotHost.echoActive(): Boolean = wave8Long("echoActive") == 1L

public fun EmberfallRotHost.echoesSlain(): Long = wave8Long("echoesSlain")

public fun EmberfallRotHost.echoBestTier(): Long = wave8Long("echoBestTier")

public fun EmberfallRotHost.callEcho(): Boolean = (call("callEcho") as? RotValue.BoolValue)?.value ?: false

// --- companion bond -----------------------------------------------------------------------

public fun EmberfallRotHost.bondQuestsDone(): Long = wave8Long("bondQuestsDone")

public fun EmberfallRotHost.bondProgress(): Long = wave8Long("bondProgress")

public fun EmberfallRotHost.bondLine(): String = wave8CallText("bondLine")

// --- affix reroll --------------------------------------------------------------------------

public fun EmberfallRotHost.rerollsDone(): Long = wave8Long("rerollsDone")

public fun EmberfallRotHost.rerollAffix(slot: Long): Boolean =
    (call("rerollAffix", RotValue.IntValue(slot)) as? RotValue.BoolValue)?.value ?: false
