package dev.ma3d.kmp

import android.os.Build
import java.nio.ByteOrder

// Android actuals, prepared for the KMP androidTarget.
//
// This source set is NOT compiled by the current build: enabling
// androidTarget needs the Android Gradle Plugin and an Android SDK, and
// neither is available to the offline build (AGP is not in the version
// catalog, no SDK in the VM). Turning the target on without them would
// break the main build, so the target stays off and these actuals wait
// here, mirroring jvmMain exactly. The integrator steps are in
// kmp-core/build.gradle.kts and kmp-core/README.md. Until the target is
// enabled and CI compiles this file, treat it as reviewed-but-unverified.

public actual fun platformName(): String = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"

public actual fun platformEndianness(): PlatformEndianness =
    if (ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN) {
        PlatformEndianness.LITTLE
    } else {
        PlatformEndianness.BIG
    }

public actual fun monotonicNanos(): Long = System.nanoTime()

public actual fun platformKind(): PlatformKind = PlatformKind.ANDROID
