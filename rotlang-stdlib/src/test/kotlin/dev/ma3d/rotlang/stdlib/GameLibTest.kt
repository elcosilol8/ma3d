package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class GameLibTest {
    @Test
    public fun damageFalloffCurve() {
        assertEquals(1.0, RotGame.damageFalloff(5.0, 10.0, 30.0, 0.25), 1e-9)
        assertEquals(0.625, RotGame.damageFalloff(20.0, 10.0, 30.0, 0.25), 1e-9)
        assertEquals(0.25, RotGame.damageFalloff(100.0, 10.0, 30.0, 0.25), 1e-9)
        // Degenerate ranges stay total instead of NaN.
        assertEquals(0.5, RotGame.damageFalloff(10.0, 10.0, 10.0, 0.5), 1e-9)
    }

    @Test
    public fun armorMitigationDiminishingReturns() {
        assertEquals(1.0, RotGame.armorMitigation(0.0, 100.0), 1e-9)
        assertEquals(0.5, RotGame.armorMitigation(100.0, 100.0), 1e-9)
        assertTrue(RotGame.armorMitigation(10_000.0, 100.0) > 0.0)
        assertEquals(25.0, RotGame.mitigatedDamage(50.0, 100.0, 100.0), 1e-9)
    }

    @Test
    public fun xpCurveRoundTrips() {
        assertEquals(100.0, RotGame.xpForLevel(1.0, 100.0, 1.5), 1e-9)
        assertEquals(150.0, RotGame.xpForLevel(2.0, 100.0, 1.5), 1e-9)
        val total = RotGame.totalXpForLevel(5.0, 100.0, 1.5)
        assertEquals(5.0, RotGame.levelForXp(total, 100.0, 1.5, 20.0), 1e-9)
        assertEquals(4.0, RotGame.levelForXp(total - 1.0, 100.0, 1.5, 20.0), 1e-9)
        assertEquals(1.0, RotGame.levelForXp(0.0, 100.0, 1.5, 20.0), 1e-9)
        assertEquals(3.0, RotGame.levelForXp(1e9, 100.0, 1.5, 3.0), 1e-9)
    }

    @Test
    public fun critComboCooldownThreat() {
        assertEquals(125.0, RotGame.expectedCritDamage(100.0, 0.25, 2.0), 1e-9)
        assertEquals(1.0, RotGame.comboMultiplier(1.0, 0.1, 2.0), 1e-9)
        assertEquals(1.5, RotGame.comboMultiplier(6.0, 0.1, 2.0), 1e-9)
        assertEquals(2.0, RotGame.comboMultiplier(100.0, 0.1, 2.0), 1e-9)
        assertEquals(0.5, RotGame.cooldownFraction(30.0, 60.0), 1e-9)
        assertEquals(1.0, RotGame.cooldownFraction(30.0, 0.0), 1e-9)
        assertTrue(
            RotGame.threatScore(50.0, 1.0, 0.2) > RotGame.threatScore(50.0, 0.0, 1.0),
        )
    }

    @Test
    public fun waveBudgetRegenKnockback() {
        assertEquals(10.0, RotGame.waveBudget(1.0, 10.0, 2.0, 5.0, 8.0, 100.0), 1e-9)
        assertEquals(26.0, RotGame.waveBudget(5.0, 10.0, 2.0, 5.0, 8.0, 100.0), 1e-9)
        assertEquals(30.0, RotGame.waveBudget(50.0, 10.0, 2.0, 5.0, 8.0, 30.0), 1e-9)
        assertEquals(0.0, RotGame.regenAmount(100.0, 0.1, 1.0 / 60.0, 10.0, 60.0), 1e-9)
        assertTrue(RotGame.regenAmount(100.0, 0.1, 1.0 / 60.0, 120.0, 60.0) > 0.0)
        assertTrue(RotGame.knockbackImpulse(100.0, 4.0, 10.0) <= 10.0)
        assertTrue(
            RotGame.knockbackImpulse(10.0, 1.0, 100.0) >
                RotGame.knockbackImpulse(10.0, 9.0, 100.0),
        )
    }

    @Test
    public fun weightedPickAndCurveSample() {
        val weights = listOf(1.0, 3.0)
        assertEquals(0, RotGame.weightedPickIndex(weights, 0.1))
        assertEquals(1, RotGame.weightedPickIndex(weights, 0.5))
        assertEquals(1, RotGame.weightedPickIndex(weights, 0.999))
        assertEquals(0, RotGame.weightedPickIndex(listOf(0.0, 0.0), 0.5))
        val curve = listOf(0.0, 0.0, 10.0, 100.0, 20.0, 50.0)
        assertEquals(0.0, RotGame.curveSample(curve, -5.0), 1e-9)
        assertEquals(50.0, RotGame.curveSample(curve, 5.0), 1e-9)
        assertEquals(75.0, RotGame.curveSample(curve, 15.0), 1e-9)
        assertEquals(50.0, RotGame.curveSample(curve, 99.0), 1e-9)
    }

    @Test
    public fun registeredInStdlibCatalogAndCallable() {
        val catalog = RotlangStdlib.catalog()
        val gameFunctions = catalog.filter { it.category == "game" }
        assertTrue(gameFunctions.size >= 17, "game functions: ${gameFunctions.size}")
        assertEquals(catalog.size, catalog.map { it.name }.distinct().size)

        val registry = HostRegistry()
        RotlangStdlib.registerAll(registry)
        val falloff =
            registry.call(
                "damageFalloff",
                listOf(
                    RotValue.FloatValue(20.0),
                    RotValue.FloatValue(10.0),
                    RotValue.FloatValue(30.0),
                    RotValue.FloatValue(0.25),
                ),
            )
        assertTrue(falloff is dev.ma3d.rotlang.HostResult.Ok)
        val value = (falloff as dev.ma3d.rotlang.HostResult.Ok).value as RotValue.FloatValue
        assertEquals(0.625, value.value, 1e-9)

        val pick =
            registry.call(
                "weightedPickIndex",
                listOf(
                    RotValue.ListValue(
                        listOf(RotValue.FloatValue(1.0), RotValue.FloatValue(3.0)),
                    ),
                    RotValue.FloatValue(0.5),
                ),
            )
        assertTrue(pick is dev.ma3d.rotlang.HostResult.Ok)
        val index = (pick as dev.ma3d.rotlang.HostResult.Ok).value as RotValue.IntValue
        assertEquals(1L, index.value)
    }
}
