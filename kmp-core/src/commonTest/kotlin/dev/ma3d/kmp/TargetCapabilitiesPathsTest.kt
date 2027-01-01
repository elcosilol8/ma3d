package dev.ma3d.kmp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class TargetCapabilitiesPathsTest {
    @Test
    public fun rolloutDecisionsAreEncoded() {
        val android = TargetCapabilities.profile(PlatformKind.ANDROID)
        assertEquals(FeatureSupport.FULL, android.support(EngineFeature.TOUCH))
        assertEquals(FeatureSupport.FULL, android.support(EngineFeature.ACCESSIBILITY_BRIDGE))
        assertEquals(FeatureSupport.UNAVAILABLE, android.support(EngineFeature.SUBPROCESS))
        assertEquals(FeatureSupport.EMULATED, android.support(EngineFeature.FILE_SYSTEM))

        val wasm = TargetCapabilities.profile(PlatformKind.WEB_WASM)
        assertEquals(32, wasm.wordBits)
        assertEquals(FeatureSupport.EMULATED, wasm.support(EngineFeature.THREADS))
        assertEquals(FeatureSupport.UNAVAILABLE, wasm.support(EngineFeature.DYNAMIC_LOADING))

        val ios = TargetCapabilities.profile(PlatformKind.IOS)
        assertEquals(FeatureSupport.UNAVAILABLE, ios.support(EngineFeature.JIT))
        assertEquals(SupportTier.FINAL, PlatformRollout.profile(PlatformKind.IOS).tier)
        for (profile in TargetCapabilities.allProfiles()) {
            assertEquals(EngineFeature.entries.size, profile.features.size, profile.kind.name)
        }
    }

    @Test
    public fun negotiationSeparatesRequiredFromDegraded() {
        val result =
            TargetCapabilities.negotiate(
                PlatformKind.WEB_WASM,
                listOf(
                    FeatureRequest(EngineFeature.GAMEPAD, required = true),
                    FeatureRequest(EngineFeature.GYRO, required = false, fallbackDescription = "stick aim"),
                    FeatureRequest(EngineFeature.DYNAMIC_LOADING, required = true),
                ),
            )
        assertFalse(result.canRun)
        assertEquals(listOf(EngineFeature.GAMEPAD), result.satisfied)
        assertEquals(listOf(EngineFeature.GYRO), result.degraded.map { it.feature })
        assertEquals(listOf(EngineFeature.DYNAMIC_LOADING), result.missingRequired)
        assertTrue(result.describe().first().contains("required but unavailable"))
        assertTrue(result.score(TargetCapabilities.profile(PlatformKind.WEB_WASM)) < 0.6)

        assertFailsWith<IllegalArgumentException> {
            FeatureRequest(EngineFeature.GYRO, required = false)
        }
    }

    @Test
    public fun duplicateRequestsKeepStrictest() {
        val result =
            TargetCapabilities.negotiate(
                PlatformKind.ANDROID,
                listOf(
                    FeatureRequest(EngineFeature.SUBPROCESS, required = false, fallbackDescription = "in-process"),
                    FeatureRequest(EngineFeature.SUBPROCESS, required = true),
                ),
            )
        assertEquals(listOf(EngineFeature.SUBPROCESS), result.missingRequired)
        assertTrue(result.degraded.isEmpty())
    }

    @Test
    public fun bestTargetPrefersRunnableThenScore() {
        val requests =
            listOf(
                FeatureRequest(EngineFeature.TOUCH, required = true),
                FeatureRequest(EngineFeature.GYRO, required = true),
                FeatureRequest(EngineFeature.ACCESSIBILITY_BRIDGE, required = true),
            )
        val best = TargetCapabilities.bestTarget(requests)
        assertEquals(PlatformKind.ANDROID, best?.kind)
        assertTrue(best!!.canRun)
    }

    @Test
    public fun commonUsableAndDifferences() {
        val common =
            TargetCapabilities.commonUsable(
                listOf(PlatformKind.DESKTOP_JVM, PlatformKind.ANDROID, PlatformKind.WEB_WASM),
            )
        assertTrue(EngineFeature.GAMEPAD in common)
        assertTrue(EngineFeature.TLS in common)
        assertFalse(EngineFeature.GYRO in common)
        assertFalse(EngineFeature.SUBPROCESS in common)

        val diffs = TargetCapabilities.differences(PlatformKind.DESKTOP_JVM, PlatformKind.ANDROID)
        assertTrue(diffs.any { it.first == EngineFeature.SUBPROCESS })
        assertTrue(diffs.none { it.first == EngineFeature.GAMEPAD })
    }

    @Test
    public fun probedProfileCanOnlyDowngrade() {
        val merged =
            TargetCapabilities.mergeProbed(
                PlatformKind.ANDROID,
                mapOf(
                    EngineFeature.GYRO to FeatureSupport.UNAVAILABLE,
                    EngineFeature.SUBPROCESS to FeatureSupport.FULL,
                ),
            )
        assertEquals(FeatureSupport.UNAVAILABLE, merged.support(EngineFeature.GYRO))
        assertEquals(FeatureSupport.UNAVAILABLE, merged.support(EngineFeature.SUBPROCESS))
        assertEquals(FeatureSupport.FULL, merged.support(EngineFeature.TOUCH))
    }

    @Test
    public fun capabilityReportRoundTrips() {
        val profile = TargetCapabilities.profile(PlatformKind.LINUX_NATIVE)
        val decoded = TargetCapabilityProfile.decode(profile.encode())
        assertEquals(profile.kind, decoded.kind)
        assertEquals(profile.wordBits, decoded.wordBits)
        assertEquals(profile.features, decoded.features)
        assertFailsWith<IllegalArgumentException> { TargetCapabilityProfile.decode("nonsense") }
        assertFailsWith<IllegalArgumentException> {
            TargetCapabilityProfile.decode("ma3d-capabilities 1 android 64\nthreads=banana")
        }
    }

    @Test
    public fun resourceLimitsReserveMainThread() {
        val limits = TargetCapabilities.profile(PlatformKind.ANDROID).limits
        assertEquals(7, limits.workerThreadsFor(8))
        assertEquals(1, limits.workerThreadsFor(1))
        assertEquals(2, limits.workerThreadsFor(2))
        assertEquals(16, limits.workerThreadsFor(64))
    }

    @Test
    public fun engineVersionOrderingAndCompatibility() {
        assertTrue(EngineVersion.parse("1.0.0") > EngineVersion.parse("1.0.0-rc.1"))
        assertTrue(
            EngineVersion.parse("1.0.0-rc.2") >
                EngineVersion.parse("1.0.0-rc.10").let {
                    EngineVersion(it.major, it.minor, it.patch, "rc.1")
                },
        )
        assertTrue(EngineVersion.parse("v2.1.0") > EngineVersion.parse("1.9.9"))
        assertEquals("0.7.3-beta.2", EngineVersion.parse("0.7.3-beta.2").toString())
        assertFailsWith<IllegalArgumentException> { EngineVersion.parse("1.02.0") }
        assertFailsWith<IllegalArgumentException> { EngineVersion.parse("1.0") }

        assertTrue(EngineVersion.parse("1.4.0").canOpenProjectSavedBy(EngineVersion.parse("1.0.0")))
        assertFalse(EngineVersion.parse("2.0.0").canOpenProjectSavedBy(EngineVersion.parse("1.9.0")))
        assertTrue(EngineVersion.parse("0.7.2").canOpenProjectSavedBy(EngineVersion.parse("0.7.0")))
        assertFalse(EngineVersion.parse("0.8.0").canOpenProjectSavedBy(EngineVersion.parse("0.7.9")))
        assertFalse(EngineVersion.parse("0.7.0").canOpenProjectSavedBy(EngineVersion.parse("0.8.0")))
    }

    @Test
    public fun portablePathNormalization() {
        assertEquals("assets/hero.png", PortablePath.parse("assets//./hero.png").encode())
        assertEquals("assets/hero.png", PortablePath.parse("assets\\hero.png").encode())
        assertEquals("hero.png", PortablePath.parse("assets/../hero.png").encode())
        assertEquals("/a/b", PortablePath.parse("/a/./b/").encode())
        assertEquals(".", PortablePath.parse(".").encode())
        assertFailsWith<IllegalArgumentException> { PortablePath.parse("../escape.txt") }
        assertFailsWith<IllegalArgumentException> { PortablePath.parse("a/../../escape.txt") }
        assertFailsWith<IllegalArgumentException> { PortablePath.parse("C:\\games\\hero.png") }
        assertNull(PortablePath.parseOrNull("../escape.txt"))
    }

    @Test
    public fun portablePathOperations() {
        val path = PortablePath.parse("assets/sprites/Hero.PNG")
        assertEquals("Hero.PNG", path.name)
        assertEquals("Hero", path.stem)
        assertEquals("png", path.extension)
        assertEquals("assets/sprites", path.parent()?.encode())
        assertEquals("assets/sprites/Hero.webp", path.withExtension("WEBP").encode())
        assertTrue(path.isUnder(PortablePath.parse("assets")))
        assertFalse(path.isUnder(PortablePath.parse("audio")))
        assertEquals(
            "../../audio/theme.ogg",
            PortablePath.parse("assets/sprites").relativizeTo(PortablePath.parse("audio/theme.ogg")),
        )
        assertEquals(
            "c/d.txt",
            PortablePath.parse("a/b").relativizeTo(PortablePath.parse("a/b/c/d.txt")),
        )
        assertEquals(
            "/elsewhere.txt",
            PortablePath.parse("a/b").resolve(PortablePath.parse("/elsewhere.txt")).encode(),
        )
        assertEquals("a/b/c.txt", PortablePath.parse("a").resolve(PortablePath.parse("b/c.txt")).encode())
    }

    @Test
    public fun assetAuditCatchesCrossPlatformTraps() {
        val issues =
            AssetPathAudit.audit(
                listOf(
                    "sprites/Hero.png",
                    "sprites/hero.png",
                    "audio/con.wav",
                    "ui/button.png ",
                    "/absolute.png",
                    "ok/theme.ogg",
                    "ok/theme.ogg",
                ),
            )
        val problems = issues.map { it.problem }
        assertTrue(problems.any { it.contains("collides case-insensitively") }, problems.toString())
        assertTrue(problems.any { it.contains("reserved Windows") }, problems.toString())
        assertTrue(problems.any { it.contains("trailing dot/space") }, problems.toString())
        assertTrue(problems.any { it.contains("must be relative") }, problems.toString())
        assertTrue(problems.any { it.contains("listed 2 times") }, problems.toString())
        assertTrue(AssetPathAudit.isPortable(listOf("sprites/hero.png", "audio/theme.ogg")))
        assertEquals(
            PathCaseSensitivity.INSENSITIVE_PRESERVING,
            PathPolicy.caseSensitivity(PlatformKind.DESKTOP_JVM),
        )
        assertEquals(PathCaseSensitivity.SENSITIVE, PathPolicy.caseSensitivity(PlatformKind.ANDROID))
    }

    @Test
    public fun ma3dUriRoundTripsAndRejectsEscapes() {
        val uri = Ma3dUri.parse("ma3d://assets/sprites/hero.png")
        assertEquals("assets", uri.area)
        assertEquals("sprites/hero.png", uri.path.encode())
        assertEquals("ma3d://assets/sprites/hero.png", uri.encode())
        assertNull(Ma3dUri.parseOrNull("ma3d://assets/../secret"))
        assertNull(Ma3dUri.parseOrNull("https://example.com/hero.png"))
        assertNull(Ma3dUri.parseOrNull("ma3d://unknown/hero.png"))
    }
}
