package dev.ma3d.kmp

import java.nio.ByteBuffer
import java.nio.ByteOrder as NioByteOrder

// JVM-only bridges between the common core and JDK types. Kept in jvmMain so
// common code never sees java.* — the same common sources compile unchanged
// for the future Android/Wasm/Native targets.

/** Wraps common bytes in a [ByteBuffer] with the matching byte order. */
public fun ByteWriter.toByteBuffer(): ByteBuffer {
    val bytes = toByteArray()
    val buffer = ByteBuffer.wrap(bytes)
    buffer.order(if (order == ByteOrder.LITTLE_ENDIAN) NioByteOrder.LITTLE_ENDIAN else NioByteOrder.BIG_ENDIAN)
    return buffer
}

/** Reads the remaining bytes of [buffer] as a common [ByteReader]. */
public fun ByteBuffer.toByteReader(): ByteReader {
    val bytes = ByteArray(remaining())
    get(bytes)
    val commonOrder = if (order() == NioByteOrder.LITTLE_ENDIAN) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
    return ByteReader(bytes, commonOrder)
}

/**
 * Frame pacer driven by the platform monotonic clock: call [beginFrame] once
 * per rendered frame and simulate the returned number of ticks. This is the
 * one place wall time enters the engine, and it only decides *how many*
 * deterministic ticks run, never what a tick computes.
 */
public class JvmFramePacer(
    ticksPerSecond: Int,
    maxTicksPerFrame: Int = 5,
) {
    private val accumulator: FixedStepAccumulator = FixedStepAccumulator(ticksPerSecond, maxTicksPerFrame)
    private var lastNanos: Long = -1L

    public val totalTicks: Long get() = accumulator.totalTicks
    public val droppedNanos: Long get() = accumulator.droppedNanos

    /** Ticks to simulate for this frame; the first call only arms the clock. */
    public fun beginFrame(): Int {
        val now = monotonicNanos()
        if (lastNanos < 0L) {
            lastNanos = now
            return 0
        }
        val elapsed = now - lastNanos
        lastNanos = now
        return accumulator.advance(elapsed)
    }

    /** Render interpolation factor in [0, 1). */
    public fun alpha(): Double = accumulator.alpha()

    public fun reset() {
        lastNanos = -1L
        accumulator.reset()
    }
}

/** Available processors, for sizing job pools. At least 1. */
public fun availableProcessors(): Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
