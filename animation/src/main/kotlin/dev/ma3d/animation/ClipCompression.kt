package dev.ma3d.animation

import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Animation clip compression: keyframe reduction with bounded error plus a
 * quantized binary codec (the ACL-style pipeline the flagship games ship
 * with instead of raw keyframes).
 *
 * Pipeline:
 * 1. Sample the source clip at [CompressionSettings.sampleRateHz].
 * 2. Reduce keys by recursive subdivision: a span collapses to its ends
 *    only when linear/slerp interpolation stays within the position,
 *    rotation and scale error budgets at every interior sample. The error
 *    bound is therefore guaranteed at sample resolution, not hoped for.
 * 3. Quantize: positions/scales to 16-bit over per-clip bounds, rotations
 *    smallest-three packed into 32 bits (2-bit largest component + 3x10-bit
 *    signed components), key times to 16-bit normalised. A CRC-32 guards
 *    the payload so corrupt assets fail loudly at load.
 *
 * Decompression rebuilds a regular [AnimationClip]; the runtime sampler
 * does not know or care that the clip was compressed.
 */

public data class CompressionSettings(
    public val sampleRateHz: Float = 30f,
    /** Max allowed position error in metres at any sample. */
    public val positionEpsilon: Float = 0.002f,
    /** Max allowed rotation error in radians at any sample. */
    public val rotationEpsilon: Float = 0.01f,
    public val scaleEpsilon: Float = 0.002f,
) {
    init {
        require(sampleRateHz > 0f) { "sampleRateHz must be > 0" }
        require(positionEpsilon >= 0f && rotationEpsilon >= 0f && scaleEpsilon >= 0f) {
            "epsilons must be >= 0"
        }
    }

    public companion object {
        /** Near-lossless for hero/cinematic clips. */
        public val HIGH_QUALITY: CompressionSettings =
            CompressionSettings(60f, 0.0005f, 0.003f, 0.0005f)

        /** Balanced default for gameplay clips. */
        public val BALANCED: CompressionSettings = CompressionSettings()

        /** Aggressive for background NPC loops. */
        public val SMALL: CompressionSettings =
            CompressionSettings(24f, 0.01f, 0.04f, 0.01f)
    }
}

public data class CompressionStats(
    public val sourceSamples: Int,
    public val keptKeys: Int,
    public val boneCount: Int,
    public val encodedBytes: Int,
    /** Bytes the sampled clip would take as raw float keyframes. */
    public val rawBytes: Int,
) {
    public val ratio: Float get() = if (rawBytes > 0) encodedBytes.toFloat() / rawBytes else 1f
}

public data class CompressedClip(
    public val name: String,
    public val durationSeconds: Float,
    public val loop: Boolean,
    public val bytes: ByteArray,
    public val stats: CompressionStats,
) {
    override fun equals(other: Any?): Boolean = other is CompressedClip && name == other.name && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = 31 * name.hashCode() + bytes.contentHashCode()
}

public data class ClipErrorReport(
    public val maxPositionError: Float,
    public val meanPositionError: Float,
    public val maxRotationErrorRadians: Float,
    public val samplesCompared: Int,
)

public object ClipCompressor {
    private const val MAGIC: Int = 0x4D334143 // "M3AC"
    private const val VERSION: Int = 1

