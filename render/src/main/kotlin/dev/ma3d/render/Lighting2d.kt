package dev.ma3d.render

import dev.ma3d.math.Vec2
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 2D lighting: point/spot/directional lights, segment occluders, exact
 * visibility polygons (angular sweep), shadow-volume geometry for GPU
 * stencil/mask passes, normal-mapped sprite shading and a CPU light
 * accumulation buffer used by the software renderer and golden tests.
 */

public enum class LightFalloff {
    /** 1 - d/r, clamped. */
    LINEAR,

    /** (1 - d/r)^2. */
    QUADRATIC,

    /** Smoothstep edge, softest. */
    SMOOTH,

    /** Physical-ish 1/(1 + k d^2), normalized at r. */
    INVERSE_SQUARE,
    ;

    public fun evaluate(
        distance: Float,
        radius: Float,
    ): Float {
        if (radius <= 0f || distance >= radius) return 0f
        val t = (distance / radius).coerceIn(0f, 1f)
        return when (this) {
            LightFalloff.LINEAR -> 1f - t
            LightFalloff.QUADRATIC -> (1f - t) * (1f - t)
            LightFalloff.SMOOTH -> {
                val s = 1f - t
                s * s * (3f - 2f * s)
            }
            LightFalloff.INVERSE_SQUARE -> {
                val k = 9f / (radius * radius)
                val raw = 1f / (1f + k * distance * distance)
                val edge = 1f / (1f + k * radius * radius)
                ((raw - edge) / (1f - edge)).coerceIn(0f, 1f)
            }
        }
    }
}

/** One 2D light. Spot uses [direction] + [coneAngle] (half-angle, radians). */
public data class Light2d(
    public val position: Vec2,
    public val radius: Float,
    public val color: Color = Color.WHITE,
    public val intensity: Float = 1f,
    public val falloff: LightFalloff = LightFalloff.SMOOTH,
    public val direction: Vec2? = null,
    public val coneAngle: Float = 0f,
    public val coneSoftness: Float = 0.3f,
    public val castsShadows: Boolean = true,
    public val height: Float = 0.5f,
) {
    init {
        require(radius > 0f) { "light radius must be positive" }
        require(intensity >= 0f) { "intensity must be >= 0" }
        require(coneAngle in 0f..3.1415927f) { "coneAngle must be in [0, pi]" }
    }

    public val isSpot: Boolean get() = direction != null && coneAngle > 0f

    /** Unshadowed irradiance at [point] (falloff * cone * intensity). */
    public fun irradianceAt(point: Vec2): Float {
        val delta = point - position
        val distance = delta.length()
        var value = falloff.evaluate(distance, radius) * intensity
        if (isSpot && distance > 0f) {
            val dir = direction!!.normalized()
            val cosAngle = delta.dot(dir) / distance
            val cosOuter = cos(coneAngle)
            val cosInner = cos(coneAngle * (1f - coneSoftness.coerceIn(0f, 1f)))
            val cone =
                when {
                    cosAngle >= cosInner -> 1f
                    cosAngle <= cosOuter -> 0f
                    else -> (cosAngle - cosOuter) / (cosInner - cosOuter)
                }
            value *= cone * cone * (3f - 2f * cone)
        }
        return value
    }

    public fun bounds(): RectF = RectF(position.x - radius, position.y - radius, radius * 2f, radius * 2f)
}

/** Directional (sun/moon) light with a shadow direction. */
public data class DirectionalLight2d(
    public val direction: Vec2,
    public val color: Color = Color.WHITE,
    public val intensity: Float = 1f,
    public val shadowLength: Float = 256f,
) {
    init {
        require(direction.lengthSquared() > 0f) { "direction must be non-zero" }
        require(shadowLength > 0f) { "shadowLength must be positive" }
    }

    public val normalizedDirection: Vec2 get() = direction.normalized()
}

/** A shadow-casting segment. Polygons decompose into segments. */
public data class OccluderSegment(
    public val a: Vec2,
    public val b: Vec2,
    public val opacity: Float = 1f,
) {
    init {
        require(opacity in 0f..1f) { "opacity must be in [0, 1]" }
    }

    public val length: Float get() = a.distanceTo(b)

    public companion object {
        public fun fromPolygon(points: List<Vec2>): List<OccluderSegment> {
            require(points.size >= 2) { "polygon needs at least 2 points" }
            return points.indices.map { i ->
                OccluderSegment(points[i], points[(i + 1) % points.size])
            }
        }

        public fun fromRect(rect: RectF): List<OccluderSegment> =
            fromPolygon(
                listOf(
                    Vec2(rect.left, rect.top),
                    Vec2(rect.right, rect.top),
                    Vec2(rect.right, rect.bottom),
                    Vec2(rect.left, rect.bottom),
                ),
            )
    }
}

