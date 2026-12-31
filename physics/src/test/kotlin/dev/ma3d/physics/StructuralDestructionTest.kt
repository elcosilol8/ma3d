package dev.ma3d.physics

import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class StructuralDestructionTest {
    @Test
    public fun destroyingSupportsCollapsesWhatIsAbove() {
        val wall = DestructibleStructure.grid(width = 3, height = 4, depth = 1)
        assertEquals(12, wall.standingChunks().size)
        assertEquals(1f, wall.integrityFraction(), 0.001f)
        // Bottom row ids are 0,1,2 (anchored). Destroy all three.
        var collapsedTotal = 0
        for (id in listOf(0, 1, 2)) {
            val report = wall.applyDamage(id, 1_000_000f)
            collapsedTotal += report.collapsed.size
        }
        assertTrue(wall.isFullyDestroyed())
        assertEquals(0f, wall.integrityFraction(), 0.001f)
        assertTrue(collapsedTotal > 0)
    }

    @Test
    public fun partialDamageKeepsStructureStanding() {
        val wall = DestructibleStructure.grid(width = 4, height = 3, depth = 1)
        val report = wall.applyDamage(5, 10f)
        assertTrue(report.directlyDestroyed.isEmpty())
        assertEquals(ChunkState.DAMAGED, wall.stateOf(5))
        assertEquals(12, wall.standingChunks().size)
        assertTrue(wall.healthFraction(5) < 1f)
        assertEquals(5, wall.weakestChunk())
    }

    @Test
    public fun explosionDestroysCentreAndCollapsesUnsupported() {
        val block =
            DestructibleStructure.grid(
                width = 5,
                height = 5,
                depth = 5,
                material = ChunkMaterial.WOOD,
            )
        val before = block.standingChunks().size
        val report =
            block.applyExplosion(
                center = Vec3(2.5f, 0.5f, 2.5f),
                radius = 2.2f,
                maxDamage = 100_000f,
            )
        assertTrue(report.directlyDestroyed.isNotEmpty())
        assertTrue(block.standingChunks().size < before)
        assertTrue(report.debris.isNotEmpty())
        assertTrue(report.debris.all { it.massKg > 0f })
        // Deterministic: same explosion on a fresh copy, same hash.
        val copy =
            DestructibleStructure.grid(
                width = 5,
                height = 5,
                depth = 5,
                material = ChunkMaterial.WOOD,
            )
        copy.applyExplosion(Vec3(2.5f, 0.5f, 2.5f), 2.2f, 100_000f)
        assertEquals(block.stateHash(), copy.stateHash())
    }

    @Test
    public fun towerFallsWhenPillarsAreCut() {
        val tower = DestructibleStructure.tower(levels = 4)
        val anchors = tower.standingAnchors()
        assertEquals(4, anchors.size)
        for (anchor in anchors) {
            tower.applyDamage(anchor, 1_000_000f)
        }
        assertTrue(tower.isFullyDestroyed())
    }

    @Test
    public fun brittleOverflowPropagatesFurtherThanSteel() {
        fun destroyedCount(material: ChunkMaterial): Int {
            val wall =
                DestructibleStructure.grid(width = 5, height = 1, depth = 1, material = material)
            val centreHealth = wall.chunk(2).maxHealth
            val report = wall.applyDamage(2, centreHealth * 3f)
            return report.directlyDestroyed.size
        }
        val glass = destroyedCount(ChunkMaterial.GLASS)
        val steel = destroyedCount(ChunkMaterial.STEEL)
        assertTrue(glass > steel, "glass=$glass steel=$steel")
    }

    @Test
    public fun gravityLoadSnapsOverloadedBonds() {
        // One heavy chunk hanging off a single weak bond.
        val anchor =
            StructureChunk(0, Vec3(0f, 0.5f, 0f), Vec3(0.5f, 0.5f, 0.5f), ChunkMaterial.STEEL, anchored = true)
        val heavy =
            StructureChunk(1, Vec3(0f, 2.5f, 0f), Vec3(1f, 1f, 1f), ChunkMaterial.CONCRETE)
        val structure =
            DestructibleStructure(
                listOf(anchor, heavy),
                listOf(ChunkBond(0, 1, strength = 1f)),
            )
        var collapsed = emptyList<Int>()
        repeat(600) {
            val report = structure.applyGravityLoad(1f / 60f)
            if (report.collapsed.isNotEmpty()) collapsed = report.collapsed
        }
        assertEquals(listOf(1), collapsed)
        assertEquals(ChunkState.COLLAPSED, structure.stateOf(1))
    }

    @Test
    public fun debrisSettlesOnGround() {
        val wall = DestructibleStructure.grid(width = 2, height = 3, depth = 1)
        val report = wall.applyExplosion(Vec3(1f, 1f, 0.5f), 3f, 100_000f)
        assertTrue(report.debris.isNotEmpty())
        val simulation = DebrisSimulation(report.debris)
        val steps = simulation.settle()
        assertTrue(simulation.allSettled, "debris did not settle in $steps steps")
        assertTrue(simulation.positions().all { it.y >= 0f })
        assertEquals(0f, simulation.totalKineticEnergy(), 0.01f)
    }

    @Test
    public fun resetRestoresStructure() {
        val wall = DestructibleStructure.grid(width = 3, height = 3, depth = 1)
        val pristineHash = wall.stateHash()
        wall.applyExplosion(Vec3(1.5f, 0.5f, 0.5f), 2f, 100_000f)
        assertFalse(wall.stateHash() == pristineHash)
        wall.reset()
        assertEquals(pristineHash, wall.stateHash())
        assertEquals(9, wall.standingChunks().size)
    }

    @Test
    public fun supportedChunksTracksAnchors() {
        val wall = DestructibleStructure.grid(width = 1, height = 3, depth = 1)
        assertEquals(setOf(0, 1, 2), wall.supportedChunks())
        // Destroy the middle (just past its health, so overflow does not
        // also shatter the neighbours): the top loses support and collapses.
        val report = wall.applyDamage(1, wall.chunk(1).maxHealth * 1.01f)
        assertEquals(listOf(2), report.collapsed)
        assertEquals(listOf(0), wall.standingChunks())
    }
}
