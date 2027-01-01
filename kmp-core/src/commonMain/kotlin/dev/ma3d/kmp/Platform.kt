package dev.ma3d.kmp

// Platform services the deterministic core cannot provide by itself.
//
// Everything else in this module is pure common code: identical inputs give
// identical outputs on every target, which is what lockstep simulation,
// replay and cross-platform state hashing rely on. The declarations here are
// the deliberate exception and are kept minimal: a monotonic clock for
// profiling (never for simulation), a human-readable platform name for logs,
// and the host byte order for diagnostics. Serialized formats in this module
// always use an explicit byte order and never depend on [platformIsLittleEndian].

/** Byte order of the host platform. Diagnostics only; wire formats are explicit. */
public enum class PlatformEndianness {
    LITTLE,
    BIG,
}

/** Human-readable platform name, e.g. "JVM 21 (Linux)". For logs, never for logic. */
public expect fun platformName(): String

/** Host byte order. */
public expect fun platformEndianness(): PlatformEndianness

/**
 * Monotonic nanosecond clock for profiling and frame pacing.
 *
 * The origin is unspecified and the value must never feed simulation state:
 * two machines will disagree, by design. Use tick counters for gameplay time.
 */
public expect fun monotonicNanos(): Long

/** Convenience: true when the host stores the least significant byte first. */
public fun platformIsLittleEndian(): Boolean = platformEndianness() == PlatformEndianness.LITTLE

/** Which rollout platform this build runs on. For feature gates, never for simulation. */
public expect fun platformKind(): PlatformKind
