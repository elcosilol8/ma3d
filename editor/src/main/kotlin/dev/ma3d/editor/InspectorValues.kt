package dev.ma3d.editor

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/*
 * Deep-inspector value models: curves, gradients, colours, vectors, ranges
 * and multi-object editing, as pure values the GUI renders and edits.
 *
 * These are the property types a Godot-class inspector needs beyond plain
 * numbers: an animation curve with draggable keys, a colour gradient with
 * stops, HSV colour picking, and "mixed value" handling when several
 * entities are selected at once. Every type round-trips through a compact
 * text encoding so it can live in scene files, prefab overrides and the
 * Rotlang DSL without a binary format.
 */

/** One key on an inspector curve; tangents are slopes (dy/dx). */
public data class CurveKey(
    public val x: Float,
    public val y: Float,
    public val inTangent: Float = 0f,
    public val outTangent: Float = 0f,
    public val brokenTangents: Boolean = false,
)

/**
 * Editable 2D curve over a fixed domain, evaluated with cubic Hermite
 * interpolation between keys (the same shape the timeline's BEZIER keys
 * produce, in inspector-friendly normalised coordinates).
 */
public class InspectorCurve(
    keys: List<CurveKey>,
    public val domainMin: Float = 0f,
    public val domainMax: Float = 1f,
    public val rangeMin: Float = 0f,
    public val rangeMax: Float = 1f,
) {
    private val sortedKeys: List<CurveKey> = keys.sortedBy { it.x }

    init {
        require(sortedKeys.isNotEmpty()) { "a curve needs at least one key" }
        require(domainMax > domainMin) { "curve domain must be non-empty" }
        require(rangeMax > rangeMin) { "curve range must be non-empty" }
        require(sortedKeys.all { it.x.isFinite() && it.y.isFinite() }) { "curve keys must be finite" }
    }

    public fun keys(): List<CurveKey> = sortedKeys

    public fun evaluate(x: Float): Float {
        val clamped = x.coerceIn(domainMin, domainMax)
        if (clamped <= sortedKeys.first().x) return sortedKeys.first().y
        if (clamped >= sortedKeys.last().x) return sortedKeys.last().y
        val index = sortedKeys.indexOfLast { it.x <= clamped }
        val a = sortedKeys[index]
        val b = sortedKeys[index + 1]
        val span = b.x - a.x
        if (span <= 0f) return b.y
        val t = (clamped - a.x) / span
        val t2 = t * t
        val t3 = t2 * t
        val h00 = 2f * t3 - 3f * t2 + 1f
        val h10 = t3 - 2f * t2 + t
        val h01 = -2f * t3 + 3f * t2
        val h11 = t3 - t2
        return h00 * a.y + h10 * span * a.outTangent + h01 * b.y + h11 * span * b.inTangent
    }

    /** Evenly spaced samples for drawing and for baking into a lookup table. */
    public fun sample(count: Int): List<Float> {
        require(count >= 2) { "sample count must be at least 2" }
        return (0 until count).map { i ->
            evaluate(domainMin + (domainMax - domainMin) * i / (count - 1))
        }
    }

    public fun withKey(key: CurveKey): InspectorCurve {
        val clamped =
            key.copy(
                x = key.x.coerceIn(domainMin, domainMax),
                y = key.y.coerceIn(rangeMin, rangeMax),
            )
        val kept = sortedKeys.filter { abs(it.x - clamped.x) > KEY_EPSILON }
        return InspectorCurve(kept + clamped, domainMin, domainMax, rangeMin, rangeMax)
    }

    public fun withoutKey(index: Int): InspectorCurve {
        require(sortedKeys.size > 1) { "a curve keeps at least one key" }
        return InspectorCurve(
            sortedKeys.filterIndexed { i, _ -> i != index },
            domainMin,
            domainMax,
            rangeMin,
            rangeMax,
        )
    }

    public fun movedKey(
        index: Int,
        x: Float,
        y: Float,
    ): InspectorCurve {
        val key = sortedKeys[index]
        val without = sortedKeys.filterIndexed { i, _ -> i != index }
        val moved =
            key.copy(
                x = x.coerceIn(domainMin, domainMax),
                y = y.coerceIn(rangeMin, rangeMax),
            )
        return InspectorCurve(without + moved, domainMin, domainMax, rangeMin, rangeMax)
    }

    /** Sets both tangents from neighbouring keys (smooth through the key). */
    public fun withAutoTangents(): InspectorCurve {
        val adjusted =
            sortedKeys.mapIndexed { index, key ->
                val prev = sortedKeys.getOrNull(index - 1)
                val next = sortedKeys.getOrNull(index + 1)
                val slope =
                    when {
                        prev != null && next != null && next.x > prev.x ->
                            (next.y - prev.y) / (next.x - prev.x)
                        next != null && next.x > key.x -> (next.y - key.y) / (next.x - key.x)
                        prev != null && key.x > prev.x -> (key.y - prev.y) / (key.x - prev.x)
                        else -> 0f
                    }
                if (key.brokenTangents) key else key.copy(inTangent = slope, outTangent = slope)
            }
        return InspectorCurve(adjusted, domainMin, domainMax, rangeMin, rangeMax)
    }

    /** Index of the key nearest to ([x], [y]) within [radius], if any. */
    public fun keyNear(
        x: Float,
        y: Float,
        radius: Float,
    ): Int? {
        var best: Int? = null
        var bestDistance = radius
        sortedKeys.forEachIndexed { index, key ->
            val dx = (key.x - x) / (domainMax - domainMin)
            val dy = (key.y - y) / (rangeMax - rangeMin)
            val distance = kotlin.math.sqrt(dx * dx + dy * dy)
            if (distance < bestDistance) {
                bestDistance = distance
                best = index
            }
        }
        return best
    }

    public fun encode(): String =
        buildString {
            append("curve(").append(domainMin).append("..").append(domainMax)
            append(",")
                .append(rangeMin)
                .append("..")
                .append(rangeMax)
                .append(")[")
            append(sortedKeys.joinToString(";") { "${it.x},${it.y},${it.inTangent},${it.outTangent}" })
            append("]")
        }

    public companion object {
        private const val KEY_EPSILON: Float = 1e-4f

        public fun linear(): InspectorCurve = InspectorCurve(listOf(CurveKey(0f, 0f, 1f, 1f), CurveKey(1f, 1f, 1f, 1f)))

        public fun easeInOut(): InspectorCurve = InspectorCurve(listOf(CurveKey(0f, 0f, 0f, 0f), CurveKey(1f, 1f, 0f, 0f)))

        public fun constant(value: Float = 1f): InspectorCurve = InspectorCurve(listOf(CurveKey(0f, value), CurveKey(1f, value)))

        /** Parses [encode] output; malformed text is rejected, never guessed. */
        public fun decode(text: String): InspectorCurve {
            val match =
                ENCODED.matchEntire(text.trim())
                    ?: throw IllegalArgumentException("not an encoded curve: '$text'")
            val (dMin, dMax, rMin, rMax, body) = match.destructured
            val keys =
                body.split(';').filter { it.isNotBlank() }.map { part ->
                    val fields = part.split(',').map { it.trim().toFloat() }
                    require(fields.size == 4) { "curve key needs 4 numbers: '$part'" }
                    CurveKey(fields[0], fields[1], fields[2], fields[3])
                }
            return InspectorCurve(keys, dMin.toFloat(), dMax.toFloat(), rMin.toFloat(), rMax.toFloat())
        }

        private val ENCODED: Regex =
            Regex("""curve\((-?[\d.]+)\.\.(-?[\d.]+),(-?[\d.]+)\.\.(-?[\d.]+)\)\[(.*)]""")
    }
}

