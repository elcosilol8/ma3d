package dev.ma3d.render

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Interleaved vertex for the mesh model (position/normal/uv/tangent/color). */
public data class Vertex(
    public val position: Vec3,
    public val normal: Vec3 = Vec3.UP,
    public val uv: Vec2 = Vec2.ZERO,
    public val tangent: Vec3 = Vec3.UNIT_X,
    public val color: Color = Color.WHITE,
)

/** Bounding sphere in local space. */
public data class BoundingSphere(
    public val center: Vec3,
    public val radius: Float,
) {
    init {
        require(radius >= 0f) { "radius must be >= 0" }
    }

    public fun transformed(matrix: Mat4): BoundingSphere {
        val worldCenter = matrix.transformPoint(center)
        // Conservative scale: longest basis column length.
        var maxScale = 0f
        for (col in 0..2) {
            val column = Vec3(matrix[0, col], matrix[1, col], matrix[2, col])
            maxScale = max(maxScale, column.length())
        }
        return BoundingSphere(worldCenter, radius * maxScale)
    }

    public fun overlaps(other: BoundingSphere): Boolean = center.distanceTo(other.center) <= radius + other.radius

    public companion object {
        /** AABB-center bounding sphere: guaranteed to contain every point. */
        public fun ofPoints(points: List<Vec3>): BoundingSphere {
            require(points.isNotEmpty()) { "ofPoints needs points" }
            var lo = points[0]
            var hi = points[0]
            for (p in points) {
                lo = lo.componentMin(p)
                hi = hi.componentMax(p)
            }
            val center = (lo + hi) * 0.5f
            var radius = 0f
            for (p in points) {
                radius = max(radius, center.distanceTo(p))
            }
            return BoundingSphere(center, radius)
        }
    }
}

public fun Vec3.distanceSquaredTo(other: Vec3): Float = (this - other).lengthSquared()

