package dev.ma3d.renderpbr

import dev.ma3d.math.MathKit
import dev.ma3d.math.Vec3
import dev.ma3d.render.Color
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PbrTest {
    @Test fun `tonemappers are monotonic bounded and anchored`() {
        for (tonemapper in Tonemapper.entries) {
            assertEquals(0f, tonemapper.map(0f), 1e-6f)
            var previous = 0f
            var value = 0f
            while (value <= 16f) {
                val mapped = tonemapper.map(value)
                assertTrue(mapped >= previous, "$tonemapper not monotonic at $value")
                assertTrue(mapped in 0f..1f, "$tonemapper out of range at $value: $mapped")
                previous = mapped
                value += 0.25f
            }
        }
        assertEquals(0.5f, Tonemapper.REINHARD.map(1f), 1e-6f)
        // ACES fitted curve passes near 0.8 at x = 1 and rolls off highlights.
        assertTrue(Tonemapper.ACES.map(1f) in 0.75f..0.85f)
        assertTrue(Tonemapper.ACES.map(8f) > 0.95f)
    }

    @Test fun `srgb encoding anchors`() {
        assertEquals(0f, Srgb.encode(0f), 1e-6f)
        assertEquals(1f, Srgb.encode(1f), 1e-6f)
        // Linear 0.5 encodes to roughly 0.735 in sRGB.
        assertEquals(0.735f, Srgb.encode(0.5f), 0.005f)
        assertEquals(0, Srgb.encodeToByte(0f))
        assertEquals(255, Srgb.encodeToByte(1f))
        assertEquals(255, Srgb.encodeToByte(4f))
    }

    @Test fun `ggx distribution peak falls as roughness grows`() {
        val smooth = Brdf.distributionGgx(normalDotHalf = 1f, roughness = 0.1f)
        val medium = Brdf.distributionGgx(normalDotHalf = 1f, roughness = 0.5f)
        val rough = Brdf.distributionGgx(normalDotHalf = 1f, roughness = 1f)
        assertTrue(smooth > medium && medium > rough, "peaks: $smooth $medium $rough")
        assertTrue(rough > 0f)
        // Off-axis the lobe decays.
        assertTrue(Brdf.distributionGgx(0.5f, 0.3f) < Brdf.distributionGgx(1f, 0.3f))
    }

    @Test fun `fresnel starts at f0 and reaches one at grazing`() {
        val dielectric = PbrMaterial(albedo = Color.WHITE, metallic = 0f, roughness = 0.5f)
        assertEquals(Vec3(0.04f, 0.04f, 0.04f), Brdf.f0(dielectric))
        val gold = PbrMaterial(albedo = Color(1f, 0.71f, 0.29f), metallic = 1f, roughness = 0.3f)
        assertEquals(Vec3(1f, 0.71f, 0.29f), Brdf.f0(gold))

        val atNormal = Brdf.fresnelSchlick(cosTheta = 1f, f0 = Brdf.f0(dielectric))
        assertEquals(Vec3(0.04f, 0.04f, 0.04f), atNormal)
        val atGrazing = Brdf.fresnelSchlick(cosTheta = 0f, f0 = Brdf.f0(dielectric))
        assertEquals(Vec3.ONE, atGrazing)
    }

    @Test fun `brdf conserves energy in a white furnace`() {
        // Integrate outgoing radiance over the light hemisphere with unit incident
        // radiance. A physically plausible BRDF must not return more than came in
        // (small epsilon for the numeric grid and the specular epsilon term).
        val normal = Vec3.UP
        val viewDir = Vec3(0.35f, 0.94f, 0f).normalized()
        for (roughness in floatArrayOf(0.15f, 0.4f, 0.8f, 1f)) {
            for (metallic in floatArrayOf(0f, 1f)) {
                val material =
                    PbrMaterial(
                        albedo = Color.WHITE,
                        metallic = metallic,
                        roughness = roughness,
                    )
                var total = 0.0
                val thetaSteps = 90
                val phiSteps = 180
                for (i in 0 until thetaSteps) {
                    val theta = (i + 0.5f) / thetaSteps * (MathKit.PI / 2f)
                    val sinTheta = sin(theta)
                    val cosTheta = cos(theta)
                    for (j in 0 until phiSteps) {
                        val phi = (j + 0.5f) / phiSteps * MathKit.TAU
                        val lightDir =
                            Vec3(
                                sinTheta * cos(phi),
                                cosTheta,
                                sinTheta * sin(phi),
                            )
                        val outgoing =
                            Brdf.evaluateDirect(
                                material = material,
                                albedo = Color.WHITE,
                                normal = normal,
                                viewDir = viewDir,
                                lightDir = lightDir,
                                lightRadiance = Vec3.ONE,
                            )
                        val solidAngle =
                            sinTheta * (MathKit.PI / 2f / thetaSteps) *
                                (MathKit.TAU / phiSteps)
                        total += outgoing.x * solidAngle
                    }
                }
                assertTrue(
                    total <= 1.05,
                    "energy gain: roughness=$roughness metallic=$metallic total=$total",
                )
                assertTrue(
                    total > 0.3,
                    "energy vanished: roughness=$roughness metallic=$metallic total=$total",
                )
            }
        }
    }

    @Test fun `metal tints specular and has no diffuse`() {
        val normal = Vec3.UP
        val viewDir = Vec3(0f, 1f, 0.001f).normalized()
        val lightDir = Vec3(0f, 1f, -0.001f).normalized()
        val gold = PbrMaterial(albedo = Color(1f, 0.71f, 0.29f), metallic = 1f, roughness = 0.35f)
        val outgoing = Brdf.evaluateDirect(gold, gold.albedo, normal, viewDir, lightDir, Vec3.ONE)
        assertTrue(outgoing.x > outgoing.y && outgoing.y > outgoing.z, "gold tint: $outgoing")

        // Light behind the surface contributes nothing.
        val behind =
            Brdf.evaluateDirect(
                gold,
                gold.albedo,
                normal,
                viewDir,
                Vec3(0f, -1f, 0f),
                Vec3.ONE,
            )
        assertEquals(Vec3.ZERO, behind)
    }

    @Test fun `hemisphere ambient blends sky and ground by normal`() {
        val ambient =
            HemisphereAmbient(
                skyColor = Vec3(0f, 0f, 1f),
                groundColor = Vec3(1f, 0f, 0f),
                intensity = 1f,
            )
        assertEquals(Vec3(0f, 0f, 1f), ambient.irradiance(Vec3.UP))
        assertEquals(Vec3(1f, 0f, 0f), ambient.irradiance(Vec3(0f, -1f, 0f)))
        val side = ambient.irradiance(Vec3.UNIT_X)
        assertEquals(0.5f, side.x, 1e-6f)
        assertEquals(0.5f, side.z, 1e-6f)
    }
}