/** One colour stop of a gradient. */
public data class GradientStop(
    public val position: Float,
    public val color: Rgba,
)

/**
 * Colour gradient with draggable stops, interpolated in linear space (the
 * stops store sRGB display values; mixing linear avoids the muddy midpoint
 * naive sRGB lerp produces, which matters for sky/fog gradients).
 */
public class InspectorGradient(
    stops: List<GradientStop>,
) {
    private val sortedStops: List<GradientStop> =
        stops.map { it.copy(position = it.position.coerceIn(0f, 1f)) }.sortedBy { it.position }

    init {
        require(sortedStops.isNotEmpty()) { "a gradient needs at least one stop" }
    }

    public fun stops(): List<GradientStop> = sortedStops

    public fun colorAt(t: Float): Rgba {
        val clamped = t.coerceIn(0f, 1f)
        if (clamped <= sortedStops.first().position) return sortedStops.first().color
        if (clamped >= sortedStops.last().position) return sortedStops.last().color
        val index = sortedStops.indexOfLast { it.position <= clamped }
        val a = sortedStops[index]
        val b = sortedStops[index + 1]
        val span = b.position - a.position
        val local = if (span <= 0f) 1f else (clamped - a.position) / span
        return mixLinear(a.color, b.color, local)
    }

    /** Bakes the gradient into [count] colours for a texture/LUT upload. */
    public fun bake(count: Int): List<Rgba> {
        require(count >= 2) { "bake count must be at least 2" }
        return (0 until count).map { colorAt(it.toFloat() / (count - 1)) }
    }

    public fun withStop(stop: GradientStop): InspectorGradient = InspectorGradient(sortedStops + stop)

    public fun withoutStop(index: Int): InspectorGradient {
        require(sortedStops.size > 1) { "a gradient keeps at least one stop" }
        return InspectorGradient(sortedStops.filterIndexed { i, _ -> i != index })
    }

    public fun movedStop(
        index: Int,
        position: Float,
    ): InspectorGradient =
        InspectorGradient(
            sortedStops.mapIndexed { i, stop ->
                if (i == index) stop.copy(position = position.coerceIn(0f, 1f)) else stop
            },
        )

    public fun withStopColor(
        index: Int,
        color: Rgba,
    ): InspectorGradient =
        InspectorGradient(
            sortedStops.mapIndexed { i, stop -> if (i == index) stop.copy(color = color) else stop },
        )

    /** Reversed gradient (stop positions mirrored). */
    public fun reversed(): InspectorGradient = InspectorGradient(sortedStops.map { it.copy(position = 1f - it.position) })

    public fun encode(): String = "gradient[" + sortedStops.joinToString(";") { "${it.position}:${it.color.toHex()}" } + "]"

    public companion object {
        public fun sunset(): InspectorGradient =
            InspectorGradient(
                listOf(
                    GradientStop(0f, Rgba(0.12f, 0.10f, 0.35f)),
                    GradientStop(0.45f, Rgba(0.85f, 0.35f, 0.30f)),
                    GradientStop(0.75f, Rgba(0.98f, 0.65f, 0.25f)),
                    GradientStop(1f, Rgba(1f, 0.92f, 0.70f)),
                ),
            )

        public fun decode(text: String): InspectorGradient {
            val body = text.trim().removePrefix("gradient[").removeSuffix("]")
            require(body != text.trim() || text.trim().startsWith("gradient[")) { "not a gradient: '$text'" }
            val stops =
                body.split(';').filter { it.isNotBlank() }.map { part ->
                    val fields = part.split(':')
                    require(fields.size == 2) { "gradient stop needs position:hex, was '$part'" }
                    GradientStop(fields[0].trim().toFloat(), ColorMath.fromHex(fields[1].trim()))
                }
            return InspectorGradient(stops)
        }

        private fun mixLinear(
            a: Rgba,
            b: Rgba,
            t: Float,
        ): Rgba {
            fun channel(
                x: Float,
                y: Float,
            ): Float {
                val lx = ColorMath.srgbToLinear(x)
                val ly = ColorMath.srgbToLinear(y)
                return ColorMath.linearToSrgb(lx + (ly - lx) * t)
            }
            return Rgba(
                channel(a.r, b.r),
                channel(a.g, b.g),
                channel(a.b, b.b),
                a.a + (b.a - a.a) * t,
            )
        }
    }
}