/** CPU mesh: vertices + triangle indices, with bounds and procedural builders. */
public class Mesh(
    public val vertices: List<Vertex>,
    public val indices: List<Int>,
    public val name: String = "",
) {
    init {
        require(indices.size % 3 == 0) { "indices must be triangles" }
        require(indices.all { it in vertices.indices }) { "index out of range" }
    }

    public val triangleCount: Int get() = indices.size / 3
    public val bounds: BoundingSphere by lazy {
        BoundingSphere.ofPoints(vertices.map { it.position })
    }

    public fun surfaceArea(): Float {
        var total = 0f
        for (tri in 0 until triangleCount) {
            val a = vertices[indices[tri * 3]].position
            val b = vertices[indices[tri * 3 + 1]].position
            val c = vertices[indices[tri * 3 + 2]].position
            total += (b - a).cross(c - a).length() * 0.5f
        }
        return total
    }

    /** Signed volume (positive for outward-wound closed meshes). */
    public fun signedVolume(): Float {
        var total = 0f
        for (tri in 0 until triangleCount) {
            val a = vertices[indices[tri * 3]].position
            val b = vertices[indices[tri * 3 + 1]].position
            val c = vertices[indices[tri * 3 + 2]].position
            total += a.dot(b.cross(c)) / 6f
        }
        return total
    }

    public fun transformed(matrix: Mat4): Mesh =
        Mesh(
            vertices.map { vertex ->
                vertex.copy(
                    position = matrix.transformPoint(vertex.position),
                    normal =
                        matrix.transformDirection(vertex.normal).let {
                            if (it.lengthSquared() == 0f) Vec3.UP else it.normalized()
                        },
                )
            },
            indices,
            name,
        )

    /** Welds vertices closer than [epsilon] (quantized hashing). */
    public fun welded(epsilon: Float = 1e-5f): Mesh {
        require(epsilon > 0f) { "epsilon must be positive" }
        val keyToIndex = mutableMapOf<Triple<Long, Long, Long>, Int>()
        val remap = IntArray(vertices.size)
        val newVertices = mutableListOf<Vertex>()
        for ((index, vertex) in vertices.withIndex()) {
            val key =
                Triple(
                    kotlin.math.round(vertex.position.x / epsilon).toLong(),
                    kotlin.math.round(vertex.position.y / epsilon).toLong(),
                    kotlin.math.round(vertex.position.z / epsilon).toLong(),
                )
            val existing = keyToIndex[key]
            if (existing == null) {
                keyToIndex[key] = newVertices.size
                remap[index] = newVertices.size
                newVertices.add(vertex)
            } else {
                remap[index] = existing
            }
        }
        val newIndices = mutableListOf<Int>()
        for (tri in 0 until triangleCount) {
            val a = remap[indices[tri * 3]]
            val b = remap[indices[tri * 3 + 1]]
            val c = remap[indices[tri * 3 + 2]]
            if (a != b && b != c && a != c) {
                newIndices.addAll(listOf(a, b, c))
            }
        }
        return Mesh(newVertices, newIndices, name)
    }

    public companion object {
        public fun cube(size: Float = 1f): Mesh {
            val h = size / 2f
            val faces =
                listOf(
                    Triple(Vec3.UNIT_X, Vec3(0f, 0f, -1f), Vec3(0f, 1f, 0f)),
                    Triple(-Vec3.UNIT_X, Vec3(0f, 0f, 1f), Vec3(0f, 1f, 0f)),
                    Triple(Vec3.UNIT_Y, Vec3(1f, 0f, 0f), Vec3(0f, 0f, -1f)),
                    Triple(-Vec3.UNIT_Y, Vec3(1f, 0f, 0f), Vec3(0f, 0f, 1f)),
                    Triple(Vec3.UNIT_Z, Vec3(1f, 0f, 0f), Vec3(0f, 1f, 0f)),
                    Triple(-Vec3.UNIT_Z, Vec3(-1f, 0f, 0f), Vec3(0f, 1f, 0f)),
                )
            val vertices = mutableListOf<Vertex>()
            val indices = mutableListOf<Int>()
            for ((normal, tangent, bitangent) in faces) {
                val base = vertices.size
                val corners = listOf(-1f to -1f, 1f to -1f, 1f to 1f, -1f to 1f)
                for ((u, v) in corners) {
                    val position = (normal + tangent * u + bitangent * v) * h
                    vertices.add(
                        Vertex(
                            position = position,
                            normal = normal,
                            uv = Vec2((u + 1f) / 2f, (v + 1f) / 2f),
                            tangent = tangent,
                        ),
                    )
                }
                indices.addAll(listOf(base, base + 1, base + 2, base, base + 2, base + 3))
            }
            return Mesh(vertices, indices, "cube")
        }

        public fun plane(
            width: Float,
            depth: Float,
            segmentsX: Int = 1,
            segmentsZ: Int = 1,
        ): Mesh {
            require(segmentsX >= 1 && segmentsZ >= 1) { "segments must be >= 1" }
            val vertices = mutableListOf<Vertex>()
            for (z in 0..segmentsZ) {
                for (x in 0..segmentsX) {
                    val u = x.toFloat() / segmentsX
                    val v = z.toFloat() / segmentsZ
                    vertices.add(
                        Vertex(
                            position = Vec3((u - 0.5f) * width, 0f, (v - 0.5f) * depth),
                            normal = Vec3.UP,
                            uv = Vec2(u, v),
                        ),
                    )
                }
            }
            val indices = mutableListOf<Int>()
            val stride = segmentsX + 1
            for (z in 0 until segmentsZ) {
                for (x in 0 until segmentsX) {
                    val a = z * stride + x
                    val b = a + 1
                    val c = a + stride
                    val d = c + 1
                    indices.addAll(listOf(a, c, b, b, c, d))
                }
            }
            return Mesh(vertices, indices, "plane")
        }

        public fun sphere(
            radius: Float,
            widthSegments: Int = 24,
            heightSegments: Int = 16,
        ): Mesh {
            require(widthSegments >= 3 && heightSegments >= 2) { "segments too small" }
            val vertices = mutableListOf<Vertex>()
            for (y in 0..heightSegments) {
                val v = y.toFloat() / heightSegments
                val phi = v * Math.PI.toFloat()
                for (x in 0..widthSegments) {
                    val u = x.toFloat() / widthSegments
                    val theta = u * 2f * Math.PI.toFloat()
                    val dir =
                        Vec3(
                            kotlin.math.sin(phi) * kotlin.math.cos(theta),
                            kotlin.math.cos(phi),
                            kotlin.math.sin(phi) * kotlin.math.sin(theta),
                        )
                    vertices.add(Vertex(dir * radius, dir, Vec2(u, v)))
                }
            }
            val indices = mutableListOf<Int>()
            val stride = widthSegments + 1
            for (y in 0 until heightSegments) {
                for (x in 0 until widthSegments) {
                    val a = y * stride + x
                    val b = a + 1
                    val c = a + stride
                    val d = c + 1
                    indices.addAll(listOf(a, c, b, b, c, d))
                }
            }
            return Mesh(vertices, indices, "sphere")
        }

        /** Cylinder along Y, capped optionally. */
        public fun cylinder(
            radius: Float,
            height: Float,
            radialSegments: Int = 20,
            capped: Boolean = true,
        ): Mesh {
            require(radialSegments >= 3) { "radialSegments must be >= 3" }
            val vertices = mutableListOf<Vertex>()
            val indices = mutableListOf<Int>()
            for (y in 0..1) {
                val py = (y - 0.5f) * height
                for (x in 0..radialSegments) {
                    val theta = x.toFloat() / radialSegments * 2f * Math.PI.toFloat()
                    val dir = Vec3(kotlin.math.cos(theta), 0f, kotlin.math.sin(theta))
                    vertices.add(
                        Vertex(
                            Vec3(dir.x * radius, py, dir.z * radius),
                            dir,
                            Vec2(x.toFloat() / radialSegments, y.toFloat()),
                        ),
                    )
                }
            }
            val stride = radialSegments + 1
            for (x in 0 until radialSegments) {
                val a = x
                val b = a + 1
                val c = a + stride
                val d = c + 1
                indices.addAll(listOf(a, c, b, b, c, d))
            }
            if (capped) {
                for (top in listOf(true, false)) {
                    val centerIndex = vertices.size
                    val py = if (top) height / 2f else -height / 2f
                    val normal = if (top) Vec3.UP else -Vec3.UP
                    vertices.add(Vertex(Vec3(0f, py, 0f), normal, Vec2(0.5f, 0.5f)))
                    val ringStart = vertices.size
                    for (x in 0..radialSegments) {
                        val theta = x.toFloat() / radialSegments * 2f * Math.PI.toFloat()
                        vertices.add(
                            Vertex(
                                Vec3(kotlin.math.cos(theta) * radius, py, kotlin.math.sin(theta) * radius),
                                normal,
                                Vec2(0.5f + kotlin.math.cos(theta) * 0.5f, 0.5f + kotlin.math.sin(theta) * 0.5f),
                            ),
                        )
                    }
                    for (x in 0 until radialSegments) {
                        if (top) {
                            indices.addAll(listOf(centerIndex, ringStart + x + 1, ringStart + x))
                        } else {
                            indices.addAll(listOf(centerIndex, ringStart + x, ringStart + x + 1))
                        }
                    }
                }
            }
            return Mesh(vertices, indices, "cylinder")
        }
    }
}

