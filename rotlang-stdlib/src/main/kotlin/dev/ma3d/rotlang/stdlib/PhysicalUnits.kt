package dev.ma3d.rotlang.stdlib

import kotlin.math.abs
import kotlin.math.pow

/**
 * Physical quantities with dimensional analysis for Rotlang scripts:
 * lengths, masses, times, speeds, forces, energies... with SI base
 * dimensions (length, mass, time, current, temperature, amount, luminous
 * intensity). Adding metres to seconds is a runtime error with a clear
 * message; multiplying metres by metres gives area; converting between
 * units of the same dimension is exact-factor arithmetic.
 *
 * Values are stored in SI base units internally, so equality and hashing
 * are unit-independent: 1 km == 1000 m.
 *
 * Exponents of the seven SI base dimensions.
 */
public data class Dimension(
    public val length: Int = 0,
    public val mass: Int = 0,
    public val time: Int = 0,
    public val current: Int = 0,
    public val temperature: Int = 0,
    public val amount: Int = 0,
    public val luminous: Int = 0,
) {
    public operator fun plus(other: Dimension): Dimension =
        Dimension(
            length + other.length,
            mass + other.mass,
            time + other.time,
            current + other.current,
            temperature + other.temperature,
            amount + other.amount,
            luminous + other.luminous,
        )

    public operator fun minus(other: Dimension): Dimension =
        Dimension(
            length - other.length,
            mass - other.mass,
            time - other.time,
            current - other.current,
            temperature - other.temperature,
            amount - other.amount,
            luminous - other.luminous,
        )

    public operator fun times(exponent: Int): Dimension =
        Dimension(
            length * exponent,
            mass * exponent,
            time * exponent,
            current * exponent,
            temperature * exponent,
            amount * exponent,
            luminous * exponent,
        )

    public val isDimensionless: Boolean get() = this == DIMENSIONLESS

    /** True when every exponent is even, so a square root stays integral. */
    public val isSquare: Boolean
        get() =
            listOf(length, mass, time, current, temperature, amount, luminous)
                .all { it % 2 == 0 }

    public fun sqrt(): Dimension {
        require(isSquare) { "cannot take square root of dimension $this" }
        return Dimension(length / 2, mass / 2, time / 2, current / 2, temperature / 2, amount / 2, luminous / 2)
    }

    /** Human-readable form like "kg*m/s^2" (or a known derived name). */
    public fun describe(): String {
        KNOWN_NAMES[this]?.let { return it }
        if (isDimensionless) return "1"
        val symbols =
            listOf(
                "m" to length,
                "kg" to mass,
                "s" to time,
                "A" to current,
                "K" to temperature,
                "mol" to amount,
                "cd" to luminous,
            )
        val numerator =
            symbols.filter { it.second > 0 }.joinToString("*") { (symbol, exponent) ->
                if (exponent == 1) symbol else "$symbol^$exponent"
            }
        val denominator =
            symbols.filter { it.second < 0 }.joinToString("*") { (symbol, exponent) ->
                if (exponent == -1) symbol else "$symbol^${-exponent}"
            }
        return when {
            denominator.isEmpty() -> numerator
            numerator.isEmpty() -> "1/$denominator"
            else -> "$numerator/$denominator"
        }
    }

    public companion object {
        public val DIMENSIONLESS: Dimension = Dimension()
        public val LENGTH: Dimension = Dimension(length = 1)
        public val MASS: Dimension = Dimension(mass = 1)
        public val TIME: Dimension = Dimension(time = 1)
        public val AREA: Dimension = Dimension(length = 2)
        public val VOLUME: Dimension = Dimension(length = 3)
        public val SPEED: Dimension = Dimension(length = 1, time = -1)
        public val ACCELERATION: Dimension = Dimension(length = 1, time = -2)
        public val FORCE: Dimension = Dimension(length = 1, mass = 1, time = -2)
        public val ENERGY: Dimension = Dimension(length = 2, mass = 1, time = -2)
        public val POWER: Dimension = Dimension(length = 2, mass = 1, time = -3)
        public val PRESSURE: Dimension = Dimension(length = -1, mass = 1, time = -2)
        public val FREQUENCY: Dimension = Dimension(time = -1)
        public val TEMPERATURE: Dimension = Dimension(temperature = 1)
        public val CURRENT: Dimension = Dimension(current = 1)
        public val VOLTAGE: Dimension =
            Dimension(length = 2, mass = 1, time = -3, current = -1)
        public val CHARGE: Dimension = Dimension(time = 1, current = 1)
        public val ANGLE: Dimension = DIMENSIONLESS

        private val KNOWN_NAMES: Map<Dimension, String> =
            mapOf(
                LENGTH to "m",
                MASS to "kg",
                TIME to "s",
                AREA to "m^2",
                VOLUME to "m^3",
                SPEED to "m/s",
                ACCELERATION to "m/s^2",
                FORCE to "N",
                ENERGY to "J",
                POWER to "W",
                PRESSURE to "Pa",
                FREQUENCY to "Hz",
                TEMPERATURE to "K",
                CURRENT to "A",
                VOLTAGE to "V",
                CHARGE to "C",
            )
    }
}