/** Segment intersection helpers shared by visibility and shadow code. */
public object SegmentMath {
    /** Parameter t along a->b of the crossing with c->d, or null. */
    public fun intersectionT(
        a: Vec2,
        b: Vec2,
        c: Vec2,
        d: Vec2,
    ): Float? {
        val r = b - a
        val s = d - c
        val denom = r.x * s.y - r.y * s.x
        if (denom == 0f) return null
        val qp = c - a
        val t = (qp.x * s.y - qp.y * s.x) / denom
        val u = (qp.x * r.y - qp.y * r.x) / denom
        return if (t in 0f..1f && u in 0f..1f) t else null
    }

    public fun closestPoint(
        a: Vec2,
        b: Vec2,
        point: Vec2,
    ): Vec2 {
        val ab = b - a
        val lengthSq = ab.lengthSquared()
        if (lengthSq == 0f) return a
        val t = ((point - a).dot(ab) / lengthSq).coerceIn(0f, 1f)
        return a + ab * t
    }

    public fun distanceToPoint(
        a: Vec2,
        b: Vec2,
        point: Vec2,
    ): Float = closestPoint(a, b, point).distanceTo(point)

    /** True when segment a-b crosses segment c-d (touching counts). */
    public fun intersects(
        a: Vec2,
        b: Vec2,
        c: Vec2,
        d: Vec2,
    ): Boolean = intersectionT(a, b, c, d) != null
}

/**
 * Exact visibility polygon from a light position: cast rays at every
 * occluder endpoint (plus tiny angular offsets) and at a coarse ring,
 * keep the nearest hit per ray, sort by angle. The polygon is the lit
 * region; everything outside it (within radius) is shadow.
 */
public object VisibilityPolygon {
    public fun compute(
        light: Light2d,
        occluders: List<OccluderSegment>,
        ringSegments: Int = 64,
    ): List<Vec2> {
        val origin = light.position
        val radius = light.radius
        val angles = sortedSetOf<Float>()
        for (i in 0 until ringSegments) {
            angles.add((i.toFloat() / ringSegments) * (2f * PI_F) - PI_F)
        }
        val relevant =
            occluders.filter { segment ->
                SegmentMath.distanceToPoint(segment.a, segment.b, origin) <= radius
            }
        for (segment in relevant) {
            for (endpoint in listOf(segment.a, segment.b)) {
                val angle = atan2(endpoint.y - origin.y, endpoint.x - origin.x)
                angles.add(angle - EPSILON)
                angles.add(angle)
                angles.add(angle + EPSILON)
            }
        }
        val points =
            angles.map { angle ->
                val dir = Vec2(cos(angle), sin(angle))
                val end = origin + dir * radius
                var nearest = radius
                for (segment in relevant) {
                    val t = SegmentMath.intersectionT(origin, end, segment.a, segment.b)
                    if (t != null) {
                        val distance = t * radius
                        if (distance < nearest) nearest = distance
                    }
                }
                origin + dir * nearest
            }
        return points
    }

    /** Point-in-polygon (even-odd) for the visibility polygon. */
    public fun contains(
        polygon: List<Vec2>,
        point: Vec2,
    ): Boolean {
        var inside = false
        var j = polygon.lastIndex
        for (i in polygon.indices) {
            val pi = polygon[i]
            val pj = polygon[j]
            if ((pi.y > point.y) != (pj.y > point.y)) {
                val xAtY = pi.x + (point.y - pi.y) / (pj.y - pi.y) * (pj.x - pi.x)
                if (point.x < xAtY) inside = !inside
            }
            j = i
        }
        return inside
    }

    /** Shadow factor in [0,1]: 1 = fully lit, 0 = fully shadowed. */
    public fun shadowFactor(
        light: Light2d,
        occluders: List<OccluderSegment>,
        point: Vec2,
    ): Float {
        if (!light.castsShadows) return 1f
        var factor = 1f
        for (segment in occluders) {
            if (SegmentMath.intersects(light.position, point, segment.a, segment.b)) {
                // Ignore hits at the point itself (standing on a wall edge).
                val t = SegmentMath.intersectionT(light.position, point, segment.a, segment.b)
                if (t != null && t < 0.999f) factor *= 1f - segment.opacity
            }
        }
        return factor
    }

    private const val PI_F: Float = 3.1415927f
    private const val EPSILON: Float = 0.0001f
}

/**
 * Shadow-volume quads for GPU mask rendering: each occluder segment extrudes
 * away from the light to the light radius, producing one quad (two
 * triangles) in a flat vertex list.
 */