    public fun compress(
        clip: AnimationClip,
        boneCount: Int,
        settings: CompressionSettings = CompressionSettings.BALANCED,
    ): CompressedClip {
        require(boneCount > 0) { "boneCount must be > 0" }
        val sampleCount = max(2, (clip.durationSeconds * settings.sampleRateHz).roundToInt() + 1)
        val times =
            FloatArray(sampleCount) { i ->
                clip.durationSeconds * i / (sampleCount - 1)
            }
        // Looping clips wrap when sampled at exactly the duration; sample
        // an epsilon before the seam so the last key is the authored
        // end-of-cycle pose, not the cycle start.
        val poses =
            times.map { time ->
                val sampleTime =
                    if (clip.loop && time >= clip.durationSeconds) {
                        clip.durationSeconds * (1f - 1e-5f)
                    } else {
                        time
                    }
                clip.sample(sampleTime)
            }
        for (pose in poses) {
            require(pose.localTransforms.size == boneCount) {
                "pose bone count ${pose.localTransforms.size} != $boneCount"
            }
        }
        val kept = reduceKeys(times, poses, settings)
        val bytes = encode(clip, times, poses, kept, boneCount)
        val rawBytes = sampleCount * boneCount * 10 * 4
        return CompressedClip(
            name = clip.name,
            durationSeconds = clip.durationSeconds,
            loop = clip.loop,
            bytes = bytes,
            stats =
                CompressionStats(
                    sourceSamples = sampleCount,
                    keptKeys = kept.size,
                    boneCount = boneCount,
                    encodedBytes = bytes.size,
                    rawBytes = rawBytes,
                ),
        )
    }

    /**
     * Recursive subdivision key reduction. A span [from, to] is kept as two
     * keys when interpolating between them reproduces every interior
     * sample within budget; otherwise it splits at the worst sample.
     */
    internal fun reduceKeys(
        times: FloatArray,
        poses: List<Pose>,
        settings: CompressionSettings,
    ): List<Int> {
        val kept = sortedSetOf(0, times.size - 1)
        val stack = ArrayDeque<Pair<Int, Int>>()
        stack.addLast(0 to times.size - 1)
        while (stack.isNotEmpty()) {
            val (from, to) = stack.removeLast()
            if (to - from < 2) continue
            var worstIndex = -1
            var worstScore = 1f
            for (i in from + 1 until to) {
                val t = (times[i] - times[from]) / (times[to] - times[from])
                val interpolated = poses[from].blend(poses[to], t)
                val score = errorScore(interpolated, poses[i], settings)
                if (score > worstScore) {
                    worstScore = score
                    worstIndex = i
                }
            }
            if (worstIndex >= 0) {
                kept.add(worstIndex)
                stack.addLast(from to worstIndex)
                stack.addLast(worstIndex to to)
            }
        }
        return kept.toList()
    }

    /** Worst normalised error across bones: > 1 means over budget. */
    private fun errorScore(
        interpolated: Pose,
        actual: Pose,
        settings: CompressionSettings,
    ): Float {
        var worst = 0f
        for (bone in interpolated.localTransforms.indices) {
            val a = interpolated.localTransforms[bone]
            val b = actual.localTransforms[bone]
            if (settings.positionEpsilon > 0f) {
                worst = max(worst, a.position.distanceTo(b.position) / settings.positionEpsilon)
            } else if (a.position != b.position) {
                return Float.POSITIVE_INFINITY
            }
            if (settings.rotationEpsilon > 0f) {
                worst = max(worst, rotationAngle(a.rotation, b.rotation) / settings.rotationEpsilon)
            }
            if (settings.scaleEpsilon > 0f) {
                worst = max(worst, a.scale.distanceTo(b.scale) / settings.scaleEpsilon)
            }
        }
        return worst
    }

    public fun rotationAngle(
        a: Quat,
        b: Quat,
    ): Float {
        val dot = abs(a.normalized().dot(b.normalized())).coerceIn(0f, 1f)
        return 2f * kotlin.math.acos(dot)
    }

