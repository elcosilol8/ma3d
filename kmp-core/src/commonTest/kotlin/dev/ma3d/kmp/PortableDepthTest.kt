package dev.ma3d.kmp

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class PortableDepthTest {
    @Test
    public fun easingEndpointsAndShapes() {
        for (curve in EasingCurve.entries) {
            assertEquals(0.0, curve.apply(0.0), 0.001, "$curve at 0")
            assertEquals(1.0, curve.apply(1.0), 0.001, "$curve at 1")
        }
        assertTrue(EasingCurve.QUAD_IN.apply(0.5) < 0.5)
        assertTrue(EasingCurve.QUAD_OUT.apply(0.5) > 0.5)
        assertEquals(0.5, EasingCurve.SINE_IN_OUT.apply(0.5), 0.001)
        assertTrue(EasingCurve.BACK_OUT.apply(0.8) > 1.0, "back overshoots")
        assertEquals(0.0, EasingCurve.LINEAR.apply(-1.0), 0.001)
        assertEquals(1.0, EasingCurve.LINEAR.apply(2.0), 0.001)
    }

    @Test
    public fun tweenTrackSamplingAndLoops() {
        val track =
            TweenTrack(
                listOf(
                    TweenKeyframe(0.0, 0.0, EasingCurve.QUAD_OUT),
                    TweenKeyframe(1.0, 10.0),
                    TweenKeyframe(2.0, 20.0),
                ),
            )
        assertEquals(2.0, track.durationSeconds, 0.001)
        assertEquals(0.0, track.sample(0.0), 0.001)
        assertEquals(7.5, track.sample(0.5), 0.001)
        assertEquals(15.0, track.sample(1.5), 0.001)
        assertEquals(20.0, track.sample(99.0), 0.001)
        assertEquals(7.5, track.sample(2.5, TweenTrack.LoopMode.LOOP), 0.001)
        assertEquals(15.0, track.sample(2.5, TweenTrack.LoopMode.PING_PONG), 0.001)
        assertEquals(0.0, track.sample(4.0, TweenTrack.LoopMode.PING_PONG), 0.001)
    }

    @Test
    public fun bezierEndpointsLengthAndSplit() {
        val curve = CubicBezier2d(0.0, 0.0, 0.0, 10.0, 10.0, 10.0, 10.0, 0.0)
        assertEquals(0.0 to 0.0, curve.pointAt(0.0))
        assertEquals(10.0 to 0.0, curve.pointAt(1.0))
        val middle = curve.pointAt(0.5)
        assertEquals(5.0, middle.first, 0.001)
        assertEquals(7.5, middle.second, 0.001)
        val length = curve.approximateLength(64)
        assertTrue(length > 15.0 && length < 25.0, "arc length $length")
        val (first, second) = curve.split(0.5)
        assertEquals(middle.first, first.pointAt(1.0).first, 0.001)
        assertEquals(middle.second, second.pointAt(0.0).second, 0.001)
        val tangent = curve.tangentAt(0.5)
        assertEquals(1.0, tangent.first, 0.01)
        assertEquals(0.0, tangent.second, 0.01)
    }

    @Test
    public fun catmullRomPassesThroughPoints() {
        val spline = CatmullRomSpline(listOf(0.0 to 0.0, 10.0 to 0.0, 20.0 to 10.0, 30.0 to 10.0))
        assertEquals(3, spline.segmentCount)
        assertEquals(0.0, spline.sample(0.0).first, 0.001)
        assertEquals(30.0, spline.sample(1.0).first, 0.001)
        val atSecond = spline.sample(1.0 / 3.0)
        assertEquals(10.0, atSecond.first, 0.01)
        assertEquals(0.0, atSecond.second, 0.01)
        assertTrue(spline.approximateLength() > 32.0)
    }

    @Test
    public fun spatialHashQueries() {
        val grid = SpatialHashGrid(cellSize = 10.0)
        grid.insert(1, 0.0, 0.0)
        grid.insert(2, 3.0, 4.0)
        grid.insert(3, 100.0, 100.0)
        grid.insert(4, -5.0, 0.0)
        assertEquals(4, grid.size)
        assertEquals(listOf(1, 2, 4), grid.queryRadius(0.0, 0.0, 5.0))
        assertEquals(2, grid.nearest(4.0, 4.0, 10.0))
        assertNull(grid.nearest(500.0, 500.0, 10.0))
        grid.insert(2, 200.0, 200.0)
        assertEquals(listOf(1, 4), grid.queryRadius(0.0, 0.0, 5.0), "moved entity leaves old cell")
        assertTrue(grid.remove(3))
        assertEquals(3, grid.size)
        grid.clear()
        assertEquals(0, grid.size)
    }

    @Test
    public fun aStarFindsPathAroundWall() {
        val width = 5
        val height = 5
        val costs = DoubleArray(width * height) { 1.0 }
        for (y in 0 until 4) costs[y * width + 2] = 0.0
        val grid = AStarGrid(width, height, costs, diagonalMovement = true)
        val path = grid.findPath(GridCell(0, 0), GridCell(4, 0))
        assertTrue(path.isNotEmpty())
        assertEquals(GridCell(0, 0), path.first())
        assertEquals(GridCell(4, 0), path.last())
        assertTrue(path.any { it.y == 4 }, "path must go through the gap")
        assertTrue(grid.pathCost(path) > 8.0)
        val blocked = AStarGrid(3, 3, DoubleArray(9) { if (it == 4) 0.0 else 1.0 }, diagonalMovement = false)
        val around = blocked.findPath(GridCell(0, 1), GridCell(2, 1))
        assertEquals(5, around.size)
        assertTrue(grid.findPath(GridCell(2, 0), GridCell(4, 0)).isEmpty(), "blocked start")
        assertEquals(listOf(GridCell(1, 1)), grid.findPath(GridCell(1, 1), GridCell(1, 1)))
    }

    @Test
    public fun perlinNoiseDeterministicAndBounded() {
        val a = PerlinNoise2d(seed = 42L)
        val b = PerlinNoise2d(seed = 42L)
        val c = PerlinNoise2d(seed = 43L)
        var differs = false
        for (step in 0 until 50) {
            val x = step * 0.37
            val y = step * 0.19
            val value = a.noise(x, y)
            assertEquals(value, b.noise(x, y), 0.0, "same seed same noise")
            assertTrue(value in -1.0..1.0)
            if (abs(value - c.noise(x, y)) > 0.001) differs = true
            val fbm = a.fbm(x, y, octaves = 4)
            assertTrue(fbm in -1.0..1.0)
        }
        assertTrue(differs, "different seeds differ")
        assertEquals(0.0, a.noise(3.0, 7.0), 0.001, "lattice points are zero")
    }

    @Test
    public fun hslRoundTrip() {
        val red = HslColor(0.0, 1.0, 0.5)
        assertEquals(Triple(255, 0, 0), red.toRgb())
        assertEquals(Triple(0, 255, 0), HslColor(120.0, 1.0, 0.5).toRgb())
        assertEquals(Triple(0, 0, 255), HslColor(240.0, 1.0, 0.5).toRgb())
        val parsed = HslColor.fromRgb(255, 0, 0)
        assertEquals(0.0, parsed.normalisedHue, 0.01)
        assertEquals(1.0, parsed.saturation, 0.01)
        val grey = HslColor.fromRgb(128, 128, 128)
        assertEquals(0.0, grey.saturation, 0.001)
        assertEquals(180.0, red.complement().normalisedHue, 0.01)
        assertEquals(350.0, HslColor(-10.0, 0.5, 0.5).normalisedHue, 0.01)
    }

    @Test
    public fun utf8RoundTripAndInvalid() {
        val text = "Hola Emanuel ñ 🎮 日本語"
        val encoded = Utf8Codec.encode(text)
        assertEquals(text, Utf8Codec.decode(encoded))
        assertEquals(encoded.size, Utf8Codec.encodedLength(text))
        assertEquals("abc", Utf8Codec.decode(byteArrayOf(0x61, 0x62, 0x63)))
        val invalid = Utf8Codec.decode(byteArrayOf(0x61, 0xFF.toByte(), 0x62))
        assertTrue(invalid.contains('�'))
        assertEquals(2, Utf8Codec.encode("ñ").size)
        assertEquals(4, Utf8Codec.encode("🎮").size)
        assertEquals("", Utf8Codec.decode(ByteArray(0)))
    }

    @Test
    public fun varintRoundTrip() {
        for (value in listOf(0L, 1L, 127L, 128L, 300L, 65_535L, 1_000_000L, Long.MAX_VALUE / 2)) {
            val encoded = VarintCodec.encodeUnsigned(value)
            assertEquals(encoded.size, VarintCodec.unsignedSize(value))
            val decoded = VarintCodec.decodeUnsigned(encoded)
            assertEquals(value, decoded!!.first)
            assertEquals(encoded.size, decoded.second)
        }
        for (value in listOf(0L, -1L, 1L, -64L, 63L, -1_000_000L, 1_000_000L)) {
            val decoded = VarintCodec.decodeSigned(VarintCodec.encodeSigned(value))
            assertEquals(value, decoded!!.first)
        }
        assertNull(VarintCodec.decodeUnsigned(byteArrayOf(0x80.toByte())))
        val prefixed = byteArrayOf(0x2A) + VarintCodec.encodeUnsigned(300L)
        assertEquals(300L, VarintCodec.decodeUnsigned(prefixed, offset = 1)!!.first)
    }

    @Test
    public fun weightedSamplerDistributionAndDeterminism() {
        val entries = listOf("common" to 90.0, "rare" to 9.0, "legendary" to 1.0)
        val sampler = WeightedSampler(entries, seed = 7L)
        val probabilities = sampler.probabilities()
        assertEquals(0.9, probabilities[0], 0.001)
        assertEquals(1.0, probabilities.sum(), 0.001)
        val draws = sampler.sampleMany(10_000)
        val commonShare = draws.count { it == "common" } / 10_000.0
        assertTrue(commonShare in 0.86..0.94, "common share $commonShare")
        val again = WeightedSampler(entries, seed = 7L).sampleMany(100)
        val first = WeightedSampler(entries, seed = 7L).sampleMany(100)
        assertEquals(first, again)
    }

    @Test
    public fun portableMathHelpers() {
        assertEquals(5.0, PortableMath.lerp(0.0, 10.0, 0.5), 0.001)
        assertEquals(10.0, PortableMath.lerp(0.0, 10.0, 2.0), 0.001)
        assertEquals(20.0, PortableMath.angleDeltaDegrees(350.0, 10.0), 0.001)
        assertEquals(-20.0, PortableMath.angleDeltaDegrees(10.0, 350.0), 0.001)
        assertEquals(0.5, PortableMath.smoothstep(0.0, 1.0, 0.5), 0.001)
        assertEquals(50.0, PortableMath.remap(0.5, 0.0, 1.0, 0.0, 100.0), 0.001)
        val damped = PortableMath.damp(0.0, 10.0, lambda = 5.0, deltaSeconds = 0.016)
        assertTrue(damped in 0.0..10.0)
        assertEquals(3, PortableMath.ceilToInt(2.1))
        assertEquals(1.0, PortableMath.clamp(5.0, 0.0, 1.0), 0.001)
    }
}
