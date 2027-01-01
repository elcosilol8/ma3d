package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostResult
import dev.ma3d.rotlang.RotValue
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Time zones with DST (gap/overlap as typed results) and the deep game
 * math: fractal noise, analytic springs, steering, spatial hash, A*,
 * Poisson-disc, curves and loot pity. All deterministic.
 */
public class TimeZonesGameMathTest {
    @Test
    public fun fixedZonesAndBuenosAires() {
        val utc = RotTimeZone.named("UTC")!!
        assertEquals(0, utc.offsetMinutesAt(0))
        val buenosAires = RotTimeZone.named("America/Buenos_Aires")!!
        // 2027-01-01T03:59:39Z is 2027-01-01T00:59:39 in Buenos Aires (-03).
        val epoch = RotDateTime(2027, 1, 1, 3, 59, 39).epochSeconds()
        val local = buenosAires.toLocal(epoch)
        assertEquals(RotDateTime(2027, 1, 1, 0, 59, 39), local.local)
        assertEquals(-180, local.offsetMinutes)
        assertEquals("2027-01-01T00:59:39-03:00", local.toString())
        assertNull(buenosAires.nextTransition(epoch))
        val back = buenosAires.fromLocal(local.local)
        assertTrue(back is RotLocalResult.Ok && back.epochSeconds == epoch)
        assertTrue(RotTimeZone.names().contains("Europe/Madrid"))
        assertNull(RotTimeZone.named("Nowhere/Special"))
    }

    @Test
    public fun newYorkDstGapAndOverlap() {
        val newYork = RotTimeZone.named("America/New_York")!!
        // Winter: EST (-05); summer: EDT (-04).
        val january = RotDateTime(2027, 1, 15, 12).epochSeconds()
        val july = RotDateTime(2027, 7, 15, 12).epochSeconds()
        assertEquals(-300, newYork.offsetMinutesAt(january))
        assertEquals(-240, newYork.offsetMinutesAt(july))
        assertTrue(newYork.isDstAt(july))
        // Spring forward 2027: second Sunday of March = March 14, 02:00 -> 03:00.
        val gap = newYork.fromLocal(RotDateTime(2027, 3, 14, 2, 30))
        assertTrue(gap is RotLocalResult.Gap, "expected Gap, got $gap")
        assertEquals(60, (gap as RotLocalResult.Gap).gapMinutes)
        val shifted =
            newYork.fromLocal(
                RotDateTime(2027, 3, 14, 2, 30),
                RotLocalResolution.SHIFT_FORWARD,
            )
        assertTrue(shifted is RotLocalResult.Ok)
        assertEquals(
            RotDateTime(2027, 3, 14, 3, 30),
            newYork.toLocal((shifted as RotLocalResult.Ok).epochSeconds).local,
        )
        // Fall back 2027: first Sunday of November = November 7, 02:00 -> 01:00.
        val overlap = newYork.fromLocal(RotDateTime(2027, 11, 7, 1, 30))
        assertTrue(overlap is RotLocalResult.Overlap, "expected Overlap, got $overlap")
        overlap as RotLocalResult.Overlap
        assertEquals(3600L, overlap.laterEpochSeconds - overlap.earlierEpochSeconds)
        assertEquals(-240, newYork.offsetMinutesAt(overlap.earlierEpochSeconds))
        assertEquals(-300, newYork.offsetMinutesAt(overlap.laterEpochSeconds))
        // Round trip outside transitions.
        val local = RotDateTime(2027, 6, 1, 9, 15, 30)
        val epoch = (newYork.fromLocal(local) as RotLocalResult.Ok).epochSeconds
        assertEquals(local, newYork.toLocal(epoch).local)
        val next = newYork.nextTransition(january)!!
        assertTrue(next.isDstAfter)
        assertEquals(-240, next.offsetAfterMinutes)
    }

    @Test
    public fun southernHemisphereDst() {
        val sydney = RotTimeZone.named("Australia/Sydney")!!
        // January is DST (+11), July is standard (+10).
        assertEquals(660, sydney.offsetMinutesAt(RotDateTime(2027, 1, 15).epochSeconds()))
        assertEquals(600, sydney.offsetMinutesAt(RotDateTime(2027, 7, 15).epochSeconds()))
        val santiago = RotTimeZone.named("America/Santiago")!!
        assertEquals(-180, santiago.offsetMinutesAt(RotDateTime(2027, 1, 15).epochSeconds()))
        assertEquals(-240, santiago.offsetMinutesAt(RotDateTime(2027, 7, 15).epochSeconds()))
        val madrid = RotTimeZone.named("Europe/Madrid")!!
        assertEquals(60, madrid.offsetMinutesAt(RotDateTime(2027, 1, 15).epochSeconds()))
        assertEquals(120, madrid.offsetMinutesAt(RotDateTime(2027, 7, 15).epochSeconds()))
    }

