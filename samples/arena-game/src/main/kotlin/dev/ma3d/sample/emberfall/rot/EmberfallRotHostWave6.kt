package dev.ma3d.sample.emberfall.rot

import dev.ma3d.rotlang.RotValue

/*
 * Wave-6 accessors for [EmberfallRotHost], as extensions so the shell
 * class stays focused on hosting. Talents/crafting/bounties/
 * achievements/weather/companion/settings all live in `emberfall.rot`;
 * these only report script globals for HUD tooling, autopilot and tests.
 */

private fun EmberfallRotHost.wave6Long(name: String): Long = (global(name) as? RotValue.IntValue)?.value ?: 0L

// Wave-6 systems (talents/crafting/bounties/achievements/weather/
// companion/settings) live in the script like everything else; the
// shell only reports them for HUD tooling, autopilot and tests.

public fun EmberfallRotHost.talentPoints(): Long = wave6Long("talentPoints")

public fun EmberfallRotHost.talentRanks(): Long =
    listOf(
        "tEmberEdge",
        "tEmberHeart",
        "tEmberNova",
        "tWardSkin",
        "tWardAegis",
        "tWardPhoenix",
        "tFlowBoots",
        "tFlowWell",
        "tFlowEcho",
    ).sumOf { wave6Long(it) }

public fun EmberfallRotHost.talentRank(node: Int): Long =
    wave6Long(
        when (node) {
            1 -> "tEmberEdge"
            2 -> "tEmberHeart"
            3 -> "tEmberNova"
            4 -> "tWardSkin"
            5 -> "tWardAegis"
            6 -> "tWardPhoenix"
            7 -> "tFlowBoots"
            8 -> "tFlowWell"
            else -> "tFlowEcho"
        },
    )

public fun EmberfallRotHost.shield(player: Int): Double =
    (global(if (player == 1) "shield1" else "shield2") as? RotValue.FloatValue)?.value ?: 0.0

public fun EmberfallRotHost.elixir(kind: Int): Long =
    wave6Long(
        when (kind) {
            1 -> "elixirMight"
            2 -> "elixirGuard"
            else -> "elixirSwift"
        },
    )

public fun EmberfallRotHost.runeRank(kind: Int): Long =
    wave6Long(
        when (kind) {
            1 -> "runeFlame"
            2 -> "runeFrost"
            else -> "runeStone"
        },
    )
