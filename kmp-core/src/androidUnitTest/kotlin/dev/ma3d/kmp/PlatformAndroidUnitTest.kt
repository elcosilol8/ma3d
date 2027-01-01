package dev.ma3d.kmp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/*
 * Android unit tests (host JVM, android.jar stubs): run via
 * :kmp-core:testDebugUnitTest once the androidTarget is enabled by the
 * integrator (see README "Enabling the Android target"). They verify the
 * androidMain actuals that do not need a device; Build.VERSION fields are
 * stubbed on the host, so only shape, not values, is asserted here. The
 * device values are asserted in androidInstrumentedTest.
 */
public class PlatformAndroidUnitTest {
    @Test
    public fun platformKindIsAndroid() {
        assertEquals(PlatformKind.ANDROID, platformKind())
    }

    @Test
    public fun endiannessIsLittleOnAndroidAbis() {
        // Every Android ABI Ma3d ships (arm64-v8a, armeabi-v7a, x86_64) is
        // little-endian; the actual reads ByteOrder.nativeOrder().
        assertEquals(PlatformEndianness.LITTLE, platformEndianness())
        assertTrue(platformIsLittleEndian())
    }

    @Test
    public fun monotonicClockAdvances() {
        val first = monotonicNanos()
        var spins = 0
        while (monotonicNanos() <= first && spins < 1_000_000) {
            spins++
        }
        assertTrue(monotonicNanos() > first, "monotonic clock must advance")
    }

    @Test
    public fun platformNameMentionsAndroid() {
        assertTrue(platformName().startsWith("Android"), platformName())
    }

    @Test
    public fun commonInputModelWorksOnAndroidTarget() {
        val layout = VirtualLayout.twinStickDefaults()
        assertTrue(layout.controls.isNotEmpty())
        val glyph = GlyphCatalog.glyphFor("pad.a", GlyphFamily.XBOX)
        assertEquals("A", glyph.label)
    }
}
