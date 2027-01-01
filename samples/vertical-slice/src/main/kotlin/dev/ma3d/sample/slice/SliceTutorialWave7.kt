package dev.ma3d.sample.slice

/**
 * Wave 7 accessors for the vertical slice: boss waves, the gold shop,
 * dash and achievements all live in `scripts/game.rot` (chapter 6);
 * Kotlin only reports the script globals, like the wave-6 accessors
 * in the other samples.
 */
public fun SliceTutorial.bossesSlain(): Long = longGlobal("bossesSlain")

public fun SliceTutorial.bossPhase(): Long = longGlobal("bossPhase")

public fun SliceTutorial.gold(): Long = longGlobal("gold")

public fun SliceTutorial.potions(): Long = longGlobal("potions")

public fun SliceTutorial.shopPurchases(): Long = longGlobal("shopPurchases")

public fun SliceTutorial.dashesUsed(): Long = longGlobal("dashesUsed")

public fun SliceTutorial.achievementsDone(): Long = longGlobal("achievementsDone")

public fun SliceTutorial.shieldCharges(): Long = longGlobal("shieldCharges")
