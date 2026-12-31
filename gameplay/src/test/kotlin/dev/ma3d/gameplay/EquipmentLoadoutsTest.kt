package dev.ma3d.gameplay

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class EquipmentLoadoutsTest {
    private fun gems(): GemDatabase =
        GemDatabase(
            listOf(
                GemDef("ruby", GemColour.RED, listOf(GearAffix("strength", ModifierKind.FLAT, 5f))),
                GemDef("sapphire", GemColour.BLUE, listOf(GearAffix("intellect", ModifierKind.FLAT, 5f))),
                GemDef("prism", GemColour.PRISMATIC, listOf(GearAffix("luck", ModifierKind.FLAT, 3f))),
            ),
        )

    private fun sword(
        id: Long = 1,
        twoHanded: Boolean = false,
    ): GearInstance =
        GearInstance(
            instanceId = id,
            itemId = "sword",
            slot = EquipSlot.MAIN_HAND,
            baseStats = mapOf("damage" to 20f),
            affixes = listOf(GearAffix("strength", ModifierKind.FLAT, 4f)),
            socketColours = listOf(GemColour.RED, GemColour.BLUE),
            twoHanded = twoHanded,
        )

    @Test
    public fun socketingRespectsColoursAndPrismatic() {
        val gear = sword()
        val database = gems()
        assertEquals(0, gear.socketGem(database.get("ruby")))
        assertEquals(1, gear.socketGem(database.get("sapphire")))
        assertEquals(-1, gear.socketGem(database.get("prism")))
        assertEquals("ruby", gear.unsocketGem(0))
        assertEquals(0, gear.socketGem(database.get("prism")))
        assertEquals(2, gear.filledSockets)
    }

    @Test
    public fun brokenGearGrantsNoStatsUntilRepaired() {
        val gear = sword()
        gear.socketGem(gems().get("ruby"))
        assertTrue(gear.wear(1000))
        assertTrue(gear.isBroken)
        assertTrue(gear.effectiveAffixes(gems()).isEmpty())
        assertTrue(gear.effectiveBaseStats().isEmpty())
        assertTrue(gear.repairCost() > 0)
        assertEquals(100, gear.repair())
        assertFalse(gear.isBroken)
        assertEquals(2, gear.effectiveAffixes(gems()).size)
    }

    @Test
    public fun requirementsGateEquipping() {
        val gear =
            GearInstance(
                instanceId = 9,
                itemId = "dragonslayer",
                slot = EquipSlot.MAIN_HAND,
                requirements =
                    EquipRequirements(
                        level = 20,
                        attributes = mapOf("strength" to 50f),
                        classes = setOf("warrior"),
                    ),
            )
        val equipment = EquipmentSet()
        val rejected =
            equipment.equip(gear, characterLevel = 10, attributes = mapOf("strength" to 60f), characterClass = "warrior")
        assertIs<EquipResult.Rejected>(rejected)
        assertTrue(rejected.reasons.any { it.contains("level") })
        val accepted =
            equipment.equip(gear, characterLevel = 25, attributes = mapOf("strength" to 60f), characterClass = "warrior")
        assertIs<EquipResult.Equipped>(accepted)
        val again =
            equipment.equip(gear, characterLevel = 25, attributes = mapOf("strength" to 60f), characterClass = "warrior")
        assertIs<EquipResult.Rejected>(again)
    }

    @Test
    public fun twoHandedEvictsOffHandAndViceVersa() {
        val equipment = EquipmentSet()
        val shield =
            GearInstance(2, "shield", EquipSlot.OFF_HAND, baseStats = mapOf("armour" to 8f))
        equipment.equip(shield)
        val greatsword = sword(id = 3, twoHanded = true)
        val result = equipment.equip(greatsword)
        assertIs<EquipResult.Equipped>(result)
        assertEquals(shield, result.alsoUnequipped)
        assertNull(equipment.equipped(EquipSlot.OFF_HAND))
        val dagger = GearInstance(4, "dagger", EquipSlot.OFF_HAND)
        val second = equipment.equip(dagger)
        assertIs<EquipResult.Equipped>(second)
        assertEquals(greatsword, second.alsoUnequipped)
        assertNull(equipment.equipped(EquipSlot.MAIN_HAND))
    }

    @Test
    public fun aggregateStatsAppliesFlatThenPercent() {
        val equipment = EquipmentSet(gems())
        val helm =
            GearInstance(
                instanceId = 10,
                itemId = "helm",
                slot = EquipSlot.HEAD,
                baseStats = mapOf("strength" to 10f),
                affixes =
                    listOf(
                        GearAffix("strength", ModifierKind.PERCENT_ADD, 0.1f),
                        GearAffix("strength", ModifierKind.PERCENT_MULTIPLY, 0.1f),
                    ),
            )
        equipment.equip(helm)
        equipment.equip(sword())
        val stats = equipment.aggregateStats(mapOf("strength" to 100f))
        // (100 base + 10 helm + 4 sword) * 1.1 * 1.1 = 137.94
        assertEquals(137.94f, stats.getValue("strength"), 0.01f)
        assertEquals(20f, stats.getValue("damage"), 0.001f)
    }

    @Test
    public fun setBonusesActivateByPieceCount() {
        val registry =
            SetBonusRegistry(
                listOf(
                    SetBonusTier("ember", 2, listOf(GearAffix("fireResist", ModifierKind.FLAT, 10f))),
                    SetBonusTier("ember", 4, listOf(GearAffix("fireDamage", ModifierKind.FLAT, 25f))),
                ),
            )
        val equipment = EquipmentSet(setBonuses = registry)
        val slots = listOf(EquipSlot.HEAD, EquipSlot.CHEST, EquipSlot.LEGS, EquipSlot.FEET)
        for ((index, slot) in slots.withIndex()) {
            equipment.equip(GearInstance(100L + index, "ember$index", slot, setId = "ember"))
            if (index == 0) {
                assertTrue(registry.activeTiers(equipment.wornGear()).isEmpty())
                assertEquals(1, registry.piecesToNextTier("ember", equipment.wornGear()))
            }
            if (index == 1) {
                assertEquals(1, registry.activeTiers(equipment.wornGear()).size)
                assertEquals(10f, equipment.aggregateStats(emptyMap()).getValue("fireResist"))
            }
        }
        assertEquals(2, registry.activeTiers(equipment.wornGear()).size)
        assertEquals(25f, equipment.aggregateStats(emptyMap()).getValue("fireDamage"))
        assertNull(registry.piecesToNextTier("ember", equipment.wornGear()))
    }

    @Test
    public fun loadoutRoundTripAndMissingPieces() {
        val equipment = EquipmentSet()
        val blade = sword()
        val helm = GearInstance(20, "helm", EquipSlot.HEAD)
        equipment.equip(blade)
        equipment.equip(helm)
        val loadout = Loadout.capture("raid", equipment)
        equipment.unequipAll()
        val report = applyLoadout(loadout, equipment, listOf(blade))
        assertEquals(listOf(EquipSlot.MAIN_HAND), report.equipped)
        assertEquals(listOf(20L), report.missingInstanceIds)
        assertNotNull(equipment.equipped(EquipSlot.MAIN_HAND))
    }

    @Test
    public fun comparisonScoresUpgrades() {
        val database = gems()
        val current = sword(id = 1)
        val candidate =
            GearInstance(
                instanceId = 2,
                itemId = "axe",
                slot = EquipSlot.MAIN_HAND,
                baseStats = mapOf("damage" to 26f),
                affixes = listOf(GearAffix("strength", ModifierKind.FLAT, 6f)),
            )
        val comparison = GearScoring.compare(candidate, current, database)
        assertTrue(comparison.isUpgrade)
        assertEquals(6f, comparison.statDeltas.getValue("damage"))
        assertEquals(2f, comparison.statDeltas.getValue("strength"))
        assertTrue(comparison.describe().contains("+6 damage"))
        val downgrade = GearScoring.compare(current, candidate, database)
        assertFalse(downgrade.isUpgrade)
    }

    @Test
    public fun encumbranceTiersAndFactors() {
        assertEquals(EncumbranceTier.UNBURDENED, Encumbrance.tierFor(10f, 100f))
        assertEquals(EncumbranceTier.LIGHT, Encumbrance.tierFor(30f, 100f))
        assertEquals(EncumbranceTier.MEDIUM, Encumbrance.tierFor(60f, 100f))
        assertEquals(EncumbranceTier.HEAVY, Encumbrance.tierFor(80f, 100f))
        assertEquals(EncumbranceTier.OVERLOADED, Encumbrance.tierFor(120f, 100f))
        assertTrue(
            Encumbrance.speedFactor(EncumbranceTier.OVERLOADED) <
                Encumbrance.speedFactor(EncumbranceTier.HEAVY),
        )
        assertTrue(
            Encumbrance.staminaDrainFactor(EncumbranceTier.HEAVY) >
                Encumbrance.staminaDrainFactor(EncumbranceTier.LIGHT),
        )
    }

    @Test
    public fun generatorIsDeterministicAndRarityScaled() {
        val templates =
            listOf(
                AffixTemplate("strength", ModifierKind.FLAT, 1f, 10f),
                AffixTemplate("agility", ModifierKind.FLAT, 1f, 10f),
                AffixTemplate("critChance", ModifierKind.PERCENT_ADD, 0.01f, 0.08f),
                AffixTemplate("armour", ModifierKind.FLAT, 5f, 30f, slots = setOf(EquipSlot.CHEST)),
            )
        val generator = GearGenerator(templates)
        val first =
            generator.generate(DeterministicRng(7), 1, "blade", EquipSlot.MAIN_HAND, ItemRarity.EPIC, itemLevel = 20)
        val second =
            generator.generate(DeterministicRng(7), 1, "blade", EquipSlot.MAIN_HAND, ItemRarity.EPIC, itemLevel = 20)
        assertEquals(first.affixes, second.affixes)
        assertEquals(first.socketColours, second.socketColours)
        assertEquals(3, first.affixes.size)
        assertTrue(first.affixes.none { it.stat == "armour" })
        val common =
            generator.generate(DeterministicRng(7), 2, "stick", EquipSlot.MAIN_HAND, ItemRarity.COMMON)
        assertTrue(common.affixes.isEmpty())
        assertTrue(common.socketColours.isEmpty())
        // Affix stats are unique per item (drawn without replacement).
        repeat(50) { seed ->
            val gear =
                generator.generate(
                    DeterministicRng(seed.toLong()),
                    seed.toLong(),
                    "x",
                    EquipSlot.CHEST,
                    ItemRarity.LEGENDARY,
                    itemLevel = 30,
                )
            assertEquals(
                gear.affixes.size,
                gear.affixes
                    .map { it.stat }
                    .distinct()
                    .size,
            )
        }
    }

    @Test
    public fun applyToStatBlockReplacesModifiers() {
        val equipment = EquipmentSet()
        equipment.equip(sword())
        val block = StatBlock()
        block.define("strength", 10f)
        equipment.applyToStatBlock(block)
        assertEquals(14f, block.value("strength"), 0.001f)
        equipment.unequipAll()
        equipment.applyToStatBlock(block)
        assertEquals(10f, block.value("strength"), 0.001f)
    }
}