/** View frustum as 6 planes extracted from a view-projection matrix (Gribb-Hartmann). */
public class Frustum private constructor(
    private val planes: Array<FloatArray>,
) {
    /** Signed distance from [point] to plane [index] (positive = inside). */
    public fun planeDistance(
        index: Int,
        point: Vec3,
    ): Float {
        val p = planes[index]
        return p[0] * point.x + p[1] * point.y + p[2] * point.z + p[3]
    }

    public fun contains(point: Vec3): Boolean = (0..5).all { planeDistance(it, point) >= 0f }

    public fun intersects(sphere: BoundingSphere): Boolean = (0..5).all { planeDistance(it, sphere.center) >= -sphere.radius }

    /** Conservative AABB test via the p-vertex of each plane. */
    public fun intersects(
        min: Vec3,
        max: Vec3,
    ): Boolean {
        for (i in 0..5) {
            val p = planes[i]
            val px = if (p[0] >= 0f) max.x else min.x
            val py = if (p[1] >= 0f) max.y else min.y
            val pz = if (p[2] >= 0f) max.z else min.z
            if (p[0] * px + p[1] * py + p[2] * pz + p[3] < 0f) return false
        }
        return true
    }

    public companion object {
        public fun fromViewProjection(vp: Mat4): Frustum {
            // Rows of VP; plane = row3 +/- row_i, normalized.
            fun row(r: Int): FloatArray = floatArrayOf(vp[r, 0], vp[r, 1], vp[r, 2], vp[r, 3])
            val rows = Array(4) { row(it) }

            fun combine(
                rowIndex: Int,
                sign: Float,
            ): FloatArray =
                FloatArray(4) { col ->
                    rows[3][col] + sign * rows[rowIndex][col]
                }
            val raw =
                arrayOf(
                    combine(0, 1f),
                    combine(0, -1f),
                    combine(1, 1f),
                    combine(1, -1f),
                    combine(2, 1f),
                    combine(2, -1f),
                )
            for (plane in raw) {
                val len = sqrt(plane[0] * plane[0] + plane[1] * plane[1] + plane[2] * plane[2])
                if (len > 0f) {
                    for (i in 0..3) plane[i] /= len
                }
            }
            return Frustum(raw)
        }
    }
}

