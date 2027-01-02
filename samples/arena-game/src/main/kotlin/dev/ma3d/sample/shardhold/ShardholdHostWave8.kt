@file:Suppress("TooManyFunctions") // one cohesive wave-8 host-accessor vocabulary file

package dev.ma3d.sample.shardhold

import dev.ma3d.rotlang.RotValue

/*
 * Wave-8 accessors for [ShardholdHost]. The Oathbound Spiral (map 3),
 * tower specializations, wave contracts, champion creeps and the
 * vault loan live in `shardhold/shardhold.rot`; these only report
 * script globals for HUD tooling and tests.
 */

public fun ShardholdHost.contractsDone(): Long = longGlobal("contractsDone")

public fun ShardholdHost.contractsFailed(): Long = longGlobal("contractsFailed")

public fun ShardholdHost.contractKind(): Long = longGlobal("contractKind")

public fun ShardholdHost.contractState(): Long = longGlobal("contractState")

public fun ShardholdHost.specsBought(): Long = longGlobal("specsBought")

public fun ShardholdHost.championsSlain(): Long = longGlobal("championsSlain")

public fun ShardholdHost.championsSpawned(): Long = longGlobal("championsSpawned")

public fun ShardholdHost.loanDebt(): Long = longGlobal("loanDebt")

public fun ShardholdHost.loansTaken(): Long = longGlobal("loansTaken")

public fun ShardholdHost.specializedTowers(): Long = (call("specializedTowers") as? RotValue.IntValue)?.value ?: 0L

public fun ShardholdHost.contractTitle(): String = (call("contractTitle") as? RotValue.StringValue)?.value ?: ""

public fun ShardholdHost.mapName(): String = (call("mapName") as? RotValue.StringValue)?.value ?: ""

public fun ShardholdHost.cycleTargetMode(): Boolean = (call("cycleTargetModeAtCursor") as? RotValue.BoolValue)?.value ?: false

public fun ShardholdHost.targetModeName(mode: Long): String =
    (call("targetModeName", RotValue.IntValue(mode)) as? RotValue.StringValue)?.value ?: ""
