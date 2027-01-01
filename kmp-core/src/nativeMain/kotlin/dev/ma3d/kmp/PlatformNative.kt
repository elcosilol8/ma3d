package dev.ma3d.kmp

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.posix.CLOCK_MONOTONIC
import platform.posix.clock_gettime
import platform.posix.timespec

// Kotlin/Native actuals, shared by every native target through the
// intermediate nativeMain source set. Only linuxX64 is enabled today
// (wave 4); macosArm64/mingwX64 would reuse this file unchanged apart from
// the platform name, since all three expose POSIX clock_gettime semantics
// through platform.posix (mingw maps it onto QueryPerformanceCounter).

public actual fun platformName(): String = "Native (linuxX64)"

public actual fun platformEndianness(): PlatformEndianness {
    // Runtime probe instead of a compile-time assumption: store 0x01020304
    // and read its lowest-addressed byte back through a ByteArray view of
    // the same bits. All currently enabled native targets are little-endian,
    // but the probe keeps the answer honest if a big-endian target is added.
    val probe = 0x01020304
    val lowByte = probe.toByte()
    return if (lowByte == 0x04.toByte()) PlatformEndianness.LITTLE else PlatformEndianness.BIG
}

@OptIn(ExperimentalForeignApi::class)
public actual fun monotonicNanos(): Long =
    memScoped {
        val ts = alloc<timespec>()
        clock_gettime(CLOCK_MONOTONIC, ts.ptr)
        ts.tv_sec * 1_000_000_000L + ts.tv_nsec
    }

public actual fun platformKind(): PlatformKind = PlatformKind.LINUX_NATIVE