/**
 * A unit: symbol, dimension, factor to SI base, and an offset for affine
 * scales (Celsius/Fahrenheit). Affine units cannot be multiplied/divided.
 */
public data class PhysicalUnit(
    public val symbol: String,
    public val dimension: Dimension,
    public val factorToSi: Double = 1.0,
    public val offsetToSi: Double = 0.0,
) {
    init {
        require(symbol.isNotBlank()) { "unit symbol must not be blank" }
        require(factorToSi != 0.0 && factorToSi.isFinite()) { "unit factor must be non-zero" }
    }

    public val isAffine: Boolean get() = offsetToSi != 0.0

    public fun toSi(value: Double): Double = value * factorToSi + offsetToSi

    public fun fromSi(siValue: Double): Double = (siValue - offsetToSi) / factorToSi
}

/** A value with a dimension, stored in SI base units. */
public data class Quantity(
    public val siValue: Double,
    public val dimension: Dimension,
) : Comparable<Quantity> {
    init {
        require(siValue.isFinite()) { "quantity value must be finite" }
    }

    public fun valueIn(unit: PhysicalUnit): Double {
        require(unit.dimension == dimension) {
            "cannot express ${dimension.describe()} in ${unit.symbol} (${unit.dimension.describe()})"
        }
        return unit.fromSi(siValue)
    }

    public fun format(unit: PhysicalUnit): String {
        val value = valueIn(unit)
        val shown =
            if (value == kotlin.math.floor(value) && abs(value) < 1e15) {
                value.toLong().toString()
            } else {
                value.toString()
            }
        return "$shown ${unit.symbol}"
    }

    private fun requireSameDimension(
        other: Quantity,
        operation: String,
    ) {
        require(dimension == other.dimension) {
            "cannot $operation ${dimension.describe()} and ${other.dimension.describe()}"
        }
    }

    public operator fun plus(other: Quantity): Quantity {
        requireSameDimension(other, "add")
        return Quantity(siValue + other.siValue, dimension)
    }

    public operator fun minus(other: Quantity): Quantity {
        requireSameDimension(other, "subtract")
        return Quantity(siValue - other.siValue, dimension)
    }

    public operator fun unaryMinus(): Quantity = Quantity(-siValue, dimension)

    public operator fun times(other: Quantity): Quantity = Quantity(siValue * other.siValue, dimension + other.dimension)

    public operator fun div(other: Quantity): Quantity {
        require(other.siValue != 0.0) { "division by zero quantity" }
        return Quantity(siValue / other.siValue, dimension - other.dimension)
    }

    public operator fun times(scalar: Double): Quantity = Quantity(siValue * scalar, dimension)

    public operator fun div(scalar: Double): Quantity {
        require(scalar != 0.0) { "division by zero" }
        return Quantity(siValue / scalar, dimension)
    }

    public fun pow(exponent: Int): Quantity = Quantity(siValue.pow(exponent), dimension * exponent)

    public fun sqrt(): Quantity {
        require(siValue >= 0.0) { "square root of negative quantity" }
        return Quantity(kotlin.math.sqrt(siValue), dimension.sqrt())
    }

    public fun abs(): Quantity = Quantity(abs(siValue), dimension)

    public fun isDimensionless(): Boolean = dimension.isDimensionless

    /** The plain number, only when dimensionless. */
    public fun toDouble(): Double {
        require(dimension.isDimensionless) {
            "quantity has dimension ${dimension.describe()}, not a plain number"
        }
        return siValue
    }

    override fun compareTo(other: Quantity): Int {
        requireSameDimension(other, "compare")
        return siValue.compareTo(other.siValue)
    }

    override fun toString(): String = "$siValue ${dimension.describe()}"

    public companion object {
        public fun of(
            value: Double,
            unit: PhysicalUnit,
        ): Quantity = Quantity(unit.toSi(value), unit.dimension)

        public fun dimensionless(value: Double): Quantity = Quantity(value, Dimension.DIMENSIONLESS)
    }
}

