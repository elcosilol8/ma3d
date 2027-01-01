@file:Suppress("TooManyFunctions") // one cohesive wave-7 host-accessor vocabulary file

package dev.ma3d.sample.emberfall.rot

import dev.ma3d.rotlang.RotValue

/*
 * Wave-7 accessors for [EmberfallRotHost], as extensions like the
 * wave-6 ones. The difficulty director, procedural wings, gear and
 * satchel, factions, night mutators, elite affixes and the journal all
 * live in `emberfall.rot` — they are the legacy Kotlin edition's
 * systems, migrated; that edition no longer exists. These only report
 * script globals for HUD tooling, autopilot and tests.
 */

private fun EmberfallRotHost.wave7Long(name: String): Long = (global(name) as? RotValue.IntValue)?.value ?: 0L

private fun EmberfallRotHost.wave7Double(name: String): Double = (global(name) as? RotValue.FloatValue)?.value ?: 0.0

// --- difficulty director -----------------------------------------------------

public fun EmberfallRotHost.directorPhase(): Long = wave7Long("directorPhase")

public fun EmberfallRotHost.directorStress(): Double = wave7Double("directorStress")

public fun EmberfallRotHost.directorMercies(): Long = wave7Long("directorMercies")

public fun EmberfallRotHost.directorPressures(): Long = wave7Long("directorPressures")

public fun EmberfallRotHost.directorEvents(): Long = wave7Long("directorEvents")

// --- procedural wing + night mutator ------------------------------------------

public fun EmberfallRotHost.wingIndex(): Long = wave7Long("wingIndex")

public fun EmberfallRotHost.mutator(): Long = wave7Long("mutator")

public fun EmberfallRotHost.mutatorsSeen(): Long = wave7Long("mutatorsSeen")

// --- gear and satchel ----------------------------------------------------------

public fun EmberfallRotHost.gearWeapon(): Long = wave7Long("gearWeapon")

public fun EmberfallRotHost.gearArmor(): Long = wave7Long("gearArmor")

public fun EmberfallRotHost.gearTrinket(): Long = wave7Long("gearTrinket")

public fun EmberfallRotHost.gearFound(): Long = wave7Long("gearFound")

public fun EmberfallRotHost.gearSalvaged(): Long = wave7Long("gearSalvaged")

public fun EmberfallRotHost.bestGearRarity(): Long = wave7Long("bestGearRarity")

public fun EmberfallRotHost.satchelCount(): Long = (call("satchelCount") as? RotValue.IntValue)?.value ?: 0L

// --- factions ------------------------------------------------------------------

public fun EmberfallRotHost.repVillage(): Long = wave7Long("repVillage")

public fun EmberfallRotHost.repWardens(): Long = wave7Long("repWardens")

public fun EmberfallRotHost.repAshCourt(): Long = wave7Long("repAshCourt")

public fun EmberfallRotHost.factionBlessings(): Long = wave7Long("factionBlessings")

// --- elites and journal --------------------------------------------------------

public fun EmberfallRotHost.elitesSlain(): Long = wave7Long("elitesSlain")

public fun EmberfallRotHost.elitesSpawned(): Long = wave7Long("elitesSpawned")

public fun EmberfallRotHost.journalUnlocked(): Long = wave7Long("journalUnlocked")

public fun EmberfallRotHost.nightsSurvivedTotal(): Long = wave7Long("nightsSurvivedTotal")

// --- Act 2: Ashen Deep, relics, ultimate, companion, caravans ----------------

public fun EmberfallRotHost.act(): Long = wave7Long("act")

public fun EmberfallRotHost.ngPlus(): Long = wave7Long("ngPlus")

public fun EmberfallRotHost.relicsFound(): Long = wave7Long("relicsFound")

public fun EmberfallRotHost.ashTouchedSlain(): Long = wave7Long("ashTouchedSlain")

public fun EmberfallRotHost.ultCharge(): Double = wave7Double("ultCharge")

public fun EmberfallRotHost.ultUsed(): Long = wave7Long("ultUsed")

public fun EmberfallRotHost.companionLevel(): Long = wave7Long("companionLevel")

public fun EmberfallRotHost.caravansHelped(): Long = wave7Long("caravansHelped")

public fun EmberfallRotHost.transmutations(): Long = wave7Long("transmutations")
