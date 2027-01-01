package dev.ma3d.kmp

// Kotlin/Wasm (JS host) actuals. WebAssembly memory is little-endian by
// specification, so the host byte order answer is exact, not a heuristic.

@JsFun("() => performance.now()")
private external fun performanceNowMillis(): Double

public actual fun platformName(): String = "WasmJs"

public actual fun platformEndianness(): PlatformEndianness = PlatformEndianness.LITTLE

/** performance.now(): monotonic, sub-millisecond, scaled to nanoseconds. */
public actual fun monotonicNanos(): Long = (performanceNowMillis() * 1_000_000.0).toLong()

public actual fun platformKind(): PlatformKind = PlatformKind.WEB_WASM