public operator fun Double.times(quantity: Quantity): Quantity = quantity * this

/** Built-in unit registry with SI prefixes and common imperial units. */
public object Units {
    private val registry: MutableMap<String, PhysicalUnit> = mutableMapOf()

    private fun register(unit: PhysicalUnit): PhysicalUnit {
        registry[unit.symbol] = unit
        return unit
    }

    // Length
    public val METRE: PhysicalUnit = register(PhysicalUnit("m", Dimension.LENGTH))
    public val KILOMETRE: PhysicalUnit = register(PhysicalUnit("km", Dimension.LENGTH, 1000.0))
    public val CENTIMETRE: PhysicalUnit = register(PhysicalUnit("cm", Dimension.LENGTH, 0.01))
    public val MILLIMETRE: PhysicalUnit = register(PhysicalUnit("mm", Dimension.LENGTH, 0.001))
    public val MICROMETRE: PhysicalUnit = register(PhysicalUnit("um", Dimension.LENGTH, 1e-6))
    public val INCH: PhysicalUnit = register(PhysicalUnit("in", Dimension.LENGTH, 0.0254))
    public val FOOT: PhysicalUnit = register(PhysicalUnit("ft", Dimension.LENGTH, 0.3048))
    public val YARD: PhysicalUnit = register(PhysicalUnit("yd", Dimension.LENGTH, 0.9144))
    public val MILE: PhysicalUnit = register(PhysicalUnit("mi", Dimension.LENGTH, 1609.344))
    public val NAUTICAL_MILE: PhysicalUnit = register(PhysicalUnit("nmi", Dimension.LENGTH, 1852.0))
    public val LIGHT_YEAR: PhysicalUnit =
        register(PhysicalUnit("ly", Dimension.LENGTH, 9.4607304725808e15))

    // Mass
    public val KILOGRAM: PhysicalUnit = register(PhysicalUnit("kg", Dimension.MASS))
    public val GRAM: PhysicalUnit = register(PhysicalUnit("g", Dimension.MASS, 0.001))
    public val MILLIGRAM: PhysicalUnit = register(PhysicalUnit("mg", Dimension.MASS, 1e-6))
    public val TONNE: PhysicalUnit = register(PhysicalUnit("t", Dimension.MASS, 1000.0))
    public val POUND: PhysicalUnit = register(PhysicalUnit("lb", Dimension.MASS, 0.45359237))
    public val OUNCE: PhysicalUnit = register(PhysicalUnit("oz", Dimension.MASS, 0.028349523125))