    @Test
    public fun zoneHostFunctions() {
        val registry = HostRegistry().also { RotlangStdlib.registerAll(it) }

        fun call(
            name: String,
            vararg args: RotValue,
        ): RotValue {
            val result = registry.call(name, args.toList())
            assertTrue(result is HostResult.Ok, "$name failed: $result")
            return (result as HostResult.Ok).value
        }
        val names = call("zoneNames") as RotValue.ListValue
        assertTrue(names.values.any { it == RotValue.StringValue("America/Buenos_Aires") })
        val epoch = RotDateTime(2027, 7, 15, 12).epochSeconds()
        assertEquals(
            RotValue.IntValue(-240),
            call(
                "zoneOffsetMinutes",
                RotValue.StringValue("America/New_York"),
                RotValue.IntValue(epoch),
            ),
        )
        val gap =
            call(
                "zoneEpoch",
                RotValue.StringValue("America/New_York"),
                RotValue.StringValue("2027-03-14T02:30:00"),
            ) as RotValue.MapValue
        assertEquals(RotValue.BoolValue(false), gap.entries["ok"])
        val error = gap.entries["error"] as RotValue.MapValue
        assertEquals(RotValue.StringValue("Gap"), error.entries["kind"])
    }

    @Test
    public fun noiseIsDeterministicAndBounded() {
        for (seed in listOf(0L, 42L, -7L)) {
            for (index in 0 until 200) {
                val x = index * 0.37 - 20.0
                val y = index * 0.91 + 3.0
                val fbm = RotNoise.fbm2d(seed, x, y, octaves = 5)
                assertTrue(fbm in 0.0..1.0, "fbm out of range: $fbm")
                assertEquals(fbm, RotNoise.fbm2d(seed, x, y, octaves = 5))
                assertTrue(RotNoise.ridged2d(seed, x, y) in 0.0..1.0)
                assertTrue(RotNoise.warped2d(seed, x, y) in 0.0..1.0)
                assertTrue(RotNoise.value3d(seed, x, y, x - y) in 0.0..1.0)
                assertTrue(RotNoise.cellular2d(seed, x, y) >= 0.0)
            }
        }
        // Different seeds give different fields somewhere.
        var differs = false
        for (index in 0 until 50) {
            if (RotNoise.fbm2d(1, index.toDouble(), 0.0) !=
                RotNoise.fbm2d(2, index.toDouble(), 0.0)
            ) {
                differs = true
            }
        }
        assertTrue(differs)
    }

    @Test
    public fun springConvergesWithoutOvershootWhenCriticallyDamped() {
        var state = RotSpring.State(value = 0.0, velocity = 0.0)
        var maxValue = 0.0
        repeat(600) {
            state = RotSpring.step(state, target = 10.0, frequency = 2.0, dampingRatio = 1.0, dt = 1.0 / 60.0)
            maxValue = maxOf(maxValue, state.value)
        }
        assertTrue(abs(state.value - 10.0) < 1e-6, "spring did not settle: $state")
        assertTrue(maxValue <= 10.0 + 1e-9, "critically damped spring overshot: $maxValue")
        // One huge step (hitch) stays stable and lands near the target.
        val hitch = RotSpring.step(RotSpring.State(0.0, 0.0), 10.0, 2.0, 1.0, dt = 5.0)
        assertTrue(abs(hitch.value - 10.0) < 0.01)
        // Underdamped overshoots, overdamped does not.
        var bouncy = RotSpring.State(0.0, 0.0)
        var bouncyMax = 0.0
        repeat(300) {
            bouncy = RotSpring.step(bouncy, 10.0, 2.0, 0.3, 1.0 / 60.0)
            bouncyMax = maxOf(bouncyMax, bouncy.value)
        }
        assertTrue(bouncyMax > 10.5, "underdamped spring should overshoot: $bouncyMax")
        val (position, _) =
            RotSpring.step2d(RotVec2.ZERO, RotVec2.ZERO, RotVec2(3.0, 4.0), 3.0, 1.0, 2.0)
        assertTrue(position.distanceTo(RotVec2(3.0, 4.0)) < 0.01)
    }

