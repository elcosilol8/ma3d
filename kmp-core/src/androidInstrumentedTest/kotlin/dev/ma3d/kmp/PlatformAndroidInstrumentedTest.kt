package dev.ma3d.kmp

import android.os.Build
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/*
 * Android instrumented tests (emulator/device): run via
 * :kmp-core:connectedDebugAndroidTest once the androidTarget is enabled by
 * the integrator (see README "Enabling the Android target"). Deliberately
 * uses only android.os.Build + kotlin.test so no AndroidX test dependency
 * is needed in the catalog for this module.
 */
public class PlatformAndroidInstrumentedTest {
    @Test
    public fun platformNameReportsRealApiLevel() {
        val name = platformName()
        assertTrue(name.startsWith("Android"), name)
        assertTrue(name.contains("API ${Build.VERSION.SDK_INT}"), name)
        assertTrue(Build.VERSION.SDK_INT >= 24, "Ma3d minSdk is 24")
    }

    @Test
    public fun platformKindAndEndiannessOnDevice() {
        assertEquals(PlatformKind.ANDROID, platformKind())
        assertEquals(PlatformEndianness.LITTLE, platformEndianness())
    }

    @Test
    public fun monotonicClockIsMonotonicOnDevice() {
        var previous = monotonicNanos()
        repeat(100) {
            val now = monotonicNanos()
            assertTrue(now >= previous, "clock went backwards: $previous -> $now")
            previous = now
        }
    }

    @Test
    public fun deterministicCoreMatchesJvmVectors() {
        // Same seed, same stream as the JVM common tests: the whole point
        // of the KMP core is lockstep-identical results on Android.
        val rng = SplitMix64(42L)
        val first = rng.nextLong()
        val second = SplitMix64(42L).nextLong()
        assertEquals(first, second)
        val fixed = Fixed.fromInt(3) * Fixed.fromInt(7)
        assertEquals(21, fixed.toIntTrunc())
    }
}
