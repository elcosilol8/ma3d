package dev.ma3d.content

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

public class IncrementalCookTest {
    private fun sampleGraph(textureBytes: ByteArray = byteArrayOf(1, 2, 3)): CookGraph =
        CookGraph(
            listOf(
                CookAssetNode("tex-hero", CookAssetKind.TEXTURE, textureBytes),
                CookAssetNode("tex-ground", CookAssetKind.TEXTURE, byteArrayOf(4, 5)),
                CookAssetNode(
                    "mat-hero",
                    CookAssetKind.MATERIAL,
                    "hero material".encodeToByteArray(),
                    dependencies = listOf("tex-hero"),
                ),
                CookAssetNode(
                    "mesh-hero",
                    CookAssetKind.MESH,
                    "hero mesh".encodeToByteArray(),
                    dependencies = listOf("mat-hero"),
                ),
                CookAssetNode(
                    "level-1",
                    CookAssetKind.LEVEL,
                    "level data".encodeToByteArray(),
                    dependencies = listOf("mesh-hero", "tex-ground"),
                ),
                CookAssetNode("music", CookAssetKind.AUDIO, byteArrayOf(9, 9, 9)),
            ),
        )

    @Test
    public fun hashesAreStableAndSensitive() {
        assertEquals(
            ContentHash.ofText("ma3d"),
            ContentHash.ofText("ma3d"),
        )
        assertTrue(ContentHash.ofText("ma3d") != ContentHash.ofText("ma3e"))
        assertEquals(16, ContentHash.hex(ContentHash.ofText("x")).length)
        val graph = sampleGraph()
        val again = sampleGraph()
        assertEquals(graph.allCombinedHashes(), again.allCombinedHashes())
        val changed = sampleGraph(byteArrayOf(1, 2, 4))
        // Texture change propagates to material, mesh and level, not music.
        assertTrue(graph.combinedHash("tex-hero") != changed.combinedHash("tex-hero"))
        assertTrue(graph.combinedHash("mat-hero") != changed.combinedHash("mat-hero"))
        assertTrue(graph.combinedHash("level-1") != changed.combinedHash("level-1"))
        assertEquals(graph.combinedHash("music"), changed.combinedHash("music"))
        assertEquals(graph.combinedHash("tex-ground"), changed.combinedHash("tex-ground"))
    }

    @Test
    public fun topologicalOrderAndLevels() {
        val graph = sampleGraph()
        val order = graph.topologicalOrder()
        assertTrue(order.indexOf("tex-hero") < order.indexOf("mat-hero"))
        assertTrue(order.indexOf("mat-hero") < order.indexOf("mesh-hero"))
        assertTrue(order.indexOf("mesh-hero") < order.indexOf("level-1"))
        assertTrue(order.indexOf("tex-ground") < order.indexOf("level-1"))
        val levels = graph.parallelLevels()
        assertTrue("tex-hero" in levels[0])
        assertTrue("music" in levels[0])
        assertEquals(listOf("level-1"), levels.last())
        assertEquals(
            setOf("mat-hero", "mesh-hero", "level-1"),
            graph.transitiveDependents("tex-hero"),
        )
    }

    @Test
    public fun cyclesAndMissingDependenciesAreReported() {
        val cyclic =
            CookGraph(
                listOf(
                    CookAssetNode("a", CookAssetKind.DATA, byteArrayOf(1), dependencies = listOf("b")),
                    CookAssetNode("b", CookAssetKind.DATA, byteArrayOf(2), dependencies = listOf("a")),
                ),
            )
        val failure = assertFailsWith<CookGraphException> { cyclic.validate() }
        assertTrue(failure.message.orEmpty().contains("cycle"))
        val missing =
            CookGraph(
                listOf(
                    CookAssetNode("a", CookAssetKind.DATA, byteArrayOf(1), dependencies = listOf("ghost")),
                ),
            )
        assertFailsWith<CookGraphException> { missing.validate() }
    }

    @Test
    public fun firstCookBuildsEverythingSecondSkips() {
        val cooker = IncrementalCooker(sampleGraph())
        val firstPlan = cooker.plan(previous = null)
        assertEquals(6, firstPlan.toCook.size)
        val result = cooker.execute(firstPlan) { node -> node.sourceBytes }
        assertEquals(6, result.cookedCount)
        val secondPlan = cooker.plan(previous = result.manifest)
        assertTrue(secondPlan.toCook.isEmpty())
        assertEquals(6, secondPlan.skipped.size)
        assertTrue(secondPlan.entries.all { it.action == CookAction.SKIP_UNCHANGED })
    }

