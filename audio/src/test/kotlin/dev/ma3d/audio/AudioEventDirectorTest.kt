package dev.ma3d.audio

import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class AudioEventDirectorTest {
    private fun director(maxVoices: Int = 4): AudioEventDirector {
        val director = AudioEventDirector(maxVoices = maxVoices, seed = 7L)
        director.defineAll(
            listOf(
                AudioEventDef(
                    "hit",
                    priority = 60,
                    maxInstances = 2,
                    cooldownTicks = 5,
                    durationTicks = 30,
                    minPitch = 0.9f,
                    maxPitch = 1.1f,
                    maxDistance = 40f,
                    toneHz = 220.0,
                ),
                AudioEventDef("ambience", bus = AudioBusKind.AMBIENCE, priority = 10, durationTicks = 600),
                AudioEventDef("roar", priority = 95, maxInstances = 1, durationTicks = 90, toneHz = 80.0),
                AudioEventDef("ui", bus = AudioBusKind.UI, priority = 80, durationTicks = 6, toneHz = 880.0),
            ),
        )
        return director
    }

    private val listener: Vec3 = Vec3.ZERO

    @Test
    public fun cooldownInstancesAndDistanceCull() {
        val director = director()
        val first = director.play("hit", 0L, Vec3(3f, 0f, 0f), listener)
        assertTrue(first is AudioPlayResult.Played)
        // Cooldown blocks an immediate retrigger.
        val cooled = director.play("hit", 2L, Vec3(3f, 0f, 0f), listener)
        assertEquals(
            AudioRejectReason.COOLDOWN,
            (cooled as AudioPlayResult.Rejected).reason,
        )
        // After cooldown, a second instance fits; a third exceeds the cap.
        assertTrue(director.play("hit", 5L, Vec3(3f, 0f, 0f), listener) is AudioPlayResult.Played)
        val capped = director.play("hit", 10L, Vec3(3f, 0f, 0f), listener)
        assertEquals(
            AudioRejectReason.MAX_INSTANCES,
            (capped as AudioPlayResult.Rejected).reason,
        )
        // Distance culling happens before allocation.
        val far = director.play("hit", 100L, Vec3(100f, 0f, 0f), listener)
        assertEquals(AudioRejectReason.TOO_FAR, (far as AudioPlayResult.Rejected).reason)
        val unknown = director.play("nope", 100L, listener, listener)
        assertEquals(
            AudioRejectReason.UNKNOWN_EVENT,
            (unknown as AudioPlayResult.Rejected).reason,
        )
        assertEquals(2L, director.playCount("hit"))
        assertEquals(4L, director.totalRejected())
    }

    @Test
    public fun spatialGainPanAndPitchVariationAreDeterministic() {
        fun run(): List<AudioPlayResult.Played> {
            val director = director()
            val results = mutableListOf<AudioPlayResult.Played>()
            for (tick in listOf(0L, 20L, 40L)) {
                val result = director.play("hit", tick, Vec3(10f, 0f, 0f), listener)
                results.add(result as AudioPlayResult.Played)
            }
            return results
        }
        val a = run()
        val b = run()
        assertEquals(a.map { it.pitch }, b.map { it.pitch })
        assertTrue(a.all { it.pitch in 0.9f..1.1f })
        assertTrue(a.all { it.pan > 0.9f }) // source hard right
        assertTrue(a.all { it.gain < 0.2f }) // 10m away, inverse falloff
        val atListener = director().play("ui", 0L, listener, listener) as AudioPlayResult.Played
        assertEquals(0f, atListener.pan)
        assertEquals(1f, atListener.gain)
    }

    @Test
    public fun voiceBudgetStealsOnlyForHigherPriority() {
        val director = director(maxVoices = 2)
        director.play("ambience", 0L, Vec3(5f, 0f, 0f), listener)
        director.play("ambience", 1L, Vec3(6f, 0f, 0f), listener)
        assertEquals(2, director.activeVoiceCount())
        // Equal/low priority cannot steal.
        val blocked = director.play("ambience", 2L, Vec3(5f, 0f, 0f), listener)
        assertEquals(
            AudioRejectReason.VOICE_BUDGET,
            (blocked as AudioPlayResult.Rejected).reason,
        )
        // The roar steals the oldest ambience voice.
        val roar = director.play("roar", 3L, Vec3(8f, 0f, 0f), listener) as AudioPlayResult.Played
        assertTrue(roar.stoleVoiceId != null)
        assertEquals(1L, director.stolenCount)
        assertEquals(2, director.activeVoiceCount())
        assertEquals(1, director.activeCount("ambience"))
        // Expiry frees voices.
        director.expire(10_000L)
        assertEquals(0, director.activeVoiceCount())
        assertTrue(director.expiredCount >= 2L)
    }

    @Test
    public fun renderChecksumIsStableAndSilentWhenIdle() {
        val idle = director()
        assertEquals(0f, idle.renderPeak())
        val a = director()
        val b = director()
        a.play("roar", 0L, Vec3(2f, 0f, 0f), listener)
        b.play("roar", 0L, Vec3(2f, 0f, 0f), listener)
        assertEquals(a.renderChecksum(), b.renderChecksum())
        assertTrue(a.renderPeak() > 0f)
        assertTrue(a.report().contains("roar plays=1"))
    }

    @Test
    public fun musicIntensitySmoothsAndLayers() {
        val music = MusicIntensity(attackPerTick = 0.1f, releasePerTick = 0.05f)
        music.setTarget(1f)
        repeat(5) { music.update() }
        assertEquals(0.5f, music.current, 0.001f)
        assertTrue(music.layerGain("combat") > 0f)
        assertEquals(0f, music.layerGain("boss"))
        repeat(10) { music.update() }
        assertEquals(1f, music.current, 0.001f)
        assertEquals(1f, music.layerGain("boss"), 0.001f)
        music.setTarget(0f)
        repeat(4) { music.update() }
        assertEquals(0.8f, music.current, 0.001f)
        assertEquals(setOf("calm", "combat", "boss"), music.layerGains().keys)
    }

    @Test
    public fun stopAllAndStopBus() {
        val director = director()
        director.play("ambience", 0L, Vec3(1f, 0f, 0f), listener)
        director.play("ui", 0L, listener, listener)
        assertEquals(1, director.stopBus(AudioBusKind.AMBIENCE))
        assertEquals(1, director.stopAll("ui"))
        assertEquals(0, director.activeVoiceCount())
    }
}