    // Time
    public val SECOND: PhysicalUnit = register(PhysicalUnit("s", Dimension.TIME))
    public val MILLISECOND: PhysicalUnit = register(PhysicalUnit("ms", Dimension.TIME, 0.001))
    public val MINUTE: PhysicalUnit = register(PhysicalUnit("min", Dimension.TIME, 60.0))
    public val HOUR: PhysicalUnit = register(PhysicalUnit("h", Dimension.TIME, 3600.0))
    public val DAY: PhysicalUnit = register(PhysicalUnit("d", Dimension.TIME, 86400.0))
    public val WEEK: PhysicalUnit = register(PhysicalUnit("wk", Dimension.TIME, 604800.0))
    public val YEAR: PhysicalUnit = register(PhysicalUnit("yr", Dimension.TIME, 31557600.0))

    // Derived
    public val METRE_PER_SECOND: PhysicalUnit =
        register(PhysicalUnit("m/s", Dimension.SPEED))
    public val KILOMETRE_PER_HOUR: PhysicalUnit =
        register(PhysicalUnit("km/h", Dimension.SPEED, 1000.0 / 3600.0))
    public val MILE_PER_HOUR: PhysicalUnit =
        register(PhysicalUnit("mph", Dimension.SPEED, 0.44704))
    public val KNOT: PhysicalUnit = register(PhysicalUnit("kn", Dimension.SPEED, 1852.0 / 3600.0))
    public val NEWTON: PhysicalUnit = register(PhysicalUnit("N", Dimension.FORCE))
    public val JOULE: PhysicalUnit = register(PhysicalUnit("J", Dimension.ENERGY))
    public val KILOWATT_HOUR: PhysicalUnit =
        register(PhysicalUnit("kWh", Dimension.ENERGY, 3.6e6))
    public val CALORIE: PhysicalUnit = register(PhysicalUnit("cal", Dimension.ENERGY, 4.184))
    public val WATT: PhysicalUnit = register(PhysicalUnit("W", Dimension.POWER))
    public val HORSEPOWER: PhysicalUnit = register(PhysicalUnit("hp", Dimension.POWER, 745.699872))
    public val PASCAL: PhysicalUnit = register(PhysicalUnit("Pa", Dimension.PRESSURE))
    public val BAR: PhysicalUnit = register(PhysicalUnit("bar", Dimension.PRESSURE, 100000.0))
    public val ATMOSPHERE: PhysicalUnit = register(PhysicalUnit("atm", Dimension.PRESSURE, 101325.0))
    public val HERTZ: PhysicalUnit = register(PhysicalUnit("Hz", Dimension.FREQUENCY))
    public val LITRE: PhysicalUnit = register(PhysicalUnit("L", Dimension.VOLUME, 0.001))
    public val MILLILITRE: PhysicalUnit = register(PhysicalUnit("mL", Dimension.VOLUME, 1e-6))
    public val HECTARE: PhysicalUnit = register(PhysicalUnit("ha", Dimension.AREA, 10000.0))
    public val AMPERE: PhysicalUnit = register(PhysicalUnit("A", Dimension.CURRENT))
    public val VOLT: PhysicalUnit = register(PhysicalUnit("V", Dimension.VOLTAGE))
    public val COULOMB: PhysicalUnit = register(PhysicalUnit("C", Dimension.CHARGE))
    public val KELVIN: PhysicalUnit = register(PhysicalUnit("K", Dimension.TEMPERATURE))
    public val CELSIUS: PhysicalUnit =
        register(PhysicalUnit("degC", Dimension.TEMPERATURE, 1.0, 273.15))
    public val FAHRENHEIT: PhysicalUnit =
        register(PhysicalUnit("degF", Dimension.TEMPERATURE, 5.0 / 9.0, 255.3722222222222))

    // Angle (dimensionless, but tracked by symbol)
    public val RADIAN: PhysicalUnit = register(PhysicalUnit("rad", Dimension.ANGLE))
    public val DEGREE: PhysicalUnit =
        register(PhysicalUnit("deg", Dimension.ANGLE, kotlin.math.PI / 180.0))

    public fun find(symbol: String): PhysicalUnit? = registry[symbol]

    public fun get(symbol: String): PhysicalUnit = registry[symbol] ?: throw IllegalArgumentException("unknown unit: $symbol")

    public fun symbols(): List<String> = registry.keys.sorted()

