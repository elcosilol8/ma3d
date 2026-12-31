package dev.ma3d.audio

import dev.ma3d.math.Vec3
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

/** One mono PCM clip, samples in -1..1. */
public class AudioClip(
    public val sampleRate: Int,
    public val samples: FloatArray,
) {
    init {
        require(sampleRate > 0) { "sampleRate must be positive" }
    }

    public val durationSeconds: Double get() = samples.size.toDouble() / sampleRate

    public fun peak(): Float = samples.maxOfOrNull { kotlin.math.abs(it) } ?: 0f

    public companion object {
        /** Deterministic sine tone, used by samples and tests. */
        public fun sine(
            frequencyHz: Double,
            seconds: Double,
            sampleRate: Int = 44100,
        ): AudioClip {
            val count = (seconds * sampleRate).toInt().coerceAtLeast(1)
            val data =
                FloatArray(count) { i ->
                    sin(2.0 * PI * frequencyHz * i / sampleRate).toFloat() * 0.5f
                }
            return AudioClip(sampleRate, data)
        }
    }
}

/** Spatial placement result: linear gain plus stereo pan in -1..1. */
public data class SpatialGain(
    public val gain: Float,
    public val pan: Float,
)

/** Inverse-distance attenuation with a simple constant-power pan law. */
public object Spatializer {
    public fun gainFor(
        source: Vec3,
        listener: Vec3,
        listenerRight: Vec3,
    ): SpatialGain {
        val delta = source - listener
        val distance = delta.length().coerceAtLeast(0.001f)
        val gain = (1f / (1f + distance)).coerceIn(0f, 1f)
        val pan =
            if (distance <= 0.001f) {
                0f
            } else {
                (delta.normalized().dot(listenerRight.normalized())).coerceIn(-1f, 1f)
            }
        return SpatialGain(gain, pan)
    }
}

/** Deterministic stereo mixer: voices are summed in insertion order, then soft-clipped. */
public class Mixer(
    public val sampleRate: Int = 44100,
) {
    private data class Voice(
        val clip: AudioClip,
        val gain: Float,
        val pan: Float,
        val startFrame: Int,
    )

    private val voices = mutableListOf<Voice>()

    public fun add(
        clip: AudioClip,
        gain: Float = 1f,
        pan: Float = 0f,
        startFrame: Int = 0,
    ) {
        require(clip.sampleRate == sampleRate) { "clip sample rate must match mixer" }
        voices.add(Voice(clip, gain.coerceIn(0f, 2f), pan.coerceIn(-1f, 1f), startFrame.coerceAtLeast(0)))
    }

    public val voiceCount: Int get() = voices.size

    /** Renders interleaved stereo frames. Same voices in same order = identical output. */
    public fun render(frames: Int): FloatArray {
        val out = FloatArray(frames * 2)
        for (voice in voices) {
            val angle = (voice.pan + 1f) * (PI.toFloat() / 4f)
            val leftGain = voice.gain * kotlin.math.cos(angle)
            val rightGain = voice.gain * kotlin.math.sin(angle)
            for (i in voice.clip.samples.indices) {
                val frame = voice.startFrame + i
                if (frame >= frames) break
                val sample = voice.clip.samples[i]
                out[frame * 2] += sample * leftGain
                out[frame * 2 + 1] += sample * rightGain
            }
        }
        for (i in out.indices) {
            out[i] = softClip(out[i])
        }
        return out
    }

    public companion object {
        public fun softClip(x: Float): Float = x / sqrt(1f + x * x)
    }
}

/** Minimal 16-bit PCM WAV writer (little endian), no external dependency. */
public object WavWriter {
    public fun encode(clip: AudioClip): ByteArray {
        val dataBytes = clip.samples.size * 2
        val out = ByteArray(44 + dataBytes)

        fun putString(
            offset: Int,
            value: String,
        ) {
            value.forEachIndexed { i, c -> out[offset + i] = c.code.toByte() }
        }

        fun putInt(
            offset: Int,
            value: Int,
        ) {
            for (i in 0 until 4) out[offset + i] = (value shr (8 * i)).toByte()
        }

        fun putShort(
            offset: Int,
            value: Int,
        ) {
            for (i in 0 until 2) out[offset + i] = (value shr (8 * i)).toByte()
        }
        putString(0, "RIFF")
        putInt(4, 36 + dataBytes)
        putString(8, "WAVE")
        putString(12, "fmt ")
        putInt(16, 16)
        putShort(20, 1)
        putShort(22, 1)
        putInt(24, clip.sampleRate)
        putInt(28, clip.sampleRate * 2)
        putShort(32, 2)
        putShort(34, 16)
        putString(36, "data")
        putInt(40, dataBytes)
        clip.samples.forEachIndexed { i, sample ->
            val value = (sample.coerceIn(-1f, 1f) * 32767f).toInt()
            putShort(44 + i * 2, value)
        }
        return out
    }
}