public object ShadowVolumes {
    public fun extrude(
        light: Light2d,
        occluders: List<OccluderSegment>,
    ): List<Vec2> {
        val vertices = mutableListOf<Vec2>()
        for (segment in occluders) {
            if (SegmentMath.distanceToPoint(segment.a, segment.b, light.position) > light.radius) {
                continue
            }
            val aFar = extrudePoint(light, segment.a)
            val bFar = extrudePoint(light, segment.b)
            vertices.add(segment.a)
            vertices.add(segment.b)
            vertices.add(bFar)
            vertices.add(segment.a)
            vertices.add(bFar)
            vertices.add(aFar)
        }
        return vertices
    }

    public fun extrudeDirectional(
        light: DirectionalLight2d,
        occluders: List<OccluderSegment>,
    ): List<Vec2> {
        val offset = light.normalizedDirection * light.shadowLength
        val vertices = mutableListOf<Vec2>()
        for (segment in occluders) {
            vertices.add(segment.a)
            vertices.add(segment.b)
            vertices.add(segment.b + offset)
            vertices.add(segment.a)
            vertices.add(segment.b + offset)
            vertices.add(segment.a + offset)
        }
        return vertices
    }

    private fun extrudePoint(
        light: Light2d,
        point: Vec2,
    ): Vec2 {
        val delta = point - light.position
        val distance = delta.length()
        if (distance == 0f) return point
        return light.position + delta * (light.radius / distance)
    }
}

/**
 * Normal-mapped 2D shading. Normals decode from tangent-space RGB
 * (x right, y down in texture space; [flipY] for OpenGL-style maps).
 * The light direction uses the light's [Light2d.height] as Z.
 */
public object NormalShading {
    public fun decodeNormal(
        r: Float,
        g: Float,
        b: Float,
        flipY: Boolean = false,
    ): Vec2 {
        val x = r * 2f - 1f
        var y = g * 2f - 1f
        if (flipY) y = -y
        val z = b * 2f - 1f
        val length = sqrt(x * x + y * y + z * z)
        if (length == 0f) return Vec2.ZERO
        // Return xy; z is recoverable and exposed via decodeNormalZ.
        return Vec2(x / length, y / length)
    }

    public fun decodeNormalZ(
        r: Float,
        g: Float,
        b: Float,
    ): Float {
        val x = r * 2f - 1f
        val y = g * 2f - 1f
        val z = b * 2f - 1f
        val length = sqrt(x * x + y * y + z * z)
        return if (length == 0f) 1f else z / length
    }

    /** Lambert term for one light at one surface point. */
    public fun lambert(
        light: Light2d,
        point: Vec2,
        normalXY: Vec2,
        normalZ: Float,
    ): Float {
        val delta = light.position - point
        val distance = delta.length()
        if (distance >= light.radius) return 0f
        val lx = delta.x
        val ly = delta.y
        val lz = light.height * light.radius
        val length = sqrt(lx * lx + ly * ly + lz * lz)
        if (length == 0f) return 0f
        val dot =
            (normalXY.x * lx + normalXY.y * ly + normalZ * lz) / length
        return maxOf(0f, dot) * light.falloff.evaluate(distance, light.radius) * light.intensity
    }

    /** Blinn-Phong specular for wet/glossy sprites. */
    public fun specular(
        light: Light2d,
        point: Vec2,
        normalXY: Vec2,
        normalZ: Float,
        shininess: Float,
    ): Float {
        require(shininess > 0f) { "shininess must be positive" }
        val delta = light.position - point
        val distance = delta.length()
        if (distance >= light.radius) return 0f
        val lz = light.height * light.radius
        val length = sqrt(delta.x * delta.x + delta.y * delta.y + lz * lz)
        if (length == 0f) return 0f
        // View direction is +Z (camera looking at the 2D plane).
        val hx = delta.x / length
        val hy = delta.y / length
        val hz = lz / length + 1f
        val hLength = sqrt(hx * hx + hy * hy + hz * hz)
        val dot = (normalXY.x * hx + normalXY.y * hy + normalZ * hz) / hLength
        return maxOf(0f, dot).pow(shininess) *
            light.falloff.evaluate(distance, light.radius) *
            light.intensity
    }
}

/**
 * CPU light accumulation over a world-space rectangle at fixed resolution.
 * Each texel stores summed RGB irradiance (ambient + lights * shadows).
 * The software renderer multiplies sprite color by this buffer; a GPU
 * backend uploads it as a lightmap texture instead.
 */
