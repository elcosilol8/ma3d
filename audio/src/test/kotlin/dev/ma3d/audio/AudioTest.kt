package dev.ma3d.audio

import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class AudioTest {
    @Test
    public fun sineClipHasExpectedLengthAndPeak() {
        val clip = AudioClip.sine(440.0, 0.1, 44100)
        assertEquals(4410, clip.samples.size)
        assertTrue(clip.peak() in 0.45f..0.51f)
    }

    @Test
    public fun mixerIsDeterministicAndSoftClips() {
        fun build(): FloatArray {
            val mixer = Mixer()
            mixer.add(AudioClip.sine(220.0, 0.05), gain = 2f, pan = -0.5f)
            mixer.add(AudioClip.sine(330.0, 0.05), gain = 2f, pan = 0.5f, startFrame = 100)
            return mixer.render(2205)
        }
        val a = build()
        val b = build()
        assertTrue(a.contentEquals(b))
        assertTrue(a.all { it in -1f..1f })
    }

    @Test
    public fun spatialGainFallsWithDistanceAndPans() {
        val near = Spatializer.gainFor(Vec3(1f, 0f, 0f), Vec3.ZERO, Vec3.UNIT_X)
        val far = Spatializer.gainFor(Vec3(20f, 0f, 0f), Vec3.ZERO, Vec3.UNIT_X)
        assertTrue(near.gain > far.gain)
        assertTrue(near.pan > 0.9f)
    }

    @Test
    public fun wavHeaderIsWellFormed() {
        val bytes = WavWriter.encode(AudioClip.sine(440.0, 0.01, 8000))
        assertEquals("RIFF", bytes.decodeToString(0, 4))
        assertEquals("WAVE", bytes.decodeToString(8, 12))
        assertEquals(44 + 80 * 2, bytes.size)
    }
}
