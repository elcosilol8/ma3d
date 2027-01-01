@file:Suppress("TooManyFunctions") // one cohesive wave-7 host-accessor vocabulary file

package dev.ma3d.sample.shardhold

import dev.ma3d.rotlang.RotValue

/**
 * Wave-7 accessors for Shardhold: read-only reports of script globals.
 * All gameplay decisions stay in `shardhold/shardhold.rot`.
 */
public fun ShardholdHost.gold(): Long = longGlobal("gold")

public fun ShardholdHost.lives(): Long = longGlobal("lives")

public fun ShardholdHost.wave(): Long = longGlobal("wave")

public fun ShardholdHost.score(): Long = longGlobal("score")

public fun ShardholdHost.creepsKilled(): Long = longGlobal("creepsKilled")

public fun ShardholdHost.creepsLeaked(): Long = longGlobal("creepsLeaked")

public fun ShardholdHost.towersBuilt(): Long = longGlobal("towersBuilt")

public fun ShardholdHost.wardensSlain(): Long = longGlobal("wardensSlain")

public fun ShardholdHost.achievementsDone(): Long = longGlobal("achievementsDone")

public fun ShardholdHost.migratedFromVersion(): Long = longGlobal("migratedFromVersion")

public fun ShardholdHost.towersAlive(): Int = host.entities.count("tower")

public fun ShardholdHost.creepsAlive(): Int = host.entities.count("creep")

/** Moves the build cursor (tooling/test equivalent of arrow keys). */
public fun ShardholdHost.moveCursor(
    col: Int,
    row: Int,
) {
    setGlobal("cursorCol", RotValue.IntValue(col.toLong()))
    setGlobal("cursorRow", RotValue.IntValue(row.toLong()))
}

/** Builds tower kind [kindIndex] (0 arrow, 1 cannon, 2 frost, 3 arcane). */
public fun ShardholdHost.buildTower(kindIndex: Int): Boolean =
    (call("buildTower", RotValue.IntValue(kindIndex.toLong())) as? RotValue.BoolValue)
        ?.value ?: false

public fun ShardholdHost.mapIndex(): Long = longGlobal("mapIndex")

public fun ShardholdHost.meteorsCalled(): Long = longGlobal("meteorsCalled")

public fun ShardholdHost.waveMutator(forWave: Int): Long =
    (
        callScript("waveMutator", RotValue.IntValue(forWave.toLong()))
            as? RotValue.IntValue
    )?.value ?: 0L

public fun ShardholdHost.endlessTier(forWave: Int): Long =
    (
        callScript("endlessTier", RotValue.IntValue(forWave.toLong()))
            as? RotValue.IntValue
    )?.value ?: 0L

public fun ShardholdHost.synergyAtCursor(): Double {
    val towerId =
        (
            callScript(
                "towerAt",
                RotValue.IntValue(longGlobal("cursorCol")),
                RotValue.IntValue(longGlobal("cursorRow")),
            )
                as? RotValue.IntValue
        )?.value ?: -1L
    if (towerId < 0) return 0.0
    return (
        callScript("synergyMultiplier", RotValue.IntValue(towerId))
            as? RotValue.FloatValue
    )?.value ?: 0.0
}