    private fun encode(
        clip: AnimationClip,
        times: FloatArray,
        poses: List<Pose>,
        kept: List<Int>,
        boneCount: Int,
    ): ByteArray {
        // Per-clip bounds for position and scale quantization.
        var posMin = Vec3(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY)
        var posMax = Vec3(Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY)
        var scaleMin = posMin
        var scaleMax = posMax
        for (index in kept) {
            for (transform in poses[index].localTransforms) {
                posMin = posMin.componentMin(transform.position)
                posMax = posMax.componentMax(transform.position)
                scaleMin = scaleMin.componentMin(transform.scale)
                scaleMax = scaleMax.componentMax(transform.scale)
            }
        }
        val writer = ByteWriter()
        writer.int(MAGIC)
        writer.int(VERSION)
        writer.float(clip.durationSeconds)
        writer.byte(if (clip.loop) 1 else 0)
        writer.short(boneCount)
        writer.short(kept.size)
        writer.vec3(posMin)
        writer.vec3(posMax)
        writer.vec3(scaleMin)
        writer.vec3(scaleMax)
        for (index in kept) {
            val normalisedTime =
                if (clip.durationSeconds > 0f) times[index] / clip.durationSeconds else 0f
            writer.short((normalisedTime * 65535f).roundToInt().coerceIn(0, 65535))
            for (transform in poses[index].localTransforms) {
                writer.short(quantize(transform.position.x, posMin.x, posMax.x))
                writer.short(quantize(transform.position.y, posMin.y, posMax.y))
                writer.short(quantize(transform.position.z, posMin.z, posMax.z))
                writer.int(packQuat(transform.rotation))
                writer.short(quantize(transform.scale.x, scaleMin.x, scaleMax.x))
                writer.short(quantize(transform.scale.y, scaleMin.y, scaleMax.y))
                writer.short(quantize(transform.scale.z, scaleMin.z, scaleMax.z))
            }
        }
        val payload = writer.toByteArray()
        val crc = crc32(payload)
        val out = ByteWriter()
        out.bytes(payload)
        out.int(crc)
        return out.toByteArray()
    }

    public fun decompress(compressed: CompressedClip): AnimationClip {
        val bytes = compressed.bytes
        require(bytes.size >= 8) { "compressed clip too small" }
        val payload = bytes.copyOf(bytes.size - 4)
        val storedCrc = ByteReader(bytes, bytes.size - 4).int()
        require(crc32(payload) == storedCrc) { "compressed clip CRC mismatch (corrupt asset)" }
        val reader = ByteReader(payload, 0)
        require(reader.int() == MAGIC) { "not a Ma3d compressed clip" }
        require(reader.int() == VERSION) { "unsupported compressed clip version" }
        val duration = reader.float()
        val loop = reader.byte() != 0
        val boneCount = reader.short()
        val keyCount = reader.short()
        val posMin = reader.vec3()
        val posMax = reader.vec3()
        val scaleMin = reader.vec3()
        val scaleMax = reader.vec3()
        val keyframes = mutableListOf<Pair<Float, Pose>>()
        var lastTime = -1f
        repeat(keyCount) {
            var time = reader.short() / 65535f * duration
            // Quantized times must stay strictly increasing for the sampler.
            if (time <= lastTime) time = lastTime + 1e-6f
            lastTime = time
            val transforms =
                List(boneCount) {
                    val position =
                        Vec3(
                            dequantize(reader.short(), posMin.x, posMax.x),
                            dequantize(reader.short(), posMin.y, posMax.y),
                            dequantize(reader.short(), posMin.z, posMax.z),
                        )
                    val rotation = unpackQuat(reader.int())
                    val scale =
                        Vec3(
                            dequantize(reader.short(), scaleMin.x, scaleMax.x),
                            dequantize(reader.short(), scaleMin.y, scaleMax.y),
                            dequantize(reader.short(), scaleMin.z, scaleMax.z),
                        )
                    Transform(position, rotation, scale)
                }
            keyframes.add(time to Pose(transforms))
        }
        return AnimationClip(compressed.name, duration, keyframes, loop)
    }

    /** Compares two clips over [samples] instants (error budget evidence). */
    public fun measureError(
        original: AnimationClip,
        restored: AnimationClip,
        samples: Int = 120,
    ): ClipErrorReport {
        require(samples >= 2) { "samples must be >= 2" }
        var maxPosition = 0f
        var sumPosition = 0f
        var maxRotation = 0f
        var compared = 0
        for (i in 0 until samples) {
            val time = original.durationSeconds * i / (samples - 1)
            val a = original.sample(time)
            val b = restored.sample(time)
            for (bone in a.localTransforms.indices) {
                val positionError =
                    a.localTransforms[bone].position.distanceTo(b.localTransforms[bone].position)
                maxPosition = max(maxPosition, positionError)
                sumPosition += positionError
                maxRotation =
                    max(
                        maxRotation,
                        rotationAngle(
                            a.localTransforms[bone].rotation,
                            b.localTransforms[bone].rotation,
                        ),
                    )
                compared++
            }
        }
        return ClipErrorReport(
            maxPositionError = maxPosition,
            meanPositionError = if (compared > 0) sumPosition / compared else 0f,
            maxRotationErrorRadians = maxRotation,
            samplesCompared = samples,
        )
    }

