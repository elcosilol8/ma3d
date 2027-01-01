package dev.ma3d.content

import dev.ma3d.math.Quat
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

public class Wave6ContentTest {
    private fun assertNear(
        expected: Float,
        actual: Float,
        epsilon: Float = 1e-4f,
    ) {
        assertTrue(abs(expected - actual) <= epsilon, "expected $expected, got $actual")
    }

    @Test
    public fun mat4fInverseAndTrs() {
        val matrix = Mat4f.fromTrs(Vec3(1f, 2f, 3f), Quat(0f, 0f, 0f, 1f), Vec3(2f, 2f, 2f))
        val point = matrix.transformPoint(Vec3(1f, 0f, 0f))
        assertEquals(Vec3(3f, 2f, 3f), point)
        val roundTrip = matrix * matrix.inverse()
        assertTrue(roundTrip.approxEquals(Mat4f.identity(), 1e-4f))
        assertFailsWith<ImportException> { Mat4f(FloatArray(16)).inverse() }
    }

    @Test
    public fun base64RoundTrip() {
        val data = ByteArray(257) { (it * 31 % 256).toByte() }
        assertTrue(Base64Codec.decode(Base64Codec.encode(data)).contentEquals(data))
        assertEquals("TWFu", Base64Codec.encode("Man".encodeToByteArray()))
        assertFailsWith<ImportException> { Base64Codec.decode("not!base64") }
    }

    @Test
    public fun gltfRigSkinningAnimationAndMorphs() {
        // Two joints; joint 1 is translated +Y in bind pose. Inverse bind
        // matrices are identity and translate(0,-1,0). A clip rotates the
        // root 90 degrees around Z over one second.
        val buffer = buildRigBuffer()
        val json =
            """
            {"asset":{"version":"2.0"},
             "buffers":[{"byteLength":${buffer.size}}],
             "bufferViews":[
               {"buffer":0,"byteOffset":0,"byteLength":128},
               {"buffer":0,"byteOffset":128,"byteLength":8},
               {"buffer":0,"byteOffset":136,"byteLength":32}],
             "accessors":[
               {"bufferView":0,"componentType":5126,"count":2,"type":"MAT4"},
               {"bufferView":1,"componentType":5126,"count":2,"type":"SCALAR"},
               {"bufferView":2,"componentType":5126,"count":2,"type":"VEC4"}],
             "nodes":[
               {"name":"root","children":[1]},
               {"name":"tip","translation":[0,1,0]}],
             "skins":[{"joints":[0,1],"inverseBindMatrices":0}],
             "animations":[{"name":"swing","samplers":[{"input":1,"output":2,"interpolation":"LINEAR"}],
               "channels":[{"sampler":0,"target":{"node":0,"path":"rotation"}}]}],
             "scenes":[{"nodes":[0]}]}
            """.trimIndent()
        val scene = GltfRigLoader.load(json, glbBinary = buffer)
        assertEquals(2, scene.nodes.size)
        assertEquals(1, scene.skins.size)
        val clip = scene.clipNamed("swing")!!
        assertNear(1f, clip.duration)
        val bindJoints = scene.jointMatrices(scene.skins[0])
        // Bind pose skinning is identity for both joints.
        assertTrue(bindJoints[0].approxEquals(Mat4f.identity()))
        assertTrue(bindJoints[1].approxEquals(Mat4f.identity()))
        val pose = GltfRigEvaluator.samplePose(clip, 1f)
        val posedJoints = scene.jointMatrices(scene.skins[0], pose)
        val skinned =
            GltfRigEvaluator.skinPositions(
                positions = floatArrayOf(0f, 1f, 0f),
                joints = intArrayOf(1, 0, 0, 0),
                weights = floatArrayOf(1f, 0f, 0f, 0f),
                jointMatrices = posedJoints,
            )
        // Rotating +90 deg around Z maps (0,1,0) to (-1,0,0).
        assertNear(-1f, skinned[0], 1e-3f)
        assertNear(0f, skinned[1], 1e-3f)
        val morphed =
            GltfRigEvaluator.applyMorphs(
                floatArrayOf(0f, 0f, 0f),
                listOf(floatArrayOf(1f, 2f, 3f)),
                floatArrayOf(0.5f),
            )
        assertEquals(0.5f, morphed[0])
        assertEquals(1.5f, morphed[2])
        assertTrue(GltfRigEvaluator.peakJointTravel(scene, clip) > 0.5f)
    }