/** Colour conversions for the picker: HSV, hex, linear/sRGB, contrast. */
public object ColorMath {
    public data class Hsv(
        public val hue: Float,
        public val saturation: Float,
        public val value: Float,
        public val alpha: Float = 1f,
    )

    public fun toHsv(color: Rgba): Hsv {
        val c = color.clamped()
        val maxChannel = max(c.r, max(c.g, c.b))
        val minChannel = min(c.r, min(c.g, c.b))
        val delta = maxChannel - minChannel
        val hue =
            when {
                delta == 0f -> 0f
                maxChannel == c.r -> 60f * (((c.g - c.b) / delta) % 6f)
                maxChannel == c.g -> 60f * ((c.b - c.r) / delta + 2f)
                else -> 60f * ((c.r - c.g) / delta + 4f)
            }.let { if (it < 0f) it + 360f else it }
        val saturation = if (maxChannel == 0f) 0f else delta / maxChannel
        return Hsv(hue, saturation, maxChannel, c.a)
    }

    public fun fromHsv(hsv: Hsv): Rgba {
        val hue = ((hsv.hue % 360f) + 360f) % 360f
        val saturation = hsv.saturation.coerceIn(0f, 1f)
        val value = hsv.value.coerceIn(0f, 1f)
        val chroma = value * saturation
        val x = chroma * (1f - abs((hue / 60f) % 2f - 1f))
        val m = value - chroma
        val (r, g, b) =
            when {
                hue < 60f -> Triple(chroma, x, 0f)
                hue < 120f -> Triple(x, chroma, 0f)
                hue < 180f -> Triple(0f, chroma, x)
                hue < 240f -> Triple(0f, x, chroma)
                hue < 300f -> Triple(x, 0f, chroma)
                else -> Triple(chroma, 0f, x)
            }
        return Rgba(r + m, g + m, b + m, hsv.alpha.coerceIn(0f, 1f))
    }

