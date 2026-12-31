package dev.ma3d.render

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class MeshTest {
    @Test
    public fun cubeGeometry() {
        val cube = Mesh.cube(2f)
        assertEquals(24, cube.vertices.size)
        assertEquals(12, cube.triangleCount)
        assertEquals(24f, cube.surfaceArea(), 1e-4f)
        assertTrue(abs(cube.signedVolume()) > 7.9f, "cube volume: ${cube.signedVolume()}")
        assertTrue(cube.bounds.radius in 1.7f..1.9f, "ritter radius: ${cube.bounds.radius}")
    }

    @Test
    public fun sphereAndCylinder() {
        val sphere = Mesh.sphere(1f, 32, 24)
        assertTrue(sphere.surfaceArea() in 12f..12.7f, "sphere area: ${sphere.surfaceArea()}")
        val cylinder = Mesh.cylinder(1f, 2f, 24)
        assertTrue(cylinder.surfaceArea() in 17f..19.5f, "cylinder area: ${cylinder.surfaceArea()}")
        val plane = Mesh.plane(10f, 10f, 4, 4)
        assertEquals(32, plane.triangleCount)
        assertEquals(100f, plane.surfaceArea(), 1e-4f)
    }

    @Test
    public fun weldingMergesVertices() {
        val cube = Mesh.cube(1f)
        val welded = cube.welded()
        assertEquals(8, welded.vertices.size)
        assertEquals(12, welded.triangleCount)
    }

    @Test
    public fun boundingSphereContainsPoints() {
        val points =
            listOf(
                Vec3(0f, 0f, 0f),
                Vec3(2f, 0f, 0f),
                Vec3(0f, 3f, 0f),
                Vec3(0f, 0f, -1f),
            )
        val sphere = BoundingSphere.ofPoints(points)
        for (point in points) {
            assertTrue(sphere.center.distanceTo(point) <= sphere.radius + 1e-5f)
        }
        val moved = sphere.transformed(Mat4.translation(Vec3(10f, 0f, 0f)))
        assertEquals(sphere.center.x + 10f, moved.center.x, 1e-5f)
    }

    @Test
    public fun frustumCulling() {
        val view = Mat4.translation(Vec3(0f, 0f, -5f))
        val projection = Mat4.perspective(1.0f, 1.5f, 0.1f, 100f)
        val frustum = Frustum.fromViewProjection(projection * view)
        assertTrue(frustum.contains(Vec3(0f, 0f, 0f)))
        assertTrue(!frustum.contains(Vec3(0f, 0f, 10f)))
        assertTrue(frustum.intersects(BoundingSphere(Vec3(0f, 0f, 0f), 1f)))
        assertTrue(!frustum.intersects(BoundingSphere(Vec3(50f, 0f, 0f), 1f)))

        val items =
            listOf(
                RenderItem(MeshId(1), MaterialId(1), Mat4.IDENTITY, BoundingSphere(Vec3(0f, 0f, 0f), 1f)),
                RenderItem(MeshId(1), MaterialId(1), Mat4.IDENTITY, BoundingSphere(Vec3(50f, 0f, 0f), 1f)),
                RenderItem(
                    MeshId(2),
                    MaterialId(1),
                    Mat4.IDENTITY,
                    BoundingSphere(Vec3(0f, 0f, -2f), 1f),
                    transparent = true,
                ),
            )
        val culled = RenderPipeline.cull(items, frustum, Vec3(0f, 0f, 5f))
        assertEquals(1, culled.culledCount)
        assertEquals(1, culled.opaque.size)
        assertEquals(1, culled.transparent.size)

        val batches = RenderPipeline.instanceBatches(items)
        assertEquals(2, batches.size)
        assertEquals(2, batches.first { it.mesh == MeshId(1) }.instanceCount)
    }

    @Test
    public fun colorSpaceConversions() {
        val color = Color(0.2f, 0.5f, 0.8f)
        val roundtrip = ColorSpace.toLinear(ColorSpace.toSrgb(color))
        assertEquals(color.r, roundtrip.r, 1e-5f)
        assertEquals(color.g, roundtrip.g, 1e-5f)
        assertEquals(color.b, roundtrip.b, 1e-5f)

        val over = ColorSpace.over(Color(1f, 0f, 0f, 0.5f), Color(0f, 0f, 1f, 1f))
        assertEquals(0.5f, over.r, 1e-5f)
        assertEquals(0.5f, over.b, 1e-5f)
        assertEquals(1f, over.a, 1e-5f)

        val red = ColorSpace.fromHsv(0f, 1f, 1f)
        assertEquals(1f, red.r, 1e-5f)
        assertEquals(0f, red.g, 1e-5f)
        val daylight = ColorSpace.fromKelvin(6500f)
        assertTrue(daylight.r > 0.9f && daylight.b > 0.9f)
        val candle = ColorSpace.fromKelvin(1800f)
        assertTrue(candle.r > candle.b)

        val packed = ColorSpace.packArgb(Color(1f, 0.5f, 0f, 1f))
        val unpacked = ColorSpace.unpackArgb(packed)
        assertEquals(1f, unpacked.r, 0.01f)
        assertEquals(0.5f, unpacked.g, 0.01f)
    }
}