    private fun buildRigBuffer(): ByteArray {
        val floats = FloatArray(44)
        // Inverse bind 0: identity. Inverse bind 1: translate(0,-1,0).
        floats[0] = 1f
        floats[5] = 1f
        floats[10] = 1f
        floats[15] = 1f
        floats[16] = 1f
        floats[21] = 1f
        floats[26] = 1f
        floats[31] = 1f
        floats[16 + 13] = -1f
        // Times 0, 1.
        floats[32] = 0f
        floats[33] = 1f
        // Rotations: identity, then 90 deg around Z.
        floats[34 + 3] = 1f
        val half = sin(kotlin.math.PI / 4).toFloat()
        floats[38 + 2] = half
        floats[38 + 3] = half
        val out = ByteArray(floats.size * 4)
        for ((index, value) in floats.withIndex()) {
            val bits = value.toRawBits()
            for (i in 0 until 4) out[index * 4 + i] = (bits ushr (i * 8)).toByte()
        }
        return out
    }

    @Test
    public fun cubicSplineSamplerHitsKeys() {
        val sampler =
            GltfRigSampler(
                times = floatArrayOf(0f, 1f),
                values =
                    floatArrayOf(
                        0f,
                        0f,
                        0f, // in, value, out for key 0 (scalar)
                        0f,
                        10f,
                        0f,
                    ),
                components = 1,
                interpolation = GltfInterpolation.CUBICSPLINE,
            )
        assertNear(0f, sampler.sample(0f)[0])
        assertNear(10f, sampler.sample(1f)[0])
        assertNear(5f, sampler.sample(0.5f)[0], 1e-3f)
    }

    @Test
    public fun oggRoundTripAndVorbisHeaders() {
        val seed = ImporterFuzzTargets.oggSeed()
        val streams = OggContainer.parseStreams(seed)
        assertEquals(1, streams.size)
        assertEquals(3, streams[0].packets.size)
        val vorbis = VorbisHeaders.parse(seed)
        assertEquals(2, vorbis.identification.channels)
        assertEquals(44100, vorbis.identification.sampleRate)
        assertEquals(256, vorbis.identification.blockSize0)
        assertEquals(2048, vorbis.identification.blockSize1)
        // Corrupting a payload byte breaks the page CRC.
        val corrupted = seed.copyOf()
        corrupted[corrupted.size - 1] = (corrupted[corrupted.size - 1] + 1).toByte()
        assertFailsWith<ImportException> { OggContainer.parsePages(corrupted) }
        // Large packet spans segments and pages.
        val big = ByteArray(70_000) { (it % 251).toByte() }
        val written = OggContainer.writeStream(42, listOf(big, byteArrayOf(1, 2, 3)), maxSegmentsPerPage = 10)
        val reparsed = OggContainer.parseStreams(written)
        assertTrue(reparsed[0].packets[0].contentEquals(big))
        assertTrue(reparsed[0].packets[1].contentEquals(byteArrayOf(1, 2, 3)))
    }

    @Test
    public fun adpcmAndG711RoundTrips() {
        val samples = ShortArray(4410) { (sin(it * 0.05) * 20000).toInt().toShort() }
        val decoded = ImaAdpcm.decode(ImaAdpcm.encode(samples), samples.size)
        var error = 0.0
        for (i in samples.indices) error += abs(samples[i] - decoded[i])
        assertTrue(error / samples.size < 800.0, "ADPCM mean error too high: ${error / samples.size}")
        val mu = G711.decodeMuLaw(G711.encodeMuLaw(samples))
        val aLaw = G711.decodeALaw(G711.encodeALaw(samples))
        assertTrue(mu.indices.all { abs(mu[it] - samples[it]) < 2000 })
        assertTrue(aLaw.indices.all { abs(aLaw[it] - samples[it]) < 2000 })
        assertEquals(0, G711.muLawDecode(0xFF))
    }