    /** Parses `#RGB`, `#RRGGBB` or `#RRGGBBAA` (the `#` is optional). */
    public fun fromHex(text: String): Rgba {
        val digits = text.trim().removePrefix("#")
        require(digits.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) { "not a hex colour: '$text'" }

        fun pair(index: Int): Float = digits.substring(index, index + 2).toInt(16) / 255f
        return when (digits.length) {
            3 ->
                Rgba(
                    digits[0].toString().repeat(2).toInt(16) / 255f,
                    digits[1].toString().repeat(2).toInt(16) / 255f,
                    digits[2].toString().repeat(2).toInt(16) / 255f,
                )
            6 -> Rgba(pair(0), pair(2), pair(4))
            8 -> Rgba(pair(0), pair(2), pair(4), pair(6))
            else -> throw IllegalArgumentException("hex colour needs 3, 6 or 8 digits: '$text'")
        }
    }

    public fun srgbToLinear(channel: Float): Float {
        val c = channel.coerceIn(0f, 1f)
        return if (c <= 0.04045f) c / 12.92f else Math.pow(((c + 0.055f) / 1.055f).toDouble(), 2.4).toFloat()
    }

    public fun linearToSrgb(channel: Float): Float {
        val c = channel.coerceIn(0f, 1f)
        return if (c <= 0.0031308f) c * 12.92f else (1.055f * Math.pow(c.toDouble(), 1.0 / 2.4) - 0.055f).toFloat()
    }

