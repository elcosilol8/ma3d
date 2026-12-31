package dev.ma3d.testkit

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec3
import dev.ma3d.render.Camera
import dev.ma3d.render.Color
import dev.ma3d.render.DrawCommand
import dev.ma3d.render.DrawList
import dev.ma3d.render.FrameSubmission
import dev.ma3d.render.MaterialId
import dev.ma3d.render.MeshId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TestkitTest {
    @Test fun `manual clock only moves when told`() {
        val clock = ManualClock(10.0)
        assertEquals(10.0, clock.nowSeconds)
        clock.advance(0.5)
        clock.advance(0.25)
        assertEquals(10.75, clock.nowSeconds)
        assertEquals(2, clock.advanceCount)
        assertFailsWith<IllegalArgumentException> { clock.advance(-1.0) }
        clock.reset()
        assertEquals(0.0, clock.nowSeconds)
    }

    @Test fun `seeded rng replays exactly`() {
        val a = SeededRng(42)
        val b = SeededRng(42)
        val seqA = List(100) { a.nextLong() }
        val seqB = List(100) { b.nextLong() }
        assertEquals(seqA, seqB)
        assertTrue(SeededRng(43).nextLong() != seqA[0])
        val replay = a.fork()
        assertEquals(seqA, List(100) { replay.nextLong() })
    }

    @Test fun `rng ranges hold`() {
        val rng = SeededRng(7)
        repeat(1000) {
            assertTrue(rng.nextInt(6) in 0..5)
            assertTrue(rng.nextIntIn(3, 5) in 3..5)
            val d = rng.nextDouble()
            assertTrue(d >= 0.0 && d < 1.0)
            val v = rng.nextVec3()
            assertTrue(v.x in -1f..1f && v.y in -1f..1f && v.z in -1f..1f)
        }
    }

    @Test fun `streams are independent and stable`() {
        val root = SeededRng(99)
        val physics1 = root.stream("physics")
        val audio = root.stream("audio")
        val physicsSeq = List(10) { physics1.nextLong() }
        val audioSeq = List(10) { audio.nextLong() }
        assertTrue(physicsSeq != audioSeq)
        val physics2 = SeededRng(99).stream("physics")
        assertEquals(physicsSeq, List(10) { physics2.nextLong() })
    }

    @Test fun `fake backend counts submissions`() {
        val fake = FakeRenderBackend()
        val frame =
            FrameSubmission(
                frameIndex = 5,
                camera = Camera(Vec3.ZERO, Mat4.IDENTITY, Mat4.IDENTITY),
                clearColor = Color.BLACK,
                drawList = DrawList(listOf(DrawCommand(MeshId(1), MaterialId(1), Mat4.IDENTITY))),
            )
        fake.submit(frame)
        fake.submit(frame)
        assertEquals(2, fake.submitCount)
        assertEquals(2, fake.totalDraws)
        assertEquals(5L, fake.lastFrameIndex)
        fake.reset()
        assertEquals(0, fake.submitCount)
    }

    @Test fun `approx assert throws with label`() {
        ApproxAssert.assertClose(Vec3(1f, 2f, 3f), Vec3(1f, 2f, 3.000001f), 1e-4f)
        val error =
            assertFailsWith<AssertionError> {
                ApproxAssert.assertClose(1f, 2f, label = "speed")
            }
        assertTrue("speed" in (error.message ?: ""))
    }
}