    @Test
    public fun steeringBehaviours() {
        val origin = RotVec2.ZERO
        assertEquals(RotVec2(5.0, 0.0), RotSteering.seek(origin, RotVec2(10.0, 0.0), 5.0))
        assertEquals(RotVec2(-5.0, 0.0), RotSteering.flee(origin, RotVec2(10.0, 0.0), 5.0))
        assertEquals(RotVec2.ZERO, RotSteering.arrive(origin, origin, 5.0, 2.0))
        val arriving = RotSteering.arrive(origin, RotVec2(1.0, 0.0), 5.0, 2.0)
        assertTrue(abs(arriving.length() - 2.5) < 1e-9)
        // Pursuit aims ahead of a crossing target.
        val pursuit =
            RotSteering.pursuit(origin, RotVec2(10.0, 0.0), RotVec2(0.0, 5.0), 10.0)
        assertTrue(pursuit.y > 0.0)
        val separation =
            RotSteering.separation(origin, listOf(RotVec2(1.0, 0.0)), radius = 2.0, maxSpeed = 4.0)
        assertEquals(RotVec2(-4.0, 0.0), separation)
        assertEquals(
            RotVec2(4.0, 0.0),
            RotSteering.alignment(listOf(RotVec2(1.0, 0.0), RotVec2(3.0, 0.0)), 4.0),
        )
        assertEquals(
            RotVec2(4.0, 0.0),
            RotSteering.cohesion(origin, listOf(RotVec2(2.0, 2.0), RotVec2(2.0, -2.0)), 4.0),
        )
        val wanderA = RotSteering.wander(0.0, tick = 99, seed = 7, jitter = 0.5, maxSpeed = 3.0)
        assertEquals(wanderA, RotSteering.wander(0.0, tick = 99, seed = 7, jitter = 0.5, maxSpeed = 3.0))
        assertTrue(abs(wanderA.length() - 3.0) < 1e-9)
    }

    @Test
    public fun spatialHashQueries() {
        val hash = RotSpatialHash(cellSize = 10.0)
        hash.insert(3, RotVec2(1.0, 1.0))
        hash.insert(1, RotVec2(2.0, 2.0))
        hash.insert(2, RotVec2(50.0, 50.0))
        hash.insert(4, RotVec2(-5.0, 0.0))
        assertEquals(listOf(1, 3), hash.queryRadius(RotVec2.ZERO, 4.5))
        assertEquals(listOf(1, 3, 4), hash.queryRadius(RotVec2.ZERO, 6.0))
        assertEquals(3, hash.nearest(RotVec2.ZERO, 100.0))
        assertEquals(1, hash.nearest(RotVec2.ZERO, 100.0, excludeId = 3))
        assertNull(hash.nearest(RotVec2(500.0, 500.0), 10.0))
        // Moving an id updates its cell.
        hash.insert(2, RotVec2(0.5, 0.5))
        assertEquals(2, hash.nearest(RotVec2.ZERO, 100.0))
        assertTrue(hash.remove(2))
        assertEquals(3, hash.size)
        hash.clear()
        assertEquals(0, hash.size)
    }

    @Test
    public fun aStarFindsPathsAndRespectsWalls() {
        val open =
            RotPathfinding.aStar(
                width = 5,
                height = 5,
                start = RotPathfinding.Cell(0, 0),
                goal = RotPathfinding.Cell(4, 4),
                walkable = { _, _ -> true },
            )
        assertEquals(RotPathfinding.Cell(0, 0), open.first())
        assertEquals(RotPathfinding.Cell(4, 4), open.last())
        assertEquals(5, open.size) // pure diagonal
        // Wall with a gap at the bottom row.
        val blocked = (0 until 4).map { 2 to it }.toSet()
        val around =
            RotPathfinding.aStar(
                width = 5,
                height = 5,
                start = RotPathfinding.Cell(0, 0),
                goal = RotPathfinding.Cell(4, 0),
                walkable = { x, y -> (x to y) !in blocked },
            )
        assertTrue(around.isNotEmpty())
        assertTrue(around.none { (it.x to it.y) in blocked })
        assertTrue(around.any { it.y == 4 })
        // No corner cutting: diagonal squeeze between two walls is blocked.
        val squeezeBlocked = setOf(1 to 0, 0 to 1)
        val squeeze =
            RotPathfinding.aStar(
                width = 3,
                height = 3,
                start = RotPathfinding.Cell(0, 0),
                goal = RotPathfinding.Cell(1, 1),
                walkable = { x, y -> (x to y) !in squeezeBlocked },
            )
        assertTrue(squeeze.isEmpty())
        // Unreachable goal.
        val sealed =
            RotPathfinding.aStar(
                width = 3,
                height = 3,
                start = RotPathfinding.Cell(0, 0),
                goal = RotPathfinding.Cell(2, 2),
                walkable = { x, _ -> x != 1 },
            )
        assertTrue(sealed.isEmpty())
        // Deterministic: same inputs, same path.
        assertEquals(
            around,
            RotPathfinding.aStar(
                width = 5,
                height = 5,
                start = RotPathfinding.Cell(0, 0),
                goal = RotPathfinding.Cell(4, 0),
                walkable = { x, y -> (x to y) !in blocked },
            ),
        )
    }