    /** WCAG relative luminance, for accessibility contrast checks. */
    public fun relativeLuminance(color: Rgba): Float =
        0.2126f * srgbToLinear(color.r) + 0.7152f * srgbToLinear(color.g) + 0.0722f * srgbToLinear(color.b)

    /** WCAG contrast ratio 1..21 between two colours. */
    public fun contrastRatio(
        a: Rgba,
        b: Rgba,
    ): Float {
        val la = relativeLuminance(a)
        val lb = relativeLuminance(b)
        return (max(la, lb) + 0.05f) / (min(la, lb) + 0.05f)
    }

    /** Black or white, whichever reads better on [background]. */
    public fun readableOn(background: Rgba): Rgba =
        if (contrastRatio(background, Rgba.BLACK) >= contrastRatio(background, Rgba.WHITE)) {
            Rgba.BLACK
        } else {
            Rgba.WHITE
        }
}

/** A float range property (slider + field), e.g. roughness 0..1. */
public data class FloatRangeValue(
    public val value: Float,
    public val min: Float,
    public val max: Float,
    public val step: Float = 0f,
) {
    init {
        require(max > min) { "range max must exceed min" }
    }

    public val normalized: Float get() = ((value - min) / (max - min)).coerceIn(0f, 1f)

    public fun withNormalized(t: Float): FloatRangeValue = withValue(min + (max - min) * t.coerceIn(0f, 1f))

    public fun withValue(next: Float): FloatRangeValue {
        var clamped = next.coerceIn(min, max)
        if (step > 0f) {
            clamped = (min + ((clamped - min) / step).roundToInt() * step).coerceIn(min, max)
        }
        return copy(value = clamped)
    }

    public fun parse(text: String): FloatRangeValue? =
        text
            .trim()
            .toFloatOrNull()
            ?.takeIf { it.isFinite() }
            ?.let { withValue(it) }
}

/**
 * Multi-selection property state: either every selected object agrees, or
 * the field shows "mixed" and editing it writes to all of them.
 */
public sealed interface MultiValue<out T> {
    public data class Single<T>(
        public val value: T,
    ) : MultiValue<T>

    public data class Mixed<T>(
        public val distinctCount: Int,
        public val first: T,
    ) : MultiValue<T>

    public val isMixed: Boolean get() = this is Mixed

    public fun displayValue(): T =
        when (this) {
            is Single -> value
            is Mixed -> first
        }

    public companion object {
        public fun <T> of(values: List<T>): MultiValue<T> {
            require(values.isNotEmpty()) { "multi-value needs at least one value" }
            val distinct = values.distinct()
            return if (distinct.size == 1) Single(distinct.first()) else Mixed(distinct.size, values.first())
        }

        /** Float variant with tolerance, so 0.30000004 does not read as mixed. */
        public fun ofFloats(
            values: List<Float>,
            epsilon: Float = 1e-5f,
        ): MultiValue<Float> {
            require(values.isNotEmpty()) { "multi-value needs at least one value" }
            val first = values.first()
            val mixed = values.any { abs(it - first) > epsilon }
            return if (mixed) Mixed(values.distinct().size, first) else Single(first)
        }
    }
}

/** Kinds of deep-inspector field the GUI knows how to render. */
public enum class InspectorFieldKind {
    FLOAT,
    INT,
    BOOL,
    TEXT,
    COLOR,
    CURVE,
    GRADIENT,
    VECTOR2,
    VECTOR3,
    RANGE,
    ENUM,
    FLAGS,
    ASSET_REF,
    ENTITY_REF,
}

/** Descriptor for one property row in the deep inspector. */
public data class InspectorField(
    public val id: String,
    public val label: String,
    public val kind: InspectorFieldKind,
    public val group: String = "General",
    public val tooltip: String = "",
    public val enumOptions: List<String> = emptyList(),
    public val rangeMin: Float = 0f,
    public val rangeMax: Float = 1f,
    public val readOnly: Boolean = false,
    public val advanced: Boolean = false,
) {
    init {
        require(id.isNotBlank() && label.isNotBlank()) { "field id and label must not be blank" }
        if (kind == InspectorFieldKind.ENUM || kind == InspectorFieldKind.FLAGS) {
            require(enumOptions.isNotEmpty()) { "enum/flags field '$id' needs options" }
        }
    }
}

