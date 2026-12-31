package dev.ma3d.audio

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class BusMixerAdaptiveMusicTest {
    @Test
    public fun decibelConversionsRoundTrip() {
        assertEquals(1f, decibelsToGain(0f), 0.0001f)
        assertEquals(0.5f, decibelsToGain(-6.0206f), 0.001f)
        assertEquals(0f, decibelsToGain(-90f))
        assertEquals(-6.0206f, gainToDecibels(0.5f), 0.01f)
        assertEquals(-80f, gainToDecibels(0f))
        for (db in listOf(-40f, -12f, -3f, 0f, 6f)) {
            assertEquals(db, gainToDecibels(decibelsToGain(db)), 0.01f)
        }
    }

    @Test
    public fun duckerLowersGainUnderLoudKeyAndReleases() {
        val ducker =
            SidechainDucker(
                sampleRate = 48000,
                thresholdDecibels = -24f,
                duckDecibels = -12f,
                attackSeconds = 0.005f,
                releaseSeconds = 0.1f,
                holdSeconds = 0.01f,
            )
        // Silence: no ducking.
        repeat(4800) { ducker.processKeySample(0f) }
        assertTrue(ducker.currentGain > 0.99f)
        // Loud key: gain drops toward -12 dB (0.251).
        repeat(4800) { ducker.processKeySample(0.8f) }
        assertTrue(ducker.isDucking)
        assertEquals(0.251f, ducker.currentGain, 0.05f)
        // Key stops: releases back up.
        repeat(48000) { ducker.processKeySample(0f) }
        assertTrue(ducker.currentGain > 0.95f, "gain ${ducker.currentGain}")
    }

    @Test
    public fun busMixerRoutesAndPans() {
        val mixer = BusMixer()
        val music = mixer.registerBus(MixerBus("music"))
        mixer.registerBus(MixerBus("sfx"))
        val frames = 128
        val output =
            mixer.renderBlock(
                mapOf(
                    "music" to FloatArray(frames) { 0.5f },
                    "sfx" to FloatArray(frames) { 0.25f },
                ),
                frames,
            )
        assertEquals(frames * 2, output.size)
        // Centre pan with constant-power law: each side gets the sum.
        assertEquals(0.75f, output[0], 0.01f)
        assertEquals(0.75f, output[1], 0.01f)
        assertTrue(mixer.masterPeakDecibels() > -3f)
        music.pan = -1f
        val panned = mixer.renderBlock(mapOf("music" to FloatArray(frames) { 0.5f }), frames)
        assertTrue(abs(panned[0]) > abs(panned[1]) * 4f)
    }

    @Test
    public fun muteSoloAndSends() {
        val mixer = BusMixer()
        val music = mixer.registerBus(MixerBus("music"))
        val reverb = mixer.registerBus(MixerBus("reverb"))
        val sfx = mixer.registerBus(MixerBus("sfx"))
        sfx.addSend(BusSend("reverb", gainDecibels = 0f))
        val frames = 64
        val input = mapOf("sfx" to FloatArray(frames) { 0.4f })
        val withSend = mixer.renderBlock(input, frames)
        // Direct 0.4 + reverb return 0.4 = 0.8 per side.
        assertEquals(0.8f, withSend[0], 0.01f)
        reverb.muted = true
        val mutedReturn = mixer.renderBlock(input, frames)
        assertEquals(0.4f, mutedReturn[0], 0.01f)
        reverb.muted = false
        music.soloed = true
        val soloed = mixer.renderBlock(input, frames)
        assertEquals(0f, soloed[0], 0.001f)
    }

    @Test
    public fun dialogueDucksMusicThroughMixer() {
        val mixer = BusMixer().installStandardLayout()
        val frames = 4800
        val musicOnly =
            mixer.renderBlock(mapOf("music" to FloatArray(frames) { 0.5f }), frames)
        val musicPeak = musicOnly.maxOf { abs(it) }
        val withDialogue =
            mixer.renderBlock(
                mapOf(
                    "music" to FloatArray(frames) { 0.5f },
                    "dialogue" to FloatArray(frames) { 0.9f },
                ),
                frames,
            )
        // Music component is ducked: total is less than dialogue + full music.
        val tail = withDialogue.takeLast(200).maxOf { abs(it) }
        assertTrue(tail < 0.9f + musicPeak * 0.6f, "tail=$tail musicPeak=$musicPeak")
        assertTrue(mixer.bus("music").ducker?.isDucking == true)
    }

    @Test
    public fun snapshotCrossfadesGains() {
        val mixer = BusMixer()
        val music = mixer.registerBus(MixerBus("music"))
        mixer.registerBus(MixerBus("sfx"))
        mixer.applySnapshot(
            MixerSnapshot(
                name = "underwater",
                busGainsDecibels = mapOf("music" to -20f),
                mutedBuses = setOf("sfx"),
                transitionSeconds = 0.1f,
            ),
        )
        assertEquals("underwater", mixer.activeSnapshotName)
        val frames = 4800 // 0.1 s at 48 kHz
        mixer.renderBlock(mapOf("music" to FloatArray(frames) { 0.5f }), frames)
        assertEquals(-20f, music.gainDecibels, 0.01f)
        assertTrue(mixer.bus("sfx").muted)
        val quiet = mixer.renderBlock(mapOf("music" to FloatArray(64) { 0.5f }), 64)
        assertEquals(0.05f, quiet[0], 0.01f)
    }

    @Test
    public fun adaptiveMusicQuantisesToBars() {
        val director = AdaptiveMusicDirector(beatsPerBar = 4, tempoBpm = 120f)
        director.registerLayer(MusicLayer("pad", minIntensity = 0f, fadeSeconds = 0.5f))
        director.registerLayer(MusicLayer("drums", minIntensity = 0.4f, fadeSeconds = 0.5f))
        director.registerLayer(MusicLayer("strings", minIntensity = 0.75f, fadeSeconds = 0.5f))
        director.setIntensity(0.9f)
        // Before the first bar boundary nothing changes.
        var transitions = director.update(0.5f)
        assertTrue(transitions.isEmpty())
        assertEquals(0f, director.intensity)
        // Cross the bar (2 s at 120 bpm, 4/4).
        transitions = director.update(1.6f)
        assertEquals(0.9f, director.intensity)
        assertTrue(transitions.any { it.layerId == "drums" && it.fadingIn })
        assertTrue(transitions.any { it.layerId == "strings" && it.fadingIn })
        repeat(20) { director.update(0.1f) }
        assertEquals(1f, director.gainOf("drums"), 0.01f)
        assertEquals(listOf("pad", "drums", "strings"), director.activeLayerIds())
        // Calm down: layers leave at the next bar.
        director.setIntensity(0.1f)
        repeat(30) { director.update(0.1f) }
        assertEquals(listOf("pad"), director.activeLayerIds())
        assertTrue(director.gainOf("drums") < 0.05f)
    }

    @Test
    public fun adaptiveMusicSectionsAndMixing() {
        val director = AdaptiveMusicDirector(beatsPerBar = 4, tempoBpm = 60f)
        director.registerSection(
            "explore",
            listOf(MusicLayer("pad", 0f, fadeSeconds = 0f)),
        )
        director.registerSection(
            "combat",
            listOf(MusicLayer("drums", 0f, fadeSeconds = 0f), MusicLayer("bass", 0.3f, fadeSeconds = 0f)),
        )
        director.setIntensity(0.5f)
        director.requestSection("combat")
        repeat(50) { director.update(0.1f) } // > 1 bar at 60 bpm (4 s)
        assertEquals("combat", director.currentSection)
        assertTrue("drums" in director.activeLayerIds())
        assertTrue("bass" in director.activeLayerIds())
        val mixed =
            director.mixStems(
                mapOf(
                    "drums" to FloatArray(4) { 0.3f },
                    "bass" to FloatArray(4) { 0.2f },
                    "pad" to FloatArray(4) { 0.9f },
                ),
                frames = 4,
            )
        assertEquals(0.5f, mixed[0], 0.01f)
    }

    @Test
    public fun intensityHeuristic() {
        assertEquals(0f, AdaptiveMusicDirector.intensityFor(0, 1f, bossActive = false))
        assertTrue(AdaptiveMusicDirector.intensityFor(3, 1f, false) > 0.3f)
        assertTrue(AdaptiveMusicDirector.intensityFor(3, 0.2f, false) > 0.5f)
        assertTrue(AdaptiveMusicDirector.intensityFor(0, 1f, bossActive = true) >= 0.85f)
        assertTrue(AdaptiveMusicDirector.intensityFor(100, 0f, true) <= 1f)
    }

    @Test
    public fun gainEnvelopeAttackRelease() {
        val envelope = GainEnvelope(sampleRate = 1000, attackSeconds = 0.01f, releaseSeconds = 0.5f)
        repeat(100) { envelope.process(0f) }
        assertTrue(envelope.current < 0.05f)
        repeat(100) { envelope.process(1f) }
        // Release is slow: still well below 1 after 0.1 s.
        assertTrue(envelope.current in 0.05f..0.6f, "current ${envelope.current}")
        envelope.snapTo(0.25f)
        assertEquals(0.25f, envelope.current)
    }
}