    @Test
    public fun poissonDiscRespectsMinDistance() {
        val points = RotPathfinding.poissonDisc(seed = 123, width = 100.0, height = 100.0, minDistance = 10.0)
        assertTrue(points.size > 20, "expected a decent scatter, got ${points.size}")
        for (point in points) {
            assertTrue(point.x in 0.0..100.0 && point.y in 0.0..100.0)
        }
        for (i in points.indices) {
            for (j in i + 1 until points.size) {
                assertTrue(
                    points[i].distanceTo(points[j]) >= 10.0 - 1e-9,
                    "points $i and $j too close",
                )
            }
        }
        assertEquals(
            points,
            RotPathfinding.poissonDisc(seed = 123, width = 100.0, height = 100.0, minDistance = 10.0),
        )
    }

    @Test
    public fun curvesAndLootPity() {
        val p0 = RotVec2(0.0, 0.0)
        val p3 = RotVec2(10.0, 0.0)
        assertEquals(p0, RotCurves.cubicBezier(p0, RotVec2(0.0, 10.0), RotVec2(10.0, 10.0), p3, 0.0))
        assertEquals(p3, RotCurves.cubicBezier(p0, RotVec2(0.0, 10.0), RotVec2(10.0, 10.0), p3, 1.0))
        val straightLength =
            RotCurves.cubicBezierLength(p0, RotVec2(3.0, 0.0), RotVec2(7.0, 0.0), p3)
        assertTrue(abs(straightLength - 10.0) < 0.01)
        val halfway =
            RotCurves.cubicBezierAtDistance(p0, RotVec2(3.0, 0.0), RotVec2(7.0, 0.0), p3, 5.0)
        assertTrue(abs(halfway.x - 5.0) < 0.05)
        val spline =
            listOf(RotVec2(0.0, 0.0), RotVec2(1.0, 1.0), RotVec2(2.0, 0.0), RotVec2(3.0, 1.0))
        assertEquals(spline.first(), RotCurves.catmullRom(spline, 0.0))
        assertEquals(spline.last(), RotCurves.catmullRom(spline, 1.0))
        assertTrue(abs(RotCurves.catmullRom(spline, 0.5).x - 1.5) < 0.01)

        val loot =
            RotLootTable(
                entries = listOf("common" to 90.0, "rare" to 10.0),
                pityIndex = 1,
                pityAfter = 3,
            )
        assertEquals(0.1, loot.probability(1))
        // Rolls of 0.0 always pick common; after 3 misses pity forces rare.
        assertEquals("common", loot.roll(0.0))
        assertEquals("common", loot.roll(0.0))
        assertEquals("common", loot.roll(0.0))
        assertEquals("rare", loot.roll(0.0))
        assertEquals(0, loot.misses())
        assertEquals("rare", loot.roll(0.95))
    }

    @Test
    public fun gameMathHostFunctions() {
        val registry = HostRegistry().also { RotlangStdlib.registerAll(it) }

        fun call(
            name: String,
            vararg args: RotValue,
        ): RotValue {
            val result = registry.call(name, args.toList())
            assertTrue(result is HostResult.Ok, "$name failed: $result")
            return (result as HostResult.Ok).value
        }
        val noise =
            call(
                "fbmNoise",
                RotValue.IntValue(42),
                RotValue.FloatValue(1.5),
                RotValue.FloatValue(2.5),
                RotValue.IntValue(4),
            ) as RotValue.FloatValue
        assertTrue(noise.value in 0.0..1.0)
        val path =
            call(
                "astarGrid",
                RotValue.IntValue(3),
                RotValue.IntValue(3),
                RotValue.ListValue(emptyList()),
                RotValue.IntValue(0),
                RotValue.IntValue(0),
                RotValue.IntValue(2),
                RotValue.IntValue(2),
            ) as RotValue.ListValue
        assertEquals(3, path.values.size)
        val spring =
            call(
                "springStep",
                RotValue.FloatValue(0.0),
                RotValue.FloatValue(0.0),
                RotValue.FloatValue(10.0),
                RotValue.FloatValue(2.0),
                RotValue.FloatValue(1.0),
                RotValue.FloatValue(5.0),
            ) as RotValue.ListValue
        val value = (spring.values[0] as RotValue.FloatValue).value
        assertTrue(abs(value - 10.0) < 0.01)
    }
}
