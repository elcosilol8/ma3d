package dev.ma3d.math

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class CurvesAdvancedTest {
    @Test
    public fun nurbsCircleIsExact() {
        val circle = NurbsCurve.circle(Vec3.ZERO, radius = 3f)
        for (i in 0..40) {
            val point = circle.evaluate(i / 40f)
            assertTrue(abs(point.length() - 3f) < 1e-4f, "radius at ${i / 40f}: ${point.length()}")
            assertTrue(abs(point.y) < 1e-6f)
        }
        assertTrue(abs(circle.length() - 2f * MathKit.PI * 3f) < 0.01f, "length ${circle.length()}")
    }

    @Test
    public fun nurbsEndpointsAndTangent() {
        val curve =
            NurbsCurve(
                controlPoints = listOf(Vec3.ZERO, Vec3(1f, 2f, 0f), Vec3(3f, 2f, 0f), Vec3(4f, 0f, 0f)),
                weights = listOf(1f, 2f, 2f, 1f),
                degree = 3,
            )
        assertTrue(curve.evaluate(0f).distanceTo(Vec3.ZERO) < 1e-6f)
        assertTrue(curve.evaluate(1f).distanceTo(Vec3(4f, 0f, 0f)) < 1e-6f)
        val tangent = curve.tangent(0.5f)
        assertTrue(abs(tangent.length() - 1f) < 1e-5f)
        assertEquals(10, curve.sample(10).size)
    }

    @Test
    public fun bezierSurfaceCornersAndArea() {
        val surface =
            BezierSurface(
                listOf(
                    listOf(Vec3(0f, 0f, 0f), Vec3(1f, 0f, 0f), Vec3(2f, 0f, 0f)),
                    listOf(Vec3(0f, 0f, 1f), Vec3(1f, 1f, 1f), Vec3(2f, 0f, 1f)),
                    listOf(Vec3(0f, 0f, 2f), Vec3(1f, 0f, 2f), Vec3(2f, 0f, 2f)),
                ),
            )
        assertTrue(surface.evaluate(0f, 0f).distanceTo(Vec3.ZERO) < 1e-6f)
        assertTrue(surface.evaluate(1f, 1f).distanceTo(Vec3(2f, 0f, 2f)) < 1e-6f)
        val center = surface.evaluate(0.5f, 0.5f)
        assertTrue(center.y > 0.2f)
        assertTrue(abs(surface.normal(0.5f, 0.5f).length() - 1f) < 1e-4f)
        // Flat 2x2 sheet would be 4; the bump adds area.
        assertTrue(surface.area() > 4f)
        assertEquals(5, surface.tessellate(5, 4).size)
        assertEquals(4, surface.tessellate(5, 4)[0].size)
    }

    @Test
    public fun parallelTransportFramesAreOrthonormalAndStable() {
        val points =
            List(64) { i ->
                val t = i / 63f * MathKit.TAU
                Vec3(cos(t) * 5f, sin(t * 2f), sin(t) * 5f)
            }
        val frames = ParallelTransportFrames.compute(points)
        assertEquals(64, frames.size)
        for (frame in frames) {
            assertTrue(abs(frame.tangent.length() - 1f) < 1e-4f)
            assertTrue(abs(frame.normal.length() - 1f) < 1e-4f)
            assertTrue(abs(frame.tangent.dot(frame.normal)) < 1e-4f)
            assertTrue(abs(frame.tangent.dot(frame.binormal)) < 1e-4f)
        }
        // No flips: consecutive normals stay roughly aligned.
        for (i in 1 until frames.size) {
            assertTrue(frames[i].normal.dot(frames[i - 1].normal) > 0.9f, "flip at $i")
        }
    }

    @Test
    public fun closestPointAndArcLengthOnCircle() {
        val evaluate = { t: Float ->
            val angle = t * MathKit.TAU
            Vec3(cos(angle) * 2f, 0f, sin(angle) * 2f)
        }
        val closest = CurveQueries.closestPoint(Vec3(10f, 0f, 0f), evaluate = evaluate)
        assertTrue(closest.distanceTo(Vec3(2f, 0f, 0f)) < 0.01f, "closest $closest")
        val length = CurveQueries.arcLength(evaluate = evaluate)
        assertTrue(abs(length - 4f * MathKit.PI) < 0.01f, "length $length")
        val curvature = CurveQueries.curvature(0.25f, evaluate)
        assertTrue(abs(curvature - 0.5f) < 0.01f, "curvature $curvature")
    }
}

public class IntegrationAdvancedTest {
    @Test
    public fun gaussLegendreExactForPolynomials() {
        // Integral of x^9 over [0,1] = 0.1; 5-point rule is exact to degree 9.
        val value = GaussLegendre.integrate({ x -> Math.pow(x, 9.0) }, 0.0, 1.0, n = 5)
        assertTrue(abs(value - 0.1) < 1e-12, "value $value")
        val sine = GaussLegendre.integrate({ x -> sin(x) }, 0.0, PI, n = 16)
        assertTrue(abs(sine - 2.0) < 1e-12, "sine $sine")
        val rule = GaussLegendre.rule(8)
        assertTrue(abs(rule.weights.sum() - 2.0) < 1e-12)
        val composite = GaussLegendre.integrateComposite({ x -> exp(x) }, 0.0, 1.0, panels = 4, n = 5)
        assertTrue(abs(composite - (Math.E - 1.0)) < 1e-12)
    }

