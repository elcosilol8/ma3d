package dev.ma3d.content

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Wave 9 FBX scene extraction against a Blender-shaped fixture
 * and cook pipeline depth (parallel executor, artifact store,
 * snapshot diff, budgets, scheduling).
 */
public class Wave9FbxCookTest {
    @Test
    public fun blenderFixtureSceneExtracts() {
        val scene = FbxSceneImporter.parse(FbxDccFixture.blenderLike())
        assertTrue(scene.creator.contains("Blender"), scene.creator)
        assertEquals(100.0, scene.unitScaleFactor)
        assertEquals(1, scene.upAxis)
        assertEquals(3, scene.nodes.size)
        val root = scene.node("Root")!!
        val cube = scene.node("Cube")!!
        val lamp = scene.node("Lamp")!!
        assertEquals(root.id, cube.parentId)
        assertEquals(cube.id, lamp.parentId)
        assertEquals(listOf(root), scene.roots())
        // Root at y=1, cube at (2,0,-3): world (2,1,-3).
        assertEquals(2f, cube.worldPosition.x, 0.001f)
        assertEquals(1f, cube.worldPosition.y, 0.001f)
        assertEquals(-3f, cube.worldPosition.z, 0.001f)
        assertTrue(cube.geometryId != null)
        assertEquals(2, cube.materialIds.size)
        val description = scene.describe()
        assertTrue(description.contains("Cube"), description)
    }

    @Test
    public fun geometryLayersResolve() {
        val scene = FbxSceneImporter.parse(FbxDccFixture.blenderLike())
        val geometry = scene.geometries.values.single()
        assertEquals(8, geometry.positions.size)
        assertEquals(6, geometry.polygons.size)
        assertEquals(12, geometry.triangleCount)
        assertEquals(24, geometry.cornerNormals.size)
        assertEquals(24, geometry.cornerUvs.size)
        // First polygon is the -Z face: all corner normals -Z.
        for (corner in 0 until 4) {
            assertEquals(-1f, geometry.cornerNormals[corner].z, 0.001f)
        }
        // Top face (polygon 4) uses material slot 1.
        assertEquals(1, geometry.polygonMaterials[4])
        assertEquals(0, geometry.polygonMaterials[0])
        val groups = geometry.materialGroups()
        assertEquals(setOf(0, 1), groups.keys)
        val mesh = geometry.toMeshData()
        assertEquals(24, mesh.positions.size)
        assertEquals(36, mesh.indices.size)
        assertEquals(24, mesh.normals.size)
    }

    @Test
    public fun materialsAndTexturesLink() {
        val scene = FbxSceneImporter.parse(FbxDccFixture.blenderLike())
        val material = scene.materials.values.first { it.name == "CubeMaterial" }
        assertEquals(0.8f, material.diffuseColor.x, 0.001f)
        assertEquals(32.0, material.shininess)
        assertTrue(material.diffuseTextureId != null)
        val texture = scene.textures.getValue(material.diffuseTextureId!!)
        assertTrue(texture.fileName.endsWith("cube_diffuse.png"), texture.fileName)
        assertEquals("textures/cube_diffuse.png", texture.relativeFileName)
        val top = scene.materials.values.first { it.name == "TopMaterial" }
        assertEquals(0.75, top.opacity)
    }

    @Test
    public fun animationSamples() {
        val scene = FbxSceneImporter.parse(FbxDccFixture.blenderLike())
        assertEquals(1, scene.animations.size)
        val stack = scene.animations[0]
        assertEquals("Take 001", stack.name)
        assertEquals(0.0, stack.startSeconds, 0.001)
        assertEquals(2.0, stack.stopSeconds, 0.001)
        val cube = scene.node("Cube")!!
        val atStart = stack.sample(0.0).getValue(cube.id)
        assertEquals(2f, atStart.translation.x, 0.001f)
        assertEquals(90f, atStart.rotationEulerDegrees.y, 0.001f)
        val atMiddle = stack.sample(1.0).getValue(cube.id)
        assertEquals(4f, atMiddle.translation.x, 0.001f)
        assertEquals(1f, atMiddle.translation.y, 0.001f)
        assertEquals(180f, atMiddle.rotationEulerDegrees.y, 0.001f)
        val atEnd = stack.sample(5.0).getValue(cube.id)
        assertEquals(2f, atEnd.translation.x, 0.001f)
        assertEquals(270f, atEnd.rotationEulerDegrees.y, 0.001f)
    }

