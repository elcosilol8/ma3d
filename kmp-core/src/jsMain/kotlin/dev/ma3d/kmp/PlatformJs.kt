package dev.ma3d.kmp

import kotlin.js.Date

// Kotlin/JS actuals. The JS numeric model is little-endian for typed-array
// views on every engine Kotlin/JS supports in practice, and the wire formats
// in this module never depend on host order anyway (see Platform.kt).

public actual fun platformName(): String = "JS"

public actual fun platformEndianness(): PlatformEndianness = PlatformEndianness.LITTLE

/**
 * Millisecond-resolution monotonic-enough clock for profiling.
 *
 * Date.now is a wall clock, so it can step backwards under NTP correction;
 * it is still the only clock available without DOM/Node interop types, and
 * the contract in Platform.kt already forbids feeding it into simulation.
 * Values are scaled to nanoseconds to match the other targets.
 */
public actual fun monotonicNanos(): Long = (Date.now() * 1_000_000.0).toLong()

public actual fun platformKind(): PlatformKind = PlatformKind.WEB_JS
