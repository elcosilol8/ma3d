package dev.ma3d.renderpbr

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Wave-9 streamer snapshots: residentGroups/sampleableGroups are the
 * contract the device VT system verifies its page table against.
 */
public class Wave9StreamerTest {
    private fun material(): VirtualMaterialDesc =
        VirtualMaterialDesc(
            materialId = 7,
            width = 1024,
            height = 1024,
            pageSize = 128,
            channels = listOf(MaterialChannel.ALBEDO, MaterialChannel.NORMAL),
        )

    @Test
    public fun pinnedGroupsAreSampleableImmediately() {
        val streamer =
            MaterialStreamer(
                atlasSlots = 64,
                settings = MaterialStreamingSettings(uploadLatencyFrames = 0),
            )
        streamer.registerMaterial(material())
        val pinned = streamer.pinCoarsestMips()
        assertTrue(pinned.isNotEmpty())
        assertEquals(pinned.size, streamer.sampleableGroups().size)
        assertEquals(pinned.size, streamer.residentGroups().size)
        for (group in streamer.sampleableGroups()) {
            assertTrue(
                group.state == GroupState.PINNED || group.state == GroupState.RESIDENT,
                "pinned group must be sampleable, state=${group.state}",
            )
            assertTrue(group.requiredComplete(material()))
            assertTrue(group.channelSlots.values.all { it >= 0 })
        }
    }

    @Test
    public fun feedbackGrowsResidentSetWithinBandwidth() {
        val streamer =
            MaterialStreamer(
                atlasSlots = 256,
                settings =
                    MaterialStreamingSettings(
                        uploadLatencyFrames = 0,
                        bandwidthBytesPerFrame = 1024L * 1024L,
                    ),
            )
        streamer.registerMaterial(material())
        streamer.pinCoarsestMips()
        val before = streamer.residentGroups().size
        val plan =
            streamer.planFrame(
                listOf(
                    MaterialFeedback(
                        materialId = 7,
                        mip = 1,
                        pageX = 3,
                        pageY = 2,
                        coveragePixels = 50000,
                    ),
                ),
            )
        assertTrue(plan.withinBandwidth, plan.describe())
        assertTrue(
            streamer.residentGroups().size >= before,
            "resident set must not shrink on feedback",
        )
        assertTrue(
            streamer.sampleableGroups().size <= streamer.residentGroups().size,
            "sampleable is a subset of resident",
        )
    }

    @Test
    public fun unknownMaterialFeedbackIsIgnoredNotFatal() {
        val streamer = MaterialStreamer(atlasSlots = 64)
        streamer.registerMaterial(material())
        streamer.pinCoarsestMips()
        val plan =
            streamer.planFrame(
                listOf(
                    MaterialFeedback(
                        materialId = 99,
                        mip = 0,
                        pageX = 0,
                        pageY = 0,
                        coveragePixels = 1000,
                    ),
                ),
            )
        assertTrue(plan.uploads.isEmpty(), plan.describe())
    }
}
