package dev.ma3d.animation

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FacialTimelineIkTest {
    @Test
    fun `facial expressions blend add and clamp`() {
        val happy = FacialPose.happy(1f)
        assertEquals(1f, happy[Blendshape.MOUTH_SMILE_LEFT], 1e-6f)
        val angry = FacialPose.angry(1f)
        val blended = happy.blend(angry, 0.5f)
        assertEquals(0.5f, blended[Blendshape.MOUTH_SMILE_LEFT], 1e-5f)
        assertEquals(0.5f, blended[Blendshape.BROW_DOWN_LEFT], 1e-5f)
        val withBlink = happy.add(FacialPose.blink(1f))
        assertEquals(1f, withBlink[Blendshape.EYE_BLINK_LEFT], 1e-6f)
        assertEquals(1f, withBlink[Blendshape.MOUTH_SMILE_LEFT], 1e-6f)
        val overdriven = happy.add(happy)
        assertEquals(1f, overdriven[Blendshape.MOUTH_SMILE_LEFT], 1e-6f, "weights clamp to 1")
        assertEquals(0.5f, happy.scaled(0.5f)[Blendshape.MOUTH_SMILE_LEFT], 1e-6f)
        assertTrue(FacialPose.sad()[Blendshape.BROW_INNER_UP] > 0f)
        assertTrue(FacialPose.surprised()[Blendshape.JAW_OPEN] > 0f)
    }

    @Test
    fun `lip sync poses follow viseme timeline with coarticulation`() {
        val lipSync =
            LipSync(
                listOf(
                    VisemeKey(0f, Viseme.SILENCE),
                    VisemeKey(0.2f, Viseme.AA),
                    VisemeKey(0.4f, Viseme.PP),
                    VisemeKey(0.6f, Viseme.EE),
                    VisemeKey(0.8f, Viseme.SILENCE),
                ),
            )
        val open = lipSync.poseAt(0.2f)
        assertTrue(open[Blendshape.JAW_OPEN] > 0.5f, "AA opens jaw: ${open[Blendshape.JAW_OPEN]}")
        val closed = lipSync.poseAt(0.4f)
        assertTrue(closed[Blendshape.MOUTH_CLOSE] > 0.5f)
        assertTrue(closed[Blendshape.JAW_OPEN] < open[Blendshape.JAW_OPEN])
        val smile = lipSync.poseAt(0.6f)
        assertTrue(smile[Blendshape.MOUTH_SMILE_LEFT] > 0.3f)
        val silence = lipSync.poseAt(2f)
        assertEquals(0f, silence[Blendshape.JAW_OPEN], 1e-6f)
        assertEquals(Viseme.PP, LipSync.visemeForPhoneme("m"))
        assertEquals(Viseme.AA, LipSync.visemeForPhoneme("aa"))
        assertEquals(Viseme.SILENCE, LipSync.visemeForPhoneme("xyz"))
    }

    @Test
    fun `eye animator blinks periodically and deterministically`() {
        val eyes = EyeAnimator(blinkIntervalSeconds = 2f, blinkDurationSeconds = 0.2f)
        var maxBlink = 0f
        var blinkCount = 0
        var wasBlinking = false
        repeat(600) {
            val pose = eyes.update(1f / 60f) { 0.5f }
            val blink = pose[Blendshape.EYE_BLINK_LEFT]
            maxBlink = maxOf(maxBlink, blink)
            val blinking = blink > 0.5f
            if (blinking && !wasBlinking) blinkCount++
            wasBlinking = blinking
        }
        assertTrue(maxBlink > 0.9f, "full blink expected, max=$maxBlink")
        assertTrue(blinkCount in 2..6, "blink count over 10s: $blinkCount")
        eyes.forceBlink()
        val forced = eyes.update(0.1f) { 0.5f }
        assertTrue(forced[Blendshape.EYE_BLINK_LEFT] > 0.5f)
    }

    @Test
    fun `cinematic timeline plays clips markers fades and finishes`() {
        val timeline =
            CinematicTimeline(
                clips =
                    listOf(
                        TimelineClip("intro", TimelineTrackKind.ANIMATION, 0f, 3f, "walk_in", blendInSeconds = 0.5f),
                        TimelineClip("cam1", TimelineTrackKind.CAMERA, 0f, 2f, "wide_shot"),
                        TimelineClip("cam2", TimelineTrackKind.CAMERA, 2f, 2f, "close_up", blendInSeconds = 0.5f),
                        TimelineClip("boom", TimelineTrackKind.EVENT, 2.5f, 0.1f, "explosion"),
                        TimelineClip("fadeout", TimelineTrackKind.FADE, 3.5f, 0.5f, "black"),
                        TimelineClip("music", TimelineTrackKind.AUDIO, 0f, 4f, "theme"),
                    ),
                markers = mapOf("dialogue_start" to 1f),
            )
        assertEquals(4f, timeline.durationSeconds, 1e-6f)
        val events = mutableListOf<TimelineEvent>()
        timeline.play()
        repeat(300) { events += timeline.update(1f / 60f) }
        assertTrue(timeline.isFinished)
        assertTrue(events.any { it is TimelineEvent.ClipStarted && it.clip.id == "cam2" })
        assertTrue(events.any { it is TimelineEvent.ClipEnded && it.clip.id == "cam1" })
        assertTrue(events.any { it is TimelineEvent.MarkerReached && it.name == "explosion" })
        assertTrue(events.any { it is TimelineEvent.MarkerReached && it.name == "dialogue_start" })
        assertTrue(events.any { it is TimelineEvent.Finished && !it.skipped })
        // Scrubbing re-derives state without replaying events.
        timeline.seek(2.25f)
        assertEquals(1, timeline.activeClips(TimelineTrackKind.CAMERA).size)
        assertEquals("cam2", timeline.activeClips(TimelineTrackKind.CAMERA)[0].id)
        assertEquals(0f, timeline.fadeAmount(), 1e-6f)
        timeline.seek(3.75f)
        assertEquals(0.5f, timeline.fadeAmount(), 0.05f)
        val animation = timeline.animationState()
        assertEquals(null, animation, "animation clip ended at 3s")
        timeline.seek(1f)
        assertNotNull(timeline.animationState())
        assertEquals(1f, timeline.animationState()!!.second, 1e-5f)
        val skipped = timeline.skip()
        assertTrue(skipped.any { it is TimelineEvent.Finished && it.skipped })
        assertTrue(timeline.isFinished)
    }

    @Test
    fun `multi effector ik reaches both hand targets`() {
        val leftChain = listOf(Vec3(-0.2f, 1.4f, 0f), Vec3(-0.5f, 1.1f, 0f), Vec3(-0.7f, 0.8f, 0f))
        val rightChain = listOf(Vec3(0.2f, 1.4f, 0f), Vec3(0.5f, 1.1f, 0f), Vec3(0.7f, 0.8f, 0f))
        val result =
            MultiEffectorIk.solve(
                listOf(
                    IkEffector("handL", leftChain, Vec3(-0.4f, 1.2f, -0.4f), priority = 1),
                    IkEffector("handR", rightChain, Vec3(0.4f, 1.0f, -0.5f), priority = 0),
                ),
            )
        assertTrue(result.errors.getValue("handL") < 0.02f, "left error ${result.errors["handL"]}")
        assertTrue(result.errors.getValue("handR") < 0.02f, "right error ${result.errors["handR"]}")
        // Segment lengths preserved.
        val solvedLeft = result.chains.getValue("handL")
        assertEquals(
            leftChain[0].distanceTo(leftChain[1]),
            solvedLeft[0].distanceTo(solvedLeft[1]),
            1e-4f,
        )
        assertEquals(leftChain[0], solvedLeft[0], "root stays fixed")
    }

    @Test
    fun `pelvis adjustment lowers root when legs cannot reach`() {
        val pelvis = Vec3(0f, 1.0f, 0f)
        val reachable = MultiEffectorIk.pelvisAdjustment(pelvis, Vec3(-0.15f, 0f, 0f), Vec3(0.15f, 0f, 0f), legLength = 1.1f)
        assertEquals(pelvis, reachable)
        val stretched = MultiEffectorIk.pelvisAdjustment(pelvis, Vec3(-0.15f, -0.3f, 0f), Vec3(0.15f, 0f, 0f), legLength = 1.0f)
        assertTrue(stretched.y < pelvis.y)
        val clamped =
            MultiEffectorIk.pelvisAdjustment(
                pelvis,
                Vec3(0f, -5f, 0f),
                Vec3(0.15f, 0f, 0f),
                legLength = 1f,
                maxDrop = 0.4f,
            )
        assertEquals(0.6f, clamped.y, 1e-6f)
    }

    @Test
    fun `two bone ik with pole bends toward pole`() {
        val root = Vec3(0f, 1f, 0f)
        val target = Vec3(0f, 0.1f, 0f)
        val poleForward = Vec3(0f, 0.5f, -1f)
        val joints = MultiEffectorIk.twoBoneWithPole(root, target, upperLength = 0.5f, lowerLength = 0.5f, pole = poleForward)
        assertEquals(3, joints.size)
        assertEquals(root, joints[0])
        assertTrue(joints[2].distanceTo(target) < 0.05f)
        assertTrue(joints[1].z < -0.1f, "knee bends toward pole: ${joints[1]}")
        assertEquals(0.5f, joints[0].distanceTo(joints[1]), 1e-4f)
        assertEquals(0.5f, joints[1].distanceTo(joints[2]), 1e-4f)
        // Unreachable target stretches but does not break lengths.
        val far = MultiEffectorIk.twoBoneWithPole(root, Vec3(0f, -3f, 0f), 0.5f, 0.5f, poleForward)
        assertEquals(0.5f, far[0].distanceTo(far[1]), 1e-4f)
        assertTrue(far[2].y > -0.1f)
    }

    @Test
    fun `look at chain splits rotation and clamps angle`() {
        val (neck, head) =
            MultiEffectorIk.lookAtChain(
                headPosition = Vec3(0f, 1.6f, 0f),
                target = Vec3(2f, 1.6f, -2f),
                currentForward = Vec3.FORWARD,
                maxAngleRadians = 1.2f,
                neckShare = 0.4f,
            )
        val combined = (neck * head).normalized()
        val turned = combined.rotate(Vec3.FORWARD)
        assertTrue(turned.x > 0.3f, "head turns toward target: $turned")
        // Behind target clamps instead of spinning 180 degrees.
        val (neckBehind, headBehind) =
            MultiEffectorIk.lookAtChain(
                Vec3(0f, 1.6f, 0f),
                Vec3(0f, 1.6f, 5f),
                Vec3.FORWARD,
                maxAngleRadians = 1f,
            )
        val behindTurned = (neckBehind * headBehind).normalized().rotate(Vec3.FORWARD)
        assertTrue(abs(behindTurned.z) < 0.99f || behindTurned.x != 0f)
        assertEquals(0f, MultiEffectorIk.yawDegrees(Vec3.FORWARD), 1e-4f)
        assertFalse(MultiEffectorIk.needsTurnInPlace(Vec3.FORWARD, Vec3.FORWARD))
    }

    @Test
    fun turnInPlaceDetection() {
        assertFalse(MultiEffectorIk.needsTurnInPlace(Vec3.FORWARD, Vec3(0.1f, 0f, -1f)))
        assertTrue(MultiEffectorIk.needsTurnInPlace(Vec3.FORWARD, Vec3(0f, 0f, 1f)))
    }
}
