package dev.ma3d.math

import kotlin.math.PI
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class MeshProcessingTest {
    @Test
    public fun boxTopologyVolumeAndNormals() {
        val box = TriangleMesh.box(2f, 2f, 2f)
        val topology = MeshAnalysis.topology(box)
        assertEquals(8, topology.vertexCount)
        assertEquals(12, topology.triangleCount)
        assertEquals(18, topology.edgeCount)
        assertEquals(2, topology.eulerCharacteristic)
        assertTrue(topology.isClosedManifold)
        assertEquals(0, topology.genus)
        assertEquals(8.0, box.signedVolume(), 1e-5)
        assertEquals(24.0, box.surfaceArea(), 1e-5)
        val normals = MeshAnalysis.vertexNormals(box)
        for (i in 0 until box.vertexCount) {
            val length = Vec3(normals[i * 3], normals[i * 3 + 1], normals[i * 3 + 2]).length()
            assertEquals(1f, length, 1e-5f)
            // Corner normals point away from centre.
            val vertex = box.vertex(i)
            val dot =
                vertex.x * normals[i * 3] + vertex.y * normals[i * 3 + 1] +
                    vertex.z * normals[i * 3 + 2]
            assertTrue(dot > 0f)
        }
        val bounds = box.bounds()
        assertEquals(Vec3(-1f, -1f, -1f), bounds.min)
        assertEquals(Vec3(1f, 1f, 1f), bounds.max)
    }

    @Test
    public fun sphereApproximatesAnalyticValues() {
        val sphere = TriangleMesh.uvSphere(radius = 2f, widthSegments = 48, heightSegments = 32)
        val expectedArea = 4.0 * PI * 4.0
        val expectedVolume = 4.0 / 3.0 * PI * 8.0
        assertEquals(expectedArea, sphere.surfaceArea(), expectedArea * 0.01)
        assertEquals(abs(expectedVolume), abs(sphere.signedVolume()), expectedVolume * 0.01)
        // Normals align with radial direction.
        val normals = MeshAnalysis.vertexNormals(sphere)
        var minAlignment = 1f
        for (i in 0 until sphere.vertexCount) {
            val vertex = sphere.vertex(i)
            if (vertex.length() < 1e-6f) continue
            val radial = vertex.normalized()
            val alignment =
                radial.x * normals[i * 3] + radial.y * normals[i * 3 + 1] +
                    radial.z * normals[i * 3 + 2]
            minAlignment = minOf(minAlignment, alignment)
        }
        assertTrue(minAlignment > 0.95f, "normal alignment $minAlignment")
    }

    @Test
    public fun simplificationReducesTrianglesPreservingShape() {
        val sphere = TriangleMesh.uvSphere(radius = 1f, widthSegments = 32, heightSegments = 24)
        val simplified = MeshSimplifier.simplify(sphere, targetTriangles = 200)
        assertTrue(
            simplified.triangleCount <= 220,
            "simplified to ${simplified.triangleCount} from ${sphere.triangleCount}",
        )
        // Volume and area stay close.
        assertEquals(
            abs(sphere.signedVolume()),
            abs(simplified.signedVolume()),
            abs(sphere.signedVolume()) * 0.15,
        )
        assertEquals(sphere.surfaceArea(), simplified.surfaceArea(), sphere.surfaceArea() * 0.08)
        // Deterministic.
        val again = MeshSimplifier.simplify(sphere, targetTriangles = 200)
        assertEquals(simplified.fingerprint(), again.fingerprint())
        // LOD chain decreases monotonically.
        val chain = MeshSimplifier.lodChain(sphere, levels = 4, ratio = 0.5)
        assertEquals(4, chain.size)
        for (i in 1 until chain.size) {
            assertTrue(chain[i].triangleCount < chain[i - 1].triangleCount)
        }
        // Already-small mesh returned as-is.
        val box = TriangleMesh.box(1f, 1f, 1f)
        assertEquals(box.triangleCount, MeshSimplifier.simplify(box, 100).triangleCount)
    }

    @Test
    public fun smoothingReducesNoiseTaubinPreservesVolume() {
        val sphere = TriangleMesh.uvSphere(radius = 1f, widthSegments = 24, heightSegments = 18)
        val random = Pcg32(4)
        val noisyPositions = sphere.positions.copyOf()
        for (i in noisyPositions.indices) {
            noisyPositions[i] += (random.nextFloat() - 0.5f) * 0.05f
        }
        val noisy = TriangleMesh(noisyPositions, sphere.indices.copyOf())

        fun radialVariance(mesh: TriangleMesh): Double {
            val radii = (0 until mesh.vertexCount).map { mesh.vertex(it).length().toDouble() }
            val mean = radii.average()
            return radii.sumOf { (it - mean) * (it - mean) } / radii.size
        }
        val taubin = MeshAnalysis.taubinSmooth(noisy, iterations = 10, pinBoundary = false)
        val laplacian = MeshAnalysis.laplacianSmooth(noisy, iterations = 20, pinBoundary = false)
        assertTrue(radialVariance(taubin) < radialVariance(noisy) * 0.3)
        // Taubin shrinks much less than Laplacian at similar smoothness.
        val taubinVolume = abs(taubin.signedVolume())
        val laplacianVolume = abs(laplacian.signedVolume())
        assertTrue(
            taubinVolume > laplacianVolume,
            "taubin volume $taubinVolume vs laplacian $laplacianVolume",
        )
    }

    @Test
    public fun tangentsAreOrthogonalToNormals() {
        // Flat quad in XZ plane, +Y normal, UVs matching axes.
        val positions =
            floatArrayOf(
                0f,
                0f,
                0f,
                1f,
                0f,
                0f,
                1f,
                0f,
                1f,
                0f,
                0f,
                1f,
            )
        val indices = intArrayOf(0, 2, 1, 0, 3, 2)
        val uvs = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
        val mesh = TriangleMesh(positions, indices)
        val normals = MeshAnalysis.vertexNormals(mesh)
        val tangents = MeshAnalysis.tangents(mesh, uvs, normals)
        for (i in 0 until 4) {
            val tangent = Vec3(tangents[i * 4], tangents[i * 4 + 1], tangents[i * 4 + 2])
            val normal = Vec3(normals[i * 3], normals[i * 3 + 1], normals[i * 3 + 2])
            assertEquals(1f, tangent.length(), 1e-5f)
            assertEquals(0f, tangent.dot(normal), 1e-5f)
            assertTrue(abs(tangents[i * 4 + 3]) == 1f)
        }
        // Boundary detection: every quad vertex is on the boundary.
        assertTrue(MeshAnalysis.boundaryVertices(mesh).all { it })
        val topology = MeshAnalysis.topology(mesh)
        assertEquals(4, topology.boundaryEdgeCount)
        assertTrue(!topology.isClosedManifold)
    }
}