public class LightAccumulationBuffer(
    public val worldRect: RectF,
    public val resolutionX: Int,
    public val resolutionY: Int,
) {
    init {
        require(resolutionX > 0 && resolutionY > 0) { "resolution must be positive" }
        require(worldRect.width > 0f && worldRect.height > 0f) { "worldRect must be positive" }
    }

    private val rgb: FloatArray = FloatArray(resolutionX * resolutionY * 3)

    public fun clear(ambient: Color) {
        for (i in rgb.indices step 3) {
            rgb[i] = ambient.r
            rgb[i + 1] = ambient.g
            rgb[i + 2] = ambient.b
        }
    }

    public fun texelCenter(
        x: Int,
        y: Int,
    ): Vec2 =
        Vec2(
            worldRect.x + (x + 0.5f) / resolutionX * worldRect.width,
            worldRect.y + (y + 0.5f) / resolutionY * worldRect.height,
        )

    public fun accumulate(
        lights: List<Light2d>,
        occluders: List<OccluderSegment>,
        directional: DirectionalLight2d? = null,
    ) {
        for (y in 0 until resolutionY) {
            for (x in 0 until resolutionX) {
                val point = texelCenter(x, y)
                var r = 0f
                var g = 0f
                var b = 0f
                for (light in lights) {
                    if (!light.bounds().contains(point)) continue
                    val shadow = VisibilityPolygon.shadowFactor(light, occluders, point)
                    if (shadow <= 0f) continue
                    val value = light.irradianceAt(point) * shadow
                    r += light.color.r * value
                    g += light.color.g * value
                    b += light.color.b * value
                }
                if (directional != null) {
                    val shadow = directionalShadow(directional, occluders, point)
                    val value = directional.intensity * shadow
                    r += directional.color.r * value
                    g += directional.color.g * value
                    b += directional.color.b * value
                }
                val index = (y * resolutionX + x) * 3
                rgb[index] += r
                rgb[index + 1] += g
                rgb[index + 2] += b
            }
        }
    }

    private fun directionalShadow(
        light: DirectionalLight2d,
        occluders: List<OccluderSegment>,
        point: Vec2,
    ): Float {
        val towardLight = point - light.normalizedDirection * light.shadowLength
        var factor = 1f
        for (segment in occluders) {
            val t = SegmentMath.intersectionT(point, towardLight, segment.a, segment.b)
            if (t != null && t > 0.001f) factor *= 1f - segment.opacity
        }
        return factor
    }

    /** Bilinear sample at a world point; outside the rect clamps to edge. */
    public fun sample(world: Vec2): Color {
        val fx =
            ((world.x - worldRect.x) / worldRect.width * resolutionX - 0.5f)
                .coerceIn(0f, (resolutionX - 1).toFloat())
        val fy =
            ((world.y - worldRect.y) / worldRect.height * resolutionY - 0.5f)
                .coerceIn(0f, (resolutionY - 1).toFloat())
        val x0 = fx.toInt()
        val y0 = fy.toInt()
        val x1 = minOf(x0 + 1, resolutionX - 1)
        val y1 = minOf(y0 + 1, resolutionY - 1)
        val tx = fx - x0
        val ty = fy - y0

        fun channel(offset: Int): Float {
            val top =
                rgb[(y0 * resolutionX + x0) * 3 + offset] * (1f - tx) +
                    rgb[(y0 * resolutionX + x1) * 3 + offset] * tx
            val bottom =
                rgb[(y1 * resolutionX + x0) * 3 + offset] * (1f - tx) +
                    rgb[(y1 * resolutionX + x1) * 3 + offset] * tx
            return top * (1f - ty) + bottom * ty
        }
        return Color(channel(0), channel(1), channel(2))
    }

    public fun hashHex(): String {
        var hash = -3750763034362895579L
        for (value in rgb) {
            var v = value.toRawBits().toLong()
            repeat(4) {
                hash = hash xor (v and 0xFF)
                hash *= 1099511628211L
                v = v ushr 8
            }
        }
        return hash.toULong().toString(16).padStart(16, '0')
    }
}

/** Flicker/pulse animation for lights (torches, alarms), deterministic. */
public object LightAnimation {
    public fun flicker(
        time: Float,
        seed: Int,
        amount: Float = 0.15f,
    ): Float {
        val phase = seed * 12.9898f
        val noise =
            sin(time * 23.7f + phase) * 0.5f +
                sin(time * 57.3f + phase * 1.7f) * 0.3f +
                sin(time * 131.9f + phase * 2.3f) * 0.2f
        return 1f + noise * amount
    }

    public fun pulse(
        time: Float,
        frequency: Float,
        amount: Float = 0.3f,
    ): Float = 1f + sin(time * frequency * 6.2831855f) * amount

    public fun applyFlicker(
        light: Light2d,
        time: Float,
        seed: Int,
        amount: Float = 0.15f,
    ): Light2d = light.copy(intensity = light.intensity * flicker(time, seed, amount))
}
