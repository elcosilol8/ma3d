package dev.ma3d.content

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class CookDeepTest {
    private fun node(
        id: String,
        kind: CookAssetKind,
        source: String,
        dependencies: List<String> = emptyList(),
    ): CookAssetNode =
        CookAssetNode(
            id = id,
            kind = kind,
            sourceBytes = source.encodeToByteArray(),
            dependencies = dependencies,
            outputPath = "$id.cooked",
        )

    private fun sampleGraph(): CookGraph =
        CookGraph(
            listOf(
                node("textures/ground.png", CookAssetKind.TEXTURE, "png-bytes"),
                node("textures/ground_normal.png", CookAssetKind.TEXTURE, "normal-bytes"),
                node(
                    "materials/ground.ma3dmat",
                    CookAssetKind.MATERIAL,
                    """albedo = "textures/ground.png" normal = "ground_normal.png"""",
                ),
                node("models/crate.obj", CookAssetKind.MESH, "obj"),
                node(
                    "levels/demo.ma3dscene",
                    CookAssetKind.LEVEL,
                    """material = "materials/ground.ma3dmat" mesh = "models/crate.obj"""",
                ),
            ),
        )

    @Test
    public fun referenceDiscoveryFindsEdgesAndMissing() {
        val (augmented, unresolved) = ReferenceDiscovery.augmentGraph(sampleGraph())
        assertEquals(
            listOf("textures/ground.png", "textures/ground_normal.png"),
            augmented.node("materials/ground.ma3dmat").dependencies,
        )
        assertEquals(
            listOf("materials/ground.ma3dmat", "models/crate.obj"),
            augmented.node("levels/demo.ma3dscene").dependencies,
        )
        assertTrue(unresolved.isEmpty(), "unexpected unresolved: $unresolved")
        augmented.validate()
    }

    @Test
    public fun referenceDiscoveryReportsUnknown() {
        val graph =
            CookGraph(
                listOf(
                    node(
                        "materials/broken.ma3dmat",
                        CookAssetKind.MATERIAL,
                        """albedo = "textures/missing.png"""",
                    ),
                ),
            )
        val (_, unresolved) = ReferenceDiscovery.augmentGraph(graph)
        assertEquals(
            listOf("textures/missing.png"),
            unresolved["materials/broken.ma3dmat"],
        )
    }

    @Test
    public fun resolverRefusesAmbiguousFileNames() {
        val resolve =
            ReferenceDiscovery.resolver(
                listOf("a/ground.png", "b/ground.png", "c/unique.png"),
            )
        assertEquals(null, resolve("ground.png"))
        assertEquals("c/unique.png", resolve("unique.png"))
        assertEquals("a/ground.png", resolve("a/ground.png"))
        assertEquals("c/unique.png", resolve("c/unique"))
    }

    @Test
    public fun invalidationAffectedAndExplain() {
        val (graph, _) = ReferenceDiscovery.augmentGraph(sampleGraph())
        val planner = InvalidationPlanner(graph)
        val affected = planner.affected(setOf("textures/ground.png"))
        assertEquals(
            listOf(
                "textures/ground.png",
                "materials/ground.ma3dmat",
                "levels/demo.ma3dscene",
            ),
            affected,
        )
        val explanation =
            planner.explainText("levels/demo.ma3dscene", setOf("textures/ground.png"))
        assertTrue(explanation.contains("levels/demo.ma3dscene -> materials/ground.ma3dmat"))
        assertTrue(explanation.contains("textures/ground.png"))
        assertEquals(
            "models/crate.obj: unaffected",
            planner.explainText("models/crate.obj", setOf("textures/ground.png")),
        )
    }

    @Test
    public fun changedRootsFromOwnHashes() {
        val graph = sampleGraph()
        val planner = InvalidationPlanner(graph)
        val before = planner.ownHashes()
        assertTrue(planner.changedRoots(before).isEmpty())
        val changed =
            CookGraph(
                graph.nodeIds().map { id ->
                    val original = graph.node(id)
                    if (id == "models/crate.obj") {
                        node(id, original.kind, "obj-v2", original.dependencies)
                    } else {
                        original
                    }
                },
            )
        assertEquals(
            setOf("models/crate.obj"),
            InvalidationPlanner(changed).changedRoots(before),
        )
    }

    @Test
    public fun profiledCacheKeysDifferPerProfile() {
        val hash = 123456789L
        val desktop = ProfiledCacheKey.of(hash, CookProfile.DESKTOP, "1")
        val android = ProfiledCacheKey.of(hash, CookProfile.ANDROID, "1")
        val desktopV2 = ProfiledCacheKey.of(hash, CookProfile.DESKTOP, "2")
        assertTrue(desktop != android)
        assertTrue(desktop != desktopV2)
        assertEquals(desktop, ProfiledCacheKey.of(hash, CookProfile.DESKTOP, "1"))
        assertTrue(ProfiledCacheKey.describe(hash, CookProfile.DESKTOP, "1").startsWith("desktop:"))
    }

    @Test
    public fun applyProfileChangesCombinedHashes() {
        val graph = sampleGraph()
        val desktop = ProfiledCacheKey.applyProfile(graph, CookProfile.DESKTOP)
        val android = ProfiledCacheKey.applyProfile(graph, CookProfile.ANDROID)
        for (id in graph.nodeIds()) {
            assertTrue(desktop.combinedHash(id) != android.combinedHash(id), id)
            assertTrue(desktop.combinedHash(id) != graph.combinedHash(id), id)
        }
    }

    @Test
    public fun schedulerRespectsDependenciesAndWorkers() {
        val (graph, _) = ReferenceDiscovery.augmentGraph(sampleGraph())
        val costs =
            mapOf(
                "textures/ground.png" to 4.0,
                "textures/ground_normal.png" to 2.0,
                "materials/ground.ma3dmat" to 1.0,
                "models/crate.obj" to 3.0,
                "levels/demo.ma3dscene" to 1.0,
            )
        val schedule = CookScheduler(graph).schedule(2, { costs[it] ?: 1.0 })
        assertEquals(5, schedule.jobs.size)
        val finish = schedule.jobs.associate { it.nodeId to it.end }
        val start = schedule.jobs.associate { it.nodeId to it.start }
        for (id in graph.nodeIds()) {
            for (dependency in graph.node(id).dependencies) {
                assertTrue(
                    start.getValue(id) >= finish.getValue(dependency) - 1e-9,
                    "$id starts before $dependency finishes",
                )
            }
        }
        // Critical path: ground.png(4) -> material(1) -> level(1) = 6.
        assertEquals(6.0, schedule.criticalPathLength, 1e-9)
        assertEquals(
            listOf("textures/ground.png", "materials/ground.ma3dmat", "levels/demo.ma3dscene"),
            schedule.criticalPath,
        )
        assertTrue(schedule.makespan >= schedule.criticalPathLength)
        assertTrue(schedule.efficiency in 0.0..1.0)
        // One worker: makespan equals total work.
        val serial = CookScheduler(graph).schedule(1, { costs[it] ?: 1.0 })
        assertEquals(costs.values.sum(), serial.makespan, 1e-9)
        assertTrue(schedule.describe().contains("worker 0"))
    }

    @Test
    public fun schedulerDeltaOnly() {
        val (graph, _) = ReferenceDiscovery.augmentGraph(sampleGraph())
        val schedule =
            CookScheduler(graph).schedule(
                workerCount = 4,
                cost = { 1.0 },
                nodeIds = listOf("materials/ground.ma3dmat", "levels/demo.ma3dscene"),
            )
        assertEquals(2, schedule.jobs.size)
        assertEquals(2.0, schedule.makespan, 1e-9)
    }

    @Test
    public fun manifestDiffAndStaleOutputs() {
        val previous =
            CookManifest(mapOf("a" to 1L, "b" to 2L, "c" to 3L), toolVersion = "1")
        val current =
            CookManifest(mapOf("a" to 1L, "b" to 22L, "d" to 4L), toolVersion = "2")
        val diff = ManifestTools.diff(previous, current)
        assertEquals(listOf("d"), diff.added)
        assertEquals(listOf("c"), diff.removed)
        assertEquals(listOf("b"), diff.changed)
        assertEquals(listOf("a"), diff.unchanged)
        assertTrue(diff.toolVersionChanged)
        assertFalse(diff.isEmpty)
        val stale =
            ManifestTools.staleOutputs(
                previousOutputs = mapOf("a" to "a.cooked", "b" to "b.cooked", "c" to "c.cooked"),
                currentOutputs = mapOf("a" to "a.cooked", "b" to "b2.cooked", "d" to "d.cooked"),
            )
        assertEquals(listOf("b.cooked", "c.cooked"), stale)
    }

    @Test
    public fun graphValidatorCatchesStructuralProblems() {
        val graph =
            CookGraph(
                listOf(
                    node("textures/a.png", CookAssetKind.TEXTURE, "x"),
                    // Texture depending on a level: illegal edge.
                    CookAssetNode(
                        id = "textures/b.png",
                        kind = CookAssetKind.TEXTURE,
                        sourceBytes = "y".encodeToByteArray(),
                        dependencies = listOf("levels/demo.ma3dscene"),
                        outputPath = "textures/a.png.cooked",
                    ),
                    node("levels/demo.ma3dscene", CookAssetKind.LEVEL, "level"),
                    node("data/empty.json", CookAssetKind.DATA, ""),
                ),
            )
        val problems = CookGraphValidator.validate(graph)
        assertTrue(problems.any { it.message.contains("may not depend") }, "$problems")
        assertTrue(problems.any { it.message.contains("also written by") }, "$problems")
        assertTrue(problems.any { it.message.contains("empty source") }, "$problems")
        assertFalse(CookGraphValidator.isCookable(graph))
        val (clean, _) = ReferenceDiscovery.augmentGraph(sampleGraph())
        assertTrue(CookGraphValidator.isCookable(clean), "${CookGraphValidator.validate(clean)}")
    }
}