    @Test
    public fun pcmDspOperations() {
        val sine = PcmAudio.sine(44100, 2, 44100, 440.0, 0.5f)
        assertNear(0.5f, sine.peak(), 0.01f)
        val mono = sine.downmixToMono()
        assertEquals(1, mono.channels)
        val resampled = mono.resample(22050)
        assertEquals(22050, resampled.sampleRate)
        assertTrue(abs(resampled.frameCount - 22050) <= 2)
        assertNear(0.5f, resampled.peak(), 0.05f)
        val dominant = AudioSpectrum.dominantFrequency(mono.channel(0), 44100)
        assertTrue(abs(dominant - 440.0) < 5.0, "dominant frequency $dominant")
        val padded =
            PcmAudio(44100, 1, FloatArray(1000) + mono.samples.copyOf(1000) + FloatArray(1000))
        assertTrue(padded.trimSilence(0.001f).frameCount in 998..1000)
        val loopable = mono.sliceFrames(0, 4096).makeLoopable(512)
        assertEquals(4096 - 512, loopable.frameCount)
        val dithered = mono.toInt16Dithered(seed = 7)
        assertEquals(mono.frameCount, dithered.size)
        assertTrue(dithered.contentEquals(mono.toInt16Dithered(seed = 7)))
        val dc = PcmAudio(44100, 1, FloatArray(100) { 0.25f }).removeDc()
        assertNear(0f, dc.peak(), 1e-6f)
    }

    @Test
    public fun ktx2RoundTripWithMipsAndMetadata() {
        val texture = TextureData(16, 8, ByteArray(16 * 8 * 4) { (it * 7 % 256).toByte() })
        val bytes =
            Ktx2Codec.writeTexture(
                texture,
                srgb = true,
                supercompression = Ktx2Supercompression.ZLIB,
                keyValues = mapOf("KTXorientation" to "rd"),
            )
        val image = Ktx2Codec.read(bytes)
        assertEquals(Ktx2Format.R8G8B8A8_SRGB, image.format)
        assertEquals(16, image.width)
        assertEquals(5, image.levelCount)
        assertEquals("rd", image.keyValues["KTXorientation"])
        assertTrue(image.toTextureData().rgba.contentEquals(texture.rgba))
        assertFailsWith<ImportException> { Ktx2Codec.read(byteArrayOf(1, 2, 3)) }
        val bc = BcCodec.encode(texture, BlockFormat.BC3)
        val bcBytes =
            Ktx2Codec.write(Ktx2Format.BC3_SRGB, 16, 8, listOf(bc.data))
        assertEquals(Ktx2Format.BC3_SRGB, Ktx2Codec.read(bcBytes).format)
    }

    @Test
    public fun halfFloatAndExrRoundTrip() {
        assertEquals(1.0f, HalfFloat.toFloat(HalfFloat.fromFloat(1.0f)))
        assertEquals(0x3C00, HalfFloat.fromFloat(1.0f))
        assertNear(0.3333f, HalfFloat.toFloat(HalfFloat.fromFloat(0.3333f)), 0.001f)
        assertEquals(Float.POSITIVE_INFINITY, HalfFloat.toFloat(HalfFloat.fromFloat(Float.POSITIVE_INFINITY)))
        val red = FloatArray(64 * 32) { it / 2048f }
        val green = FloatArray(64 * 32) { 0.5f }
        val blue = FloatArray(64 * 32) { 2.0f }
        for (compression in listOf(ExrCompression.NONE, ExrCompression.ZIP, ExrCompression.RLE)) {
            val bytes = ExrCodec.write(64, 32, mapOf("R" to red, "G" to green, "B" to blue), compression)
            val image = ExrCodec.read(bytes)
            assertEquals(64, image.width)
            assertEquals(32, image.height)
            assertNear(red[100], image.channel("R")[100], 0.001f)
            assertNear(2.0f, image.channel("B")[0], 0.001f)
            assertEquals(64, image.toHdrImage().width)
        }
        assertFailsWith<ImportException> { ExrCodec.read(byteArrayOf(9, 9, 9)) }
    }