    public fun byDimension(dimension: Dimension): List<PhysicalUnit> =
        registry.values.filter { it.dimension == dimension }.sortedBy { it.symbol }

    /**
     * Parses compound unit expressions like "kg*m/s^2", "km/h", "m^2".
     * Affine units (degC) are rejected inside compounds.
     */
    public fun parseUnit(expression: String): PhysicalUnit {
        val trimmed = expression.trim()
        find(trimmed)?.let { return it }
        var dimension = Dimension.DIMENSIONLESS
        var factor = 1.0
        var sign = 1
        var index = 0

        fun readSymbol(): String {
            val start = index
            while (index < trimmed.length &&
                (trimmed[index].isLetter() || trimmed[index] == '%')
            ) {
                index++
            }
            require(index > start) { "expected unit symbol in '$expression' at $index" }
            return trimmed.substring(start, index)
        }
        while (index < trimmed.length) {
            val symbol = readSymbol()
            val unit = get(symbol)
            require(!unit.isAffine) { "affine unit $symbol cannot be used in compounds" }
            var exponent = 1
            if (index < trimmed.length && trimmed[index] == '^') {
                index++
                var exponentSign = 1
                if (index < trimmed.length && trimmed[index] == '-') {
                    exponentSign = -1
                    index++
                }
                val start = index
                while (index < trimmed.length && trimmed[index].isDigit()) index++
                require(index > start) { "expected exponent in '$expression'" }
                exponent = exponentSign * trimmed.substring(start, index).toInt()
            }
            dimension += unit.dimension * (exponent * sign)
            factor *= unit.factorToSi.pow(exponent * sign)
            if (index < trimmed.length) {
                when (trimmed[index]) {
                    '*' -> {
                        sign = 1
                        index++
                    }
                    '/' -> {
                        sign = -1
                        index++
                    }
                    else -> throw IllegalArgumentException(
                        "unexpected '${trimmed[index]}' in unit expression '$expression'",
                    )
                }
            }
        }
        return PhysicalUnit(trimmed, dimension, factor)
    }

    /** Parses "12.5 km/h", "-3 degC", "9.81 m/s^2" into a [Quantity]. */
    public fun parseQuantity(text: String): Quantity {
        val trimmed = text.trim()
        val splitAt = trimmed.indexOfFirst { it.isLetter() || it == '%' }
        require(splitAt > 0) { "expected '<number> <unit>', got '$text'" }
        val number =
            trimmed.substring(0, splitAt).trim().toDoubleOrNull()
                ?: throw IllegalArgumentException("invalid number in '$text'")
        val unit = parseUnit(trimmed.substring(splitAt).trim())
        return Quantity.of(number, unit)
    }
}

/** Convenience constructors mirroring script-side helpers. */
public object QuantityFactory {
    public fun metres(value: Double): Quantity = Quantity.of(value, Units.METRE)

    public fun kilometres(value: Double): Quantity = Quantity.of(value, Units.KILOMETRE)

    public fun kilograms(value: Double): Quantity = Quantity.of(value, Units.KILOGRAM)

    public fun seconds(value: Double): Quantity = Quantity.of(value, Units.SECOND)

    public fun minutes(value: Double): Quantity = Quantity.of(value, Units.MINUTE)

    public fun hours(value: Double): Quantity = Quantity.of(value, Units.HOUR)

    public fun metresPerSecond(value: Double): Quantity = Quantity.of(value, Units.METRE_PER_SECOND)

    public fun kilometresPerHour(value: Double): Quantity = Quantity.of(value, Units.KILOMETRE_PER_HOUR)

    public fun newtons(value: Double): Quantity = Quantity.of(value, Units.NEWTON)

    public fun joules(value: Double): Quantity = Quantity.of(value, Units.JOULE)

    public fun watts(value: Double): Quantity = Quantity.of(value, Units.WATT)

    public fun degrees(value: Double): Quantity = Quantity.of(value, Units.DEGREE)

    public fun radians(value: Double): Quantity = Quantity.of(value, Units.RADIAN)
}
