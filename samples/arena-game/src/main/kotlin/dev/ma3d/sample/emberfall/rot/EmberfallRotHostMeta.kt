package dev.ma3d.sample.emberfall.rot

import dev.ma3d.rotlang.RotValue

/*
 * Wave-6 meta accessors for [EmberfallRotHost] (bounties, achievements,
 * weather, companion, settings, script calls), as extensions so the
 * shell class stays focused on hosting. All state lives in
 * `emberfall.rot`; these only report script globals.
 */

private fun EmberfallRotHost.wave6Long(name: String): Long = (global(name) as? RotValue.IntValue)?.value ?: 0L

public fun EmberfallRotHost.bountyKind(): Long = wave6Long("bountyKind")

public fun EmberfallRotHost.bountyProgress(): Long = wave6Long("bountyProgress")

public fun EmberfallRotHost.bountyState(): Long = wave6Long("bountyState")

public fun EmberfallRotHost.bountiesDone(): Long = wave6Long("bountiesDone")

public fun EmberfallRotHost.achievementsUnlocked(): Long = wave6Long("achievementsUnlocked")

public fun EmberfallRotHost.companionZaps(): Long = wave6Long("companionZaps")

public fun EmberfallRotHost.language(): Long = wave6Long("language")

public fun EmberfallRotHost.migratedFromVersion(): Long = wave6Long("migratedFromVersion")

/**
 * Calls a script function by name. Tooling/test entry point (spawn a
 * foe by name, buy a talent, force weather); gameplay never needs it
 * because input frames already drive everything.
 */
public fun EmberfallRotHost.call(
    name: String,
    vararg args: RotValue,
): RotValue = callScript(name, *args)