    @Test
    public fun fixtureRoundTripsAtVersion7500() {
        val scene = FbxSceneImporter.parse(FbxDccFixture.blenderLike(version = 7500))
        assertEquals(3, scene.nodes.size)
        assertEquals(1, scene.animations.size)
    }

    @Test
    public fun transformRotationOrders() {
        val identity = FbxTransform().toMatrix()
        assertEquals(1f, identity[0, 0], 0.001f)
        val yaw90 =
            FbxTransform(rotationEulerDegrees = dev.ma3d.math.Vec3(0f, 90f, 0f)).toMatrix()
        val rotated = yaw90.transformPoint(dev.ma3d.math.Vec3(1f, 0f, 0f))
        assertTrue(abs(rotated.z + 1f) < 0.001f, "rotated=$rotated")
        for (order in FbxRotationOrder.entries) {
            val matrix =
                FbxTransform(
                    rotationEulerDegrees = dev.ma3d.math.Vec3(10f, 20f, 30f),
                    rotationOrder = order,
                ).toMatrix()
            val length = matrix.transformDirection(dev.ma3d.math.Vec3(1f, 0f, 0f)).length()
            assertEquals(1f, length, 0.001f, "$order")
        }
    }

    // ---- cook pipeline ----

    private fun sampleGraph(): CookGraph =
        CookGraph(
            listOf(
                CookAssetNode("texture", CookAssetKind.TEXTURE, "pixels".encodeToByteArray()),
                CookAssetNode("material", CookAssetKind.MATERIAL, "mat".encodeToByteArray(), listOf("texture")),
                CookAssetNode("mesh", CookAssetKind.MESH, "verts".encodeToByteArray()),
                CookAssetNode("level", CookAssetKind.LEVEL, "level".encodeToByteArray(), listOf("material", "mesh")),
                CookAssetNode("audio", CookAssetKind.AUDIO, "sound".encodeToByteArray()),
            ),
        )

    @Test
    public fun parallelExecutorIsDeterministicAndIsolatesFailures() {
        val graph = sampleGraph()
        val plan = IncrementalCooker(graph).plan(previous = null)
        for (workers in listOf(1, 4)) {
            val report =
                ParallelCookExecutor(graph, workers = workers).execute(plan) { node, _ ->
                    if (node.id == "mesh") throw IllegalStateException("bad verts")
                    "cooked:${node.id}".encodeToByteArray()
                }
            assertEquals(1, report.failedCount, "workers=$workers")
            assertEquals(CookNodeStatus.FAILED, report.result("mesh")!!.status)
            assertEquals(CookNodeStatus.SKIPPED_DEPENDENCY_FAILED, report.result("level")!!.status)
            assertEquals(CookNodeStatus.COOKED, report.result("material")!!.status)
            assertEquals(CookNodeStatus.COOKED, report.result("audio")!!.status)
            assertEquals(null, report.manifest)
            assertTrue(report.toJson().contains("\"failed\":1"))
        }
    }

    @Test
    public fun executorRetriesAndProducesManifest() {
        val graph = sampleGraph()
        val plan = IncrementalCooker(graph).plan(previous = null)
        var attempts = 0
        val report =
            ParallelCookExecutor(graph, workers = 2, maxAttempts = 3).execute(plan) { node, dependencies ->
                if (node.id == "texture" && ++attempts < 3) throw IllegalStateException("flaky")
                if (node.id == "level") {
                    assertTrue(dependencies.containsKey("material"))
                    assertTrue(dependencies.containsKey("mesh"))
                }
                ByteArray(node.id.length) { it.toByte() }
            }
        assertTrue(report.success, report.toJson())
        assertEquals(5, report.cookedCount)
        assertEquals(3, report.result("texture")!!.attempts)
        assertTrue(report.manifest != null)
        // Second run against the manifest skips everything.
        val secondPlan = IncrementalCooker(graph).plan(previous = report.manifest)
        val second = ParallelCookExecutor(graph).execute(secondPlan) { _, _ -> error("must not cook") }
        assertEquals(0, second.cookedCount)
        assertEquals(5, second.skippedCount)
    }