/** One renderable instance submitted for culling/batching. */
public data class RenderItem(
    public val mesh: MeshId,
    public val material: MaterialId,
    public val modelMatrix: Mat4,
    public val bounds: BoundingSphere,
    public val tint: Color = Color.WHITE,
    public val transparent: Boolean = false,
    public val castShadow: Boolean = true,
)

/** Result of culling + sorting: opaque front-to-back, transparent back-to-front. */
public data class CulledScene(
    public val opaque: List<RenderItem>,
    public val transparent: List<RenderItem>,
    public val culledCount: Int,
)

/** Frustum culling, LOD selection and draw sorting/batch planning. */
public object RenderPipeline {
    public fun cull(
        items: List<RenderItem>,
        frustum: Frustum,
        cameraPosition: Vec3,
    ): CulledScene {
        val visible = items.filter { frustum.intersects(it.bounds) }
        val opaque =
            visible
                .filter { !it.transparent }
                .sortedBy { it.bounds.center.distanceSquaredTo(cameraPosition) }
        val transparent =
            visible
                .filter { it.transparent }
                .sortedByDescending { it.bounds.center.distanceSquaredTo(cameraPosition) }
        return CulledScene(opaque, transparent, items.size - visible.size)
    }

    /** LOD index by screen-space size estimate: 0 = highest detail. */
    public fun lodFor(
        item: RenderItem,
        cameraPosition: Vec3,
        lodDistances: FloatArray,
    ): Int {
        val distance = item.bounds.center.distanceTo(cameraPosition)
        val angularSize = item.bounds.radius / max(distance, 0.001f)
        var lod = 0
        for (threshold in lodDistances) {
            if (angularSize < threshold) lod++ else break
        }
        return lod
    }

    /** Groups consecutive same mesh+material items into instanced batches. */
    public fun instanceBatches(items: List<RenderItem>): List<InstanceBatch> {
        if (items.isEmpty()) return emptyList()
        val grouped = items.groupBy { it.mesh to it.material }
        return grouped.entries
            .sortedWith(compareBy({ it.key.first.value }, { it.key.second.value }))
            .map { (key, group) ->
                InstanceBatch(key.first, key.second, group.map { it.modelMatrix }, group.map { it.tint })
            }
    }

    /** Shadow casters within [lightRange] of the light position. */
    public fun shadowCasters(
        items: List<RenderItem>,
        lightPosition: Vec3,
        lightRange: Float,
    ): List<RenderItem> =
        items.filter {
            it.castShadow && it.bounds.center.distanceTo(lightPosition) <= lightRange + it.bounds.radius
        }
}

public data class InstanceBatch(
    public val mesh: MeshId,
    public val material: MaterialId,
    public val transforms: List<Mat4>,
    public val tints: List<Color>,
) {
    public val instanceCount: Int get() = transforms.size
}