    @Test
    public fun changedTextureRebuildsOnlyDependents() {
        val first = IncrementalCooker(sampleGraph())
        val manifest = first.execute(first.plan(null)) { it.sourceBytes }.manifest
        val second = IncrementalCooker(sampleGraph(byteArrayOf(7, 7, 7)))
        val plan = second.plan(previous = manifest)
        assertEquals(
            setOf("tex-hero", "mat-hero", "mesh-hero", "level-1"),
            plan.toCook.toSet(),
        )
        assertTrue(plan.describe().contains("dependency changed"))
    }

    @Test
    public fun settingsChangeTriggersRebuild() {
        fun graphWith(compression: String): CookGraph =
            CookGraph(
                listOf(
                    CookAssetNode(
                        "tex",
                        CookAssetKind.TEXTURE,
                        byteArrayOf(1),
                        settings = mapOf("compression" to compression),
                    ),
                ),
            )
        val first = IncrementalCooker(graphWith("bc7"))
        val manifest = first.execute(first.plan(null)) { it.sourceBytes }.manifest
        val plan = IncrementalCooker(graphWith("astc")).plan(manifest)
        assertEquals(listOf("tex"), plan.toCook)
        assertTrue(plan.entries[0].reason.contains("settings"))
    }

    @Test
    public fun cacheHitsSkipCooking() {
        val graph = sampleGraph()
        val cooker = IncrementalCooker(graph)
        val cache = CookCache(maxEntries = 16)
        val first =
            cooker.execute(cooker.plan(null)) { node ->
                node.sourceBytes.also { cache.put(graph.combinedHash(node.id), it) }
            }
        // Fresh checkout: no manifest, but the shared cache has everything.
        val plan = cooker.plan(previous = null, cachedHashes = cache.hashes())
        assertTrue(plan.toCook.isEmpty())
        assertTrue(plan.entries.all { it.action == CookAction.SKIP_CACHED })
        assertEquals(first.manifest.hashes.size, cache.size)
    }

    @Test
    public fun removedNodesAndToolVersion() {
        val first = IncrementalCooker(sampleGraph(), toolVersion = "1")
        val manifest = first.execute(first.plan(null)) { it.sourceBytes }.manifest
        val smaller =
            CookGraph(
                listOf(CookAssetNode("music", CookAssetKind.AUDIO, byteArrayOf(9, 9, 9))),
            )
        val plan = IncrementalCooker(smaller).plan(manifest)
        assertEquals(5, plan.removedNodeIds.size)
        val newTool = IncrementalCooker(sampleGraph(), toolVersion = "2")
        val toolPlan = newTool.plan(manifest)
        assertEquals(6, toolPlan.toCook.size)
        assertTrue(toolPlan.entries.all { it.reason.contains("tool") })
    }

    @Test
    public fun manifestRoundTrip() {
        val cooker = IncrementalCooker(sampleGraph())
        val manifest = cooker.execute(cooker.plan(null)) { it.sourceBytes }.manifest
        val parsed = CookManifest.parse(manifest.serialize())
        assertEquals(manifest.hashes, parsed.hashes)
        assertEquals(manifest.toolVersion, parsed.toolVersion)
        assertFailsWith<IllegalArgumentException> { CookManifest.parse("nonsense") }
    }

    @Test
    public fun cookFailureReportsProgress() {
        val cooker = IncrementalCooker(sampleGraph())
        val failure =
            assertFailsWith<CookRunException> {
                cooker.execute(cooker.plan(null)) { node ->
                    if (node.id == "mesh-hero") error("bad mesh")
                    node.sourceBytes
                }
            }
        assertEquals("mesh-hero", failure.failedNodeId)
        assertTrue(failure.completedNodeIds.isNotEmpty())
        assertTrue("level-1" !in failure.completedNodeIds)
    }

    @Test
    public fun cacheEvictsLeastRecentlyUsed() {
        val cache = CookCache(maxEntries = 2)
        cache.put(1L, byteArrayOf(1))
        cache.put(2L, byteArrayOf(2))
        cache.get(1L) // refresh 1
        cache.put(3L, byteArrayOf(3))
        assertTrue(cache.contains(1L))
        assertTrue(!cache.contains(2L))
        assertTrue(cache.contains(3L))
        assertEquals(2, cache.size)
    }
}
