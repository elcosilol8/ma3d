package dev.ma3d.rotlang.stdlib

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

public class PhysicalUnitsTest {
    @Test
    public fun conversionsWithinDimension() {
        assertEquals(1000.0, QuantityFactory.kilometres(1.0).valueIn(Units.METRE), 1e-9)
        assertEquals(1.0, QuantityFactory.metres(1609.344).valueIn(Units.MILE), 1e-9)
        assertEquals(36.0, QuantityFactory.metresPerSecond(10.0).valueIn(Units.KILOMETRE_PER_HOUR), 1e-9)
        assertEquals(2.0, QuantityFactory.hours(2.0).valueIn(Units.HOUR), 1e-9)
        assertEquals(120.0, QuantityFactory.hours(2.0).valueIn(Units.MINUTE), 1e-9)
        assertEquals(
            QuantityFactory.kilometres(1.0),
            QuantityFactory.metres(1000.0),
        )
    }

    @Test
    public fun dimensionalArithmetic() {
        val distance = QuantityFactory.metres(100.0)
        val time = QuantityFactory.seconds(20.0)
        val speed = distance / time
        assertEquals(Dimension.SPEED, speed.dimension)
        assertEquals(5.0, speed.valueIn(Units.METRE_PER_SECOND), 1e-9)
        val area = QuantityFactory.metres(3.0) * QuantityFactory.metres(4.0)
        assertEquals(Dimension.AREA, area.dimension)
        assertEquals(12.0, area.siValue, 1e-9)
        val force =
            QuantityFactory.kilograms(2.0) *
                Quantity(9.81, Dimension.ACCELERATION)
        assertEquals(Dimension.FORCE, force.dimension)
        assertEquals(19.62, force.valueIn(Units.NEWTON), 1e-9)
        val ratio = distance / QuantityFactory.metres(50.0)
        assertTrue(ratio.isDimensionless())
        assertEquals(2.0, ratio.toDouble(), 1e-9)
        assertEquals(kotlin.math.sqrt(12.0), area.sqrt().siValue, 1e-9)
        assertEquals(Dimension.LENGTH, area.sqrt().dimension)
    }

    @Test
    public fun mismatchedDimensionsThrow() {
        assertFailsWith<IllegalArgumentException> {
            QuantityFactory.metres(1.0) + QuantityFactory.seconds(1.0)
        }
        assertFailsWith<IllegalArgumentException> {
            QuantityFactory.metres(1.0).valueIn(Units.SECOND)
        }
        assertFailsWith<IllegalArgumentException> {
            QuantityFactory.metres(1.0).toDouble()
        }
        assertFailsWith<IllegalArgumentException> {
            QuantityFactory.metres(1.0).sqrt()
        }
    }

    @Test
    public fun affineTemperature() {
        val freezing = Quantity.of(0.0, Units.CELSIUS)
        assertEquals(273.15, freezing.valueIn(Units.KELVIN), 1e-9)
        assertEquals(32.0, freezing.valueIn(Units.FAHRENHEIT), 1e-6)
        val boiling = Quantity.of(100.0, Units.CELSIUS)
        assertEquals(212.0, boiling.valueIn(Units.FAHRENHEIT), 1e-6)
        assertEquals(37.0, Quantity.of(98.6, Units.FAHRENHEIT).valueIn(Units.CELSIUS), 1e-6)
    }

    @Test
    public fun compoundUnitParsing() {
        val acceleration = Units.parseUnit("m/s^2")
        assertEquals(Dimension.ACCELERATION, acceleration.dimension)
        val newton = Units.parseUnit("kg*m/s^2")
        assertEquals(Dimension.FORCE, newton.dimension)
        val kmh = Units.parseUnit("km/h")
        assertEquals(Dimension.SPEED, kmh.dimension)
        assertEquals(1000.0 / 3600.0, kmh.factorToSi, 1e-12)
        val parsed = Units.parseQuantity("9.81 m/s^2")
        assertEquals(9.81, parsed.siValue, 1e-9)
        assertEquals(Dimension.ACCELERATION, parsed.dimension)
        val speed = Units.parseQuantity("90 km/h")
        assertEquals(25.0, speed.valueIn(Units.METRE_PER_SECOND), 1e-9)
        assertFailsWith<IllegalArgumentException> { Units.parseUnit("degC/s") }
        assertFailsWith<IllegalArgumentException> { Units.parseUnit("furlong") }
    }

    @Test
    public fun dimensionDescriptions() {
        assertEquals("N", Dimension.FORCE.describe())
        assertEquals("m/s", Dimension.SPEED.describe())
        assertEquals("1", Dimension.DIMENSIONLESS.describe())
        assertEquals("kg/m^3", Dimension(mass = 1, length = -3).describe())
        assertEquals("Hz", Dimension.FREQUENCY.describe())
    }

    @Test
    public fun comparisonsAndFormatting() {
        assertTrue(QuantityFactory.kilometres(1.0) > QuantityFactory.metres(999.0))
        assertEquals("1500 m", QuantityFactory.kilometres(1.5).format(Units.METRE))
        assertEquals("1.5 km", QuantityFactory.metres(1500.0).format(Units.KILOMETRE))
        val scaled = 2.0 * QuantityFactory.metres(3.0)
        assertEquals(6.0, scaled.siValue, 1e-9)
        assertEquals(9.0, QuantityFactory.metres(3.0).pow(2).siValue, 1e-9)
        assertEquals(Dimension.AREA, QuantityFactory.metres(3.0).pow(2).dimension)
    }

    @Test
    public fun registryLookup() {
        assertEquals(Units.METRE, Units.get("m"))
        assertEquals(null, Units.find("parsec"))
        assertTrue(Units.byDimension(Dimension.LENGTH).size >= 8)
        assertTrue("km/h" in Units.symbols())
    }
}