    @Test
    public fun artifactStoreVerifiesIntegrity() {
        val store = CookArtifactStore()
        store.put(111L, "payload".encodeToByteArray())
        store.put(222L, ByteArray(100) { it.toByte() })
        assertEquals("payload", store.get(111L)?.decodeToString())
        assertEquals(null, store.get(333L))
        assertTrue(store.verifyAll().isEmpty())
        store.corruptForTest(222L)
        assertEquals(listOf(222L), store.verifyAll())
        val failure =
            kotlin.test.assertFailsWith<ImportException> { store.get(222L) }
        assertTrue(failure.message!!.contains("corrupted"), failure.message)
        assertEquals(1, store.evictExcept(setOf(111L)))
        assertEquals(1, store.size)
    }

    @Test
    public fun snapshotDiffExplainsRecooks() {
        val before = sampleGraph()
        val after =
            CookGraph(
                listOf(
                    CookAssetNode(
                        "texture",
                        CookAssetKind.TEXTURE,
                        "pixels-v2".encodeToByteArray(),
                    ),
                    CookAssetNode("material", CookAssetKind.MATERIAL, "mat".encodeToByteArray(), listOf("texture")),
                    CookAssetNode("mesh", CookAssetKind.MESH, "verts".encodeToByteArray()),
                    CookAssetNode(
                        "level",
                        CookAssetKind.LEVEL,
                        "level".encodeToByteArray(),
                        listOf("material", "mesh"),
                    ),
                    CookAssetNode("script", CookAssetKind.SCRIPT, "code".encodeToByteArray()),
                ),
            )
        val changes = CookSnapshotDiff.diff(before, after).associateBy { it.nodeId }
        assertEquals("changed", changes.getValue("texture").kind)
        assertTrue(changes.getValue("texture").reason.contains("source"), changes.getValue("texture").reason)
        assertTrue(changes.getValue("material").reason.contains("dependency"), changes.getValue("material").reason)
        assertEquals("unchanged", changes.getValue("mesh").kind)
        assertEquals("added", changes.getValue("script").kind)
        assertEquals("removed", changes.getValue("audio").kind)
        val recook = CookSnapshotDiff.minimalRecookSet(before, after)
        assertEquals(setOf("texture", "material", "level", "script"), recook)
    }

    @Test
    public fun budgetAndScheduleAnalysis() {
        val graph = sampleGraph()
        val plan = IncrementalCooker(graph).plan(previous = null)
        val report =
            ParallelCookExecutor(graph, workers = 1).execute(plan) { node, _ ->
                ByteArray(if (node.kind == CookAssetKind.TEXTURE) 5000 else 100)
            }
        val budget =
            CookBudget(
                maxTotalBytes = 1000,
                maxBytesByKind = mapOf(CookAssetKind.TEXTURE to 4000),
                maxBytesByNode = mapOf("texture" to 4500),
            )
        val violations = budget.check(graph, report)
        assertEquals(3, violations.size, violations.toString())
        val durations =
            mapOf("texture" to 100L, "material" to 50L, "mesh" to 80L, "level" to 10L, "audio" to 90L)
        val single = CookScheduleAnalyzer.estimate(graph, durations, workers = 1)
        assertEquals(330L, single.makespanMillis)
        assertEquals(330L, single.totalWorkMillis)
        val parallel = CookScheduleAnalyzer.estimate(graph, durations, workers = 4)
        assertTrue(parallel.makespanMillis < single.makespanMillis)
        assertTrue(parallel.criticalPathMillis <= parallel.makespanMillis)
        assertEquals(listOf("texture", "material", "level"), parallel.criticalPath)
        assertEquals(160L, parallel.criticalPathMillis)
        assertEquals(null, CookScheduleAnalyzer.findCycle(graph))
    }
}