    internal fun quantize(
        value: Float,
        min: Float,
        max: Float,
    ): Int {
        if (max <= min) return 0
        val normalised = (value - min) / (max - min)
        return (normalised * 65535f).roundToInt().coerceIn(0, 65535)
    }

    internal fun dequantize(
        value: Int,
        min: Float,
        max: Float,
    ): Float = if (max <= min) min else min + (max - min) * (value / 65535f)

    /**
     * Smallest-three quaternion packing: drop the largest component (sign
     * normalised positive), store the other three in 10 bits each over
     * [-1/sqrt(2), 1/sqrt(2)].
     */
    internal fun packQuat(quat: Quat): Int {
        val q = quat.normalized()
        val components = floatArrayOf(q.x, q.y, q.z, q.w)
        var largest = 0
        for (i in 1..3) {
            if (abs(components[i]) > abs(components[largest])) largest = i
        }
        val sign = if (components[largest] < 0f) -1f else 1f
        var packed = largest
        var shift = 2
        val bound = 0.70710678f
        for (i in 0..3) {
            if (i == largest) continue
            val value = components[i] * sign
            val normalised = (value / bound * 0.5f + 0.5f).coerceIn(0f, 1f)
            val quantized = (normalised * 1023f).roundToInt().coerceIn(0, 1023)
            packed = packed or (quantized shl shift)
            shift += 10
        }
        return packed
    }

    internal fun unpackQuat(packed: Int): Quat {
        val largest = packed and 0x3
        val bound = 0.70710678f
        val components = FloatArray(4)
        var shift = 2
        var sumSquares = 0f
        for (i in 0..3) {
            if (i == largest) continue
            val quantized = (packed ushr shift) and 0x3FF
            val value = (quantized / 1023f - 0.5f) * 2f * bound
            components[i] = value
            sumSquares += value * value
            shift += 10
        }
        components[largest] = sqrt(max(0f, 1f - sumSquares))
        return Quat(components[0], components[1], components[2], components[3]).normalized()
    }

    internal fun crc32(bytes: ByteArray): Int {
        var crc = -1
        for (byte in bytes) {
            crc = crc xor (byte.toInt() and 0xFF)
            repeat(8) {
                crc = if (crc and 1 != 0) (crc ushr 1) xor -306674912 else crc ushr 1
            }
        }
        return crc xor -1
    }

    private class ByteWriter {
        private val buffer = mutableListOf<Byte>()

        fun byte(value: Int) {
            buffer.add(value.toByte())
        }

        fun short(value: Int) {
            buffer.add((value and 0xFF).toByte())
            buffer.add(((value ushr 8) and 0xFF).toByte())
        }

        fun int(value: Int) {
            for (shift in 0..24 step 8) buffer.add(((value ushr shift) and 0xFF).toByte())
        }

        fun float(value: Float) {
            int(value.toRawBits())
        }

        fun vec3(value: Vec3) {
            float(value.x)
            float(value.y)
            float(value.z)
        }

        fun bytes(value: ByteArray) {
            for (byte in value) buffer.add(byte)
        }

        fun toByteArray(): ByteArray = ByteArray(buffer.size) { buffer[it] }
    }

    private class ByteReader(
        private val bytes: ByteArray,
        startOffset: Int,
    ) {
        private var offset: Int = startOffset

        fun byte(): Int = bytes[offset++].toInt() and 0xFF

        fun short(): Int = byte() or (byte() shl 8)

        fun int(): Int {
            var value = 0
            for (shift in 0..24 step 8) value = value or (byte() shl shift)
            return value
        }

        fun float(): Float = Float.fromBits(int())

        fun vec3(): Vec3 = Vec3(float(), float(), float())
    }
}