    @Test
    public fun msdfSquareGlyphCoverage() {
        val outline =
            GlyphOutline(
                contours =
                    listOf(
                        listOf(
                            GlyphPoint(Vec2(100f, 0f), true),
                            GlyphPoint(Vec2(900f, 0f), true),
                            GlyphPoint(Vec2(900f, 700f), true),
                            GlyphPoint(Vec2(100f, 700f), true),
                        ),
                    ),
                advanceWidth = 1000,
                leftSideBearing = 100,
            )
        val glyph = MsdfGenerator.renderGlyph(outline, 'H'.code, scale = 0.05f, pixelRange = 4f)
        assertTrue(glyph.width > 40 && glyph.height > 35)
        val centerCoverage = MsdfGenerator.coverageAt(glyph, glyph.width / 2, glyph.height / 2)
        val cornerCoverage = MsdfGenerator.coverageAt(glyph, 0, 0)
        assertTrue(centerCoverage > 0.9f, "center coverage $centerCoverage")
        assertTrue(cornerCoverage < 0.1f, "corner coverage $cornerCoverage")
        val segments = MsdfGenerator.colorEdges(outline.flatten())
        assertEquals(4, segments.size)
        assertTrue(segments.map { it.color }.distinct().size >= 3)
    }

    @Test
    public fun textureCookOps() {
        val checker =
            TextureData(
                2,
                2,
                byteArrayOf(
                    0,
                    0,
                    0,
                    -1,
                    -1,
                    -1,
                    -1,
                    -1,
                    -1,
                    -1,
                    -1,
                    -1,
                    0,
                    0,
                    0,
                    -1,
                ),
            )
        val gammaMip = TextureCookOps.downsampleGamma(checker, srgb = true)
        // Linear average of black/white encodes back brighter than 128.
        val value = gammaMip.rgba[0].toInt() and 0xFF
        assertTrue(value > 170, "gamma mip value $value should be ~188")
        val sprite =
            TextureData(
                3,
                1,
                byteArrayOf(255.toByte(), 0, 0, -1, 0, 0, 0, 0, 0, 0, 0, 0),
            )
        val dilated = TextureCookOps.dilate(sprite)
        assertEquals(255.toByte(), dilated.rgba[4])
        assertEquals(0.toByte(), dilated.rgba[7])
        val flat = TextureData(4, 4, ByteArray(64) { 128.toByte() })
        val normal = TextureCookOps.heightToNormal(flat)
        assertTrue(abs((normal.rgba[2].toInt() and 0xFF) - 255) <= 1)
        val packed =
            SkylinePacker(64, padding = 1).pack(
                listOf(AtlasRect("a", 30, 20), AtlasRect("b", 30, 20), AtlasRect("c", 60, 10)),
            )
        assertEquals(3, packed.placements.size)
        assertTrue(packed.occupancy() > 0.3f)
        val tileable =
            TextureCookOps.makeTileable(
                TextureData(16, 16, ByteArray(16 * 16 * 4) { (it * 37 % 256).toByte() }),
                blendWidth = 4,
            )
        assertTrue(TextureCookOps.seamError(tileable) < 0.2f)
    }

    @Test
    public fun importerFuzzingFindsNoCrashes() {
        for ((name, target) in ImporterFuzzTargets.all()) {
            val (seeds, importer) = target
            val report = ImporterFuzzer.fuzz(name, seeds, iterations = 200, seed = 1234, importer = importer)
            assertTrue(report.clean, "$name crashed: ${report.crashes.firstOrNull()}")
            assertEquals(200, report.accepted + report.rejectedCleanly)
        }
    }

    @Test
    public fun fuzzMinimizerShrinksCrashingInput() {
        val input = ByteArray(200) { 65 }
        input[100] = 0x7F
        val minimized =
            ImporterFuzzer.minimize(input) { candidate -> candidate.any { it.toInt() == 0x7F } }
        assertEquals(1, minimized.size)
        assertEquals(0x7F.toByte(), minimized[0])
    }
}