/** Color-space helpers (linear <-> sRGB, luminance, HSV, blending). */
public object ColorSpace {
    public fun linearToSrgb(value: Float): Float {
        val v = value.coerceIn(0f, 1f)
        return if (v <= 0.0031308f) v * 12.92f else 1.055f * v.pow(1f / 2.4f) - 0.055f
    }

    public fun srgbToLinear(value: Float): Float {
        val v = value.coerceIn(0f, 1f)
        return if (v <= 0.04045f) v / 12.92f else ((v + 0.055f) / 1.055f).pow(2.4f)
    }

    public fun toSrgb(color: Color): Color =
        Color(
            linearToSrgb(color.r),
            linearToSrgb(color.g),
            linearToSrgb(color.b),
            color.a,
        )

    public fun toLinear(color: Color): Color =
        Color(
            srgbToLinear(color.r),
            srgbToLinear(color.g),
            srgbToLinear(color.b),
            color.a,
        )

    public fun luminance(color: Color): Float = 0.2126f * color.r + 0.7152f * color.g + 0.0722f * color.b

    /** Alpha-over compositing (premultiplied math on straight-alpha inputs). */
    public fun over(
        foreground: Color,
        background: Color,
    ): Color {
        val outAlpha = foreground.a + background.a * (1f - foreground.a)
        if (outAlpha == 0f) return Color.TRANSPARENT

        fun channel(
            f: Float,
            b: Float,
        ): Float = (f * foreground.a + b * background.a * (1f - foreground.a)) / outAlpha
        return Color(
            channel(foreground.r, background.r),
            channel(foreground.g, background.g),
            channel(foreground.b, background.b),
            outAlpha,
        )
    }

    /** HSV (h in degrees 0..360, s/v in 0..1) to RGB. */
    public fun fromHsv(
        hueDegrees: Float,
        saturation: Float,
        value: Float,
    ): Color {
        val h = ((hueDegrees % 360f) + 360f) % 360f / 60f
        val s = saturation.coerceIn(0f, 1f)
        val v = value.coerceIn(0f, 1f)
        val c = v * s
        val x = c * (1f - abs(h % 2f - 1f))
        val m = v - c
        val (r, g, b) =
            when {
                h < 1f -> Triple(c, x, 0f)
                h < 2f -> Triple(x, c, 0f)
                h < 3f -> Triple(0f, c, x)
                h < 4f -> Triple(0f, x, c)
                h < 5f -> Triple(x, 0f, c)
                else -> Triple(c, 0f, x)
            }
        return Color(r + m, g + m, b + m)
    }

    /** Temperature (Kelvin, Tanner Helland approximation) to RGB tint. */
    public fun fromKelvin(kelvin: Float): Color {
        val t = kelvin.coerceIn(1000f, 40000f) / 100f
        val r = if (t <= 66f) 255f else 329.698727446f * (t - 60f).pow(-0.1332047372f)
        val g =
            if (t <= 66f) {
                99.4708025861f * kotlin.math.ln(t) - 161.1195681661f
            } else {
                288.1221695283f * (t - 60f).pow(-0.0755148492f)
            }
        val b =
            when {
                t >= 66f -> 255f
                t <= 19f -> 0f
                else -> 138.5177312231f * kotlin.math.ln(t - 10f) - 305.0447927307f
            }
        return Color(
            (r / 255f).coerceIn(0f, 1f),
            (g / 255f).coerceIn(0f, 1f),
            (b / 255f).coerceIn(0f, 1f),
        )
    }

    public fun packArgb(color: Color): Int {
        val c = color.clamped()
        return ((c.a * 255f).toInt() shl 24) or ((c.r * 255f).toInt() shl 16) or
            ((c.g * 255f).toInt() shl 8) or (c.b * 255f).toInt()
    }

    public fun unpackArgb(argb: Int): Color =
        Color(
            ((argb shr 16) and 0xFF) / 255f,
            ((argb shr 8) and 0xFF) / 255f,
            (argb and 0xFF) / 255f,
            ((argb ushr 24) and 0xFF) / 255f,
        )

    public fun minComponent(color: Color): Float = min(color.r, min(color.g, color.b))
}

private fun Float.pow(exponent: Float): Float = Math.pow(toDouble(), exponent.toDouble()).toFloat()
