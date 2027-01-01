package dev.ma3d.kmp

import java.nio.ByteOrder

public actual fun platformName(): String {
    val version = System.getProperty("java.version") ?: "unknown"
    val os = System.getProperty("os.name") ?: "unknown OS"
    return "JVM $version ($os)"
}

public actual fun platformEndianness(): PlatformEndianness =
    if (ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN) {
        PlatformEndianness.LITTLE
    } else {
        PlatformEndianness.BIG
    }

public actual fun monotonicNanos(): Long = System.nanoTime()

public actual fun platformKind(): PlatformKind = PlatformKind.DESKTOP_JVM