/**
 * Ordered field set with search and grouping for the inspector header:
 * typing filters rows, advanced fields hide until asked for, and groups
 * keep declaration order.
 */
public class InspectorFieldSet(
    fields: List<InspectorField>,
) {
    private val fields: List<InspectorField> = fields

    init {
        require(fields.distinctBy { it.id }.size == fields.size) { "duplicate inspector field ids" }
    }

    public fun all(): List<InspectorField> = fields

    public fun visible(
        query: String = "",
        showAdvanced: Boolean = false,
    ): List<Pair<String, List<InspectorField>>> {
        val needle = query.trim().lowercase()
        val filtered =
            fields.filter { field ->
                (showAdvanced || !field.advanced) &&
                    (needle.isEmpty() || needle in field.label.lowercase() || needle in field.group.lowercase())
            }
        val groups = LinkedHashMap<String, MutableList<InspectorField>>()
        for (field in filtered) groups.getOrPut(field.group) { mutableListOf() }.add(field)
        return groups.entries.map { it.key to it.value.toList() }
    }

    public fun field(id: String): InspectorField? = fields.firstOrNull { it.id == id }
}

/** Bit-flag property value (collision layers, render layers, …). */
public class FlagSet(
    public val options: List<String>,
    selected: Set<String> = emptySet(),
) {
    private val selected: LinkedHashSet<String> = LinkedHashSet(selected.filter { it in options })

    public fun isOn(option: String): Boolean = option in selected

    public fun selected(): Set<String> = selected.toSet()

    public fun toggled(option: String): FlagSet {
        require(option in options) { "unknown flag '$option'" }
        val next = LinkedHashSet(selected)
        if (!next.add(option)) next.remove(option)
        return FlagSet(options, next)
    }

    public fun withAll(on: Boolean): FlagSet = FlagSet(options, if (on) options.toSet() else emptySet())

    /** Bit mask in option order, for physics/render layer fields. */
    public fun mask(): Int =
        options.foldIndexed(0) { index, acc, option ->
            if (option in selected) acc or (1 shl index) else acc
        }

    public fun summary(): String =
        when {
            selected.isEmpty() -> "None"
            selected.size == options.size -> "All"
            selected.size <= 2 -> selected.joinToString(", ")
            else -> "${selected.size} layers"
        }

    public companion object {
        public fun fromMask(
            options: List<String>,
            mask: Int,
        ): FlagSet = FlagSet(options, options.filterIndexed { index, _ -> mask and (1 shl index) != 0 }.toSet())
    }
}

/** Reference to another entity by stable path, resolved against the scene. */
public data class EntityReference(
    public val path: String,
) {
    public val displayName: String get() = path.substringAfterLast('/').ifBlank { "(none)" }
    public val isNone: Boolean get() = path.isBlank()

    public companion object {
        public val NONE: EntityReference = EntityReference("")
    }
}

/** Reference to a project asset, validated against known asset paths. */
public data class AssetReference(
    public val path: String,
    public val expectedKind: String = "",
) {
    public val displayName: String get() = path.substringAfterLast('/').ifBlank { "(none)" }
    public val isNone: Boolean get() = path.isBlank()

    /** Null when usable; otherwise why the inspector shows a warning. */
    public fun validate(knownPaths: Set<String>): String? =
        when {
            isNone -> null
            path !in knownPaths -> "Missing asset: $path"
            expectedKind.isNotBlank() && !path.lowercase().contains(expectedKind.lowercase()) ->
                "Expected a $expectedKind asset"
            else -> null
        }
}