    @Test
    public fun rombergConverges() {
        val result = Romberg.integrate({ x -> sin(x) }, 0.0, PI, tolerance = 1e-13)
        assertTrue(abs(result.value - 2.0) < 1e-11, "value ${result.value}")
        assertTrue(result.evaluations > 0)
        val gaussian = Romberg.integrate({ x -> exp(-x * x) }, 0.0, 1.0, tolerance = 1e-13)
        assertTrue(abs(gaussian.value - 0.746824132812427) < 1e-11)
    }

    @Test
    public fun yoshidaOrbitKeepsEnergyBounded() {
        // Circular orbit, mu = 1, r = 1: period 2*pi, energy -0.5.
        val acceleration = { position: DoubleArray ->
            val r = sqrt(position[0] * position[0] + position[1] * position[1])
            val scale = -1.0 / (r * r * r)
            doubleArrayOf(position[0] * scale, position[1] * scale)
        }

        fun energy(state: SymplecticIntegrators.State): Double {
            val r = sqrt(state.position[0] * state.position[0] + state.position[1] * state.position[1])
            val kinetic = 0.5 * (state.velocity[0] * state.velocity[0] + state.velocity[1] * state.velocity[1])
            return kinetic - 1.0 / r
        }
        val initial = SymplecticIntegrators.State(doubleArrayOf(1.0, 0.0), doubleArrayOf(0.0, 1.0))
        val stepsPerOrbit = 200
        val dt = 2.0 * PI / stepsPerOrbit
        val afterTenOrbits =
            SymplecticIntegrators.integrate(initial, dt, stepsPerOrbit * 10, fourthOrder = true, acceleration)
        assertTrue(abs(energy(afterTenOrbits) + 0.5) < 1e-6, "energy ${energy(afterTenOrbits)}")
        val radius =
            sqrt(
                afterTenOrbits.position[0] * afterTenOrbits.position[0] +
                    afterTenOrbits.position[1] * afterTenOrbits.position[1],
            )
        assertTrue(abs(radius - 1.0) < 0.01, "radius $radius")
    }

    @Test
    public fun implicitMidpointStableForStiffOscillator() {
        // y'' = -10000 y, dt = 0.1: explicit Euler explodes, midpoint is stable.
        val derivative = { state: DoubleArray -> doubleArrayOf(state[1], -10000.0 * state[0]) }
        var state = doubleArrayOf(1.0, 0.0)
        repeat(100) {
            val result = ImplicitMidpoint.step(state, 0.1, derivative)
            assertTrue(result.converged)
            state = result.state
        }
        val energy = 0.5 * (state[1] * state[1] + 10000.0 * state[0] * state[0])
        assertTrue(abs(energy - 5000.0) / 5000.0 < 0.01, "energy $energy")
        assertTrue(abs(state[0]) <= 1.01)
    }

    @Test
    public fun quatExpLogRoundTrip() {
        val rotationVector = Vec3(0.3f, -0.5f, 0.8f)
        val quaternion = QuatIntegration.exp(rotationVector)
        assertTrue(abs(quaternion.length() - 1f) < 1e-6f)
        val back = QuatIntegration.log(quaternion)
        assertTrue(back.distanceTo(rotationVector) < 1e-5f, "back $back")
        val half = QuatIntegration.pow(quaternion, 0.5f)
        val recomposed = half * half
        assertTrue(abs(abs(recomposed.dot(quaternion)) - 1f) < 1e-5f)
        val spun = QuatIntegration.integrateAngularVelocity(Quat.IDENTITY, Vec3(0f, MathKit.PI, 0f), 0.5f)
        val rotated = spun.rotate(Vec3.UNIT_X)
        assertTrue(rotated.distanceTo(Vec3(0f, 0f, -1f)) < 1e-5f, "rotated $rotated")
    }

    @Test
    public fun dualQuatScrewInterpolationEndpointsAndMidpoint() {
        val from = DualQuat.fromTransform(Transform(position = Vec3.ZERO, rotation = Quat.IDENTITY))
        val to =
            DualQuat.fromTransform(
                Transform(
                    position = Vec3(2f, 0f, 0f),
                    rotation = Quat.axisAngle(Vec3.UNIT_Y, MathKit.PI),
                ),
            )
        val start = DualQuatScrew.interpolate(from, to, 0f).toTransform()
        assertTrue(start.position.distanceTo(Vec3.ZERO) < 1e-5f)
        val end = DualQuatScrew.interpolate(from, to, 1f).toTransform()
        assertTrue(end.position.distanceTo(Vec3(2f, 0f, 0f)) < 1e-4f, "end ${end.position}")
        val mid = DualQuatScrew.interpolate(from, to, 0.5f).toTransform()
        // Half screw: 90-degree rotation about Y, halfway along the screw.
        val rotated = mid.rotation.rotate(Vec3.UNIT_X)
        assertTrue(abs(rotated.y) < 1e-4f)
        assertTrue(abs(abs(rotated.z) - 1f) < 1e-3f, "rotated $rotated")
        assertTrue(mid.position.x in 0.5f..1.5f, "mid position ${mid.position}")
        val powered = DualQuatScrew.pow(to, 0.5f).toTransform()
        assertTrue(powered.position.distanceTo(mid.position) < 1e-3f)
    }

    @Test
    public fun dualQuatScrewPureTranslation() {
        val from = DualQuat.IDENTITY
        val to = DualQuat.fromTransform(Transform(position = Vec3(0f, 4f, 0f)))
        val mid = DualQuatScrew.interpolate(from, to, 0.25f).toTransform()
        assertTrue(mid.position.distanceTo(Vec3(0f, 1f, 0f)) < 1e-4f, "mid ${mid.position}")
    }
}
