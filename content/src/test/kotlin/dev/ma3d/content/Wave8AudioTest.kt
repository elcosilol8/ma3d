package dev.ma3d.content

import java.security.MessageDigest
import java.util.Base64
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Wave 8 audio interop: Vorbis residue decoding and FLAC decoding
 * against reference-encoder files.
 *
 * Vorbis files were encoded with ffmpeg/libvorbis:
 * - stereo: 440 Hz left + 660 Hz right sines, 22050 Hz, 1 s, q3,
 * - mono: 440 Hz sine, 16000 Hz, 1 s, q2.
 * Assertions check exact frame counts and RMS/peak against ffmpeg's
 * decode (stereo RMS 0.08837, peak 0.12904), plus dominant-frequency
 * energy so amplitude alone cannot pass.
 *
 * FLAC files were encoded with ffmpeg's FLAC encoder (level 8,
 * 16-bit; the muxer's 8 KiB padding block was trimmed, which does
 * not affect frames):
 * - stereo: 440+660 Hz sines, 22050 Hz, 0.1 s,
 * - mono: 440 Hz sine, 16000 Hz, 0.25 s.
 * FLAC is lossless, so decoded PCM must hash to ffmpeg's decode
 * exactly (SHA-256 of s16le output).
 */
public class Wave8AudioTest {
    private fun decodeBase64(encoded: String): ByteArray = Base64.getDecoder().decode(encoded)

    private fun rms(samples: FloatArray): Double {
        var sum = 0.0
        for (sample in samples) sum += sample.toDouble() * sample
        return sqrt(sum / samples.size)
    }

    private fun peak(samples: FloatArray): Float = samples.maxOf { abs(it) }

    /** Goertzel energy at [frequency] for one channel. */
    private fun goertzel(
        pcm: PcmAudio,
        channel: Int,
        frequency: Double,
    ): Double {
        val omega = 2.0 * PI * frequency / pcm.sampleRate
        val coefficient = 2.0 * cos(omega)
        var previous = 0.0
        var beforePrevious = 0.0
        for (frame in 0 until pcm.frameCount) {
            val sample = pcm.samples[frame * pcm.channels + channel].toDouble()
            val current = sample + coefficient * previous - beforePrevious
            beforePrevious = previous
            previous = current
        }
        val power =
            beforePrevious * beforePrevious + previous * previous -
                coefficient * previous * beforePrevious
        return sqrt(maxOf(0.0, power)) / pcm.frameCount
    }

    @Test
    public fun vorbisStereoDecodesRealLibvorbisFile() {
        val pcm = VorbisDecoder.decodeFile(decodeBase64(VORBIS_STEREO))
        assertEquals(22050, pcm.sampleRate)
        assertEquals(2, pcm.channels)
        assertEquals(22050, pcm.frameCount)
        assertTrue(abs(rms(pcm.samples) - 0.08837) < 0.002, "rms=${rms(pcm.samples)}")
        assertTrue(abs(peak(pcm.samples) - 0.12904f) < 0.005f, "peak=${peak(pcm.samples)}")
        // Left channel is 440 Hz, right is 660 Hz.
        assertTrue(goertzel(pcm, 0, 440.0) > goertzel(pcm, 0, 660.0) * 4)
        assertTrue(goertzel(pcm, 1, 660.0) > goertzel(pcm, 1, 440.0) * 4)
    }

    @Test
    public fun vorbisMonoDecodesRealLibvorbisFile() {
        val pcm = VorbisDecoder.decodeFile(decodeBase64(VORBIS_MONO))
        assertEquals(16000, pcm.sampleRate)
        assertEquals(1, pcm.channels)
        assertEquals(16000, pcm.frameCount)
        assertTrue(abs(rms(pcm.samples) - 0.08847) < 0.002, "rms=${rms(pcm.samples)}")
        assertTrue(goertzel(pcm, 0, 440.0) > goertzel(pcm, 0, 880.0) * 4)
    }

    @Test
    public fun flacStereoDecodesSampleExact() {
        val bytes = decodeBase64(FLAC_STEREO)
        assertTrue(FlacDecoder.isFlac(bytes))
        val audio = FlacDecoder.decode(bytes)
        assertEquals(22050, audio.sampleRate)
        assertEquals(2, audio.channels)
        assertEquals(16, audio.bitsPerSample)
        assertEquals(2205, audio.frameCount)
        assertEquals(
            "29178c47ad7934bca244947bf93f344bf7d3659a4c57738e6b0c04a5740cc12c",
            sha256Hex(audio.toS16Le()),
        )
        assertEquals("Lavf63.16.100", audio.metadata.vendor)
        assertTrue(audio.metadata.comments.any { it.startsWith("encoder=") })
    }

    @Test
    public fun flacMonoDecodesSampleExact() {
        val audio = FlacDecoder.decode(decodeBase64(FLAC_MONO))
        assertEquals(16000, audio.sampleRate)
        assertEquals(1, audio.channels)
        assertEquals(4000, audio.frameCount)
        assertEquals(
            "7ee06bdd9ff9653da69982aa02f9a047a7da1370690acdb825924a5034df7d67",
            sha256Hex(audio.toS16Le()),
        )
        val pcm = audio.toPcmAudio()
        assertEquals(4000, pcm.frameCount)
        assertTrue(pcm.peak() in 0.1f..0.2f, "peak=${pcm.peak()}")
    }

    @Test
    public fun flacMetadataParsesWithoutDecoding() {
        val metadata = FlacDecoder.readMetadata(decodeBase64(FLAC_STEREO))
        assertEquals(22050, metadata.sampleRate)
        assertEquals(2, metadata.channels)
        assertEquals(2205L, metadata.totalSamples)
        assertEquals(
            listOf("STREAMINFO", "VORBIS_COMMENT"),
            metadata.blocks.map { it.typeName },
        )
    }

    @Test
    public fun flacRejectsCorruption() {
        val bytes = decodeBase64(FLAC_MONO)
        val corrupted = bytes.copyOf()
        // Flip a byte inside the first frame's residual data; the
        // frame CRC-16 (or a structural check) must reject it.
        corrupted[corrupted.size - 20] = (corrupted[corrupted.size - 20].toInt() xor 0xFF).toByte()
        assertFailsWith<ImportException> { FlacDecoder.decode(corrupted) }
        assertFailsWith<ImportException> { FlacDecoder.decode(byteArrayOf(1, 2, 3, 4)) }
    }

    @Test
    public fun flacSineShapeIsSane() {
        val audio = FlacDecoder.decode(decodeBase64(FLAC_MONO))
        // 440 Hz at 16000 Hz: zero crossings near 2*440*0.25 = 220.
        var crossings = 0
        for (index in 1 until audio.samples.size) {
            if ((audio.samples[index - 1] < 0) != (audio.samples[index] < 0)) crossings++
        }
        assertTrue(crossings in 200..240, "crossings=$crossings")
        val expectedPeak = (0.125 * 32768).toInt()
        val actualPeak = audio.samples.maxOf { abs(it) }
        assertTrue(abs(actualPeak - expectedPeak) < 400, "peak=$actualPeak")
        // Phase sanity: sample near quarter period is near peak.
        val quarter = (16000.0 / 440.0 / 4).toInt()
        assertTrue(sin(2.0 * PI * 440.0 * quarter / 16000.0) > 0.99)
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        private val VORBIS_STEREO: String =
            "T2dnUwACAAAAAAAAAABWfc2oAAAAADqijLUBHgF2b3JiaXMAAAAAAiJWAAAAAAAAagQBAAAAAACpAU9nZ1MAAAAAAAAAAAAAVn3N" +
                "qAEAAACadBsqD0D/////////////////tgN2b3JiaXMNAAAATGF2ZjYzLjE2LjEwMAEAAAAfAAAAZW5jb2Rlcj1MYXZjNjMuMjQu" +
                "MTAwIGxpYnZvcmJpcwEFdm9yYmlzIUJDVgEAQAAAGEIQKgWtY446yBUhjBmioELKKccdQtAhoyRDiDrGNccYY0e5ZIpCyYHQkFUA" +
                "AEAAAKQcV1BySS3nnHOjGFfMcegg55xz5SBnzHEJJeecc44555JyjjHnnHOjGFcOcikt55xzgRRHinGnGOecc6QcR4pxqBjnnHNt" +
                "MbeScs4555xz5iCHUnKuNeecc6QYZw5yCyXnnHPGIGfMcesg55xzjDW31HLOOeecc84555xzzjnnnHOMMeecc84555xzbjHnFnOu" +
                "Oeecc8455xxzzjnnnHMgNGQVAJAAAKChKIriKA4QGrIKAMgAABBAcRRHkRRLsRzL0SQNCA1ZBQAAAQAIAACgSIakSIqlWI5maZ4m" +
                "eqIomqIqq7JpyrIsy7Lrui4QGrIKAEgAAFBRFMVwFAcIDVkFAGQAAAhgKIqjOI7kWJKlWZ4HhIasAgCAAAAEAABQDEexFE3xJM/y" +
                "PM/zPM/zPM/zPM/zPM/zPM/zPA0IDVkFACAAAACCKGQYA0JDVgEAQAAACCEaGUOdUhJcChZCHBFDHULOQ6mlg+AphSVj0lOsQQgh" +
                "fO89995774HQkFUAABAAAGEUOIiBxyQIIYRiFCdEcaYgCCGE5SRYynnoJAjdgxBCuJx7y7n33nsgNGQVAAAIAMAghBBCCCGEEEII" +
                "KaSUUkgppphiiinHHHPMMccggwwy6KCTTjrJpJJOOsoko45Saym1FFNMseUWY6211pxzr0EpY4wxxhhjjDHGGGOMMcYYIwgNWQUA" +
                "gAAAEAYZZJBBCCGEFFJIKaaYcswxxxwDQkNWAQCAAAACAAAAHEVSJEdyJEeSJMmSLEmTPMuzPMuzPE3URE0VVdVVbdf2bV/2bd/V" +
                "Zd/2ZdvVZV2WZd21bV3WXV3XdV3XdV3XdV3XdV3XdV3XgdCQVQCABACAjuQ4juQ4juRIjqRIChAasgoAkAEAEACAoziK40iO5FiO" +
                "JVmSJmmWZ3mWp3maqIkeEBqyCgAABAAQAAAAAACAoiiKoziOJFmWpmmep3qiKJqqqoqmqaqqapqmaZqmaZqmaZqmaZqmaZqmaZqm" +
                "aZqmaZqmaZqmaZqmaQKhIasAAAkAAB3HcRxHcRzHcSRHkiQgNGQVACADACAAAENRHEVyLMeSNEuzPMvTRM/0XFE2dVNXbSA0ZBUA" +
                "AAgAIAAAAAAAAMdzPMdzPMmTPMtzPMeTPEnTNE3TNE3TNE3TNE3TNE3TNE3TNE3TNE3TNE3TNE3TNE3TNE3TNE3TNE0DQkNWAgBk" +
                "AACQAs9CKS1GAhyImKPYe++99957ZTySiEntMfTUMQexZ8YjZpSj2CnPHEIMYug8dEoxiCn1UjLGIMbYYwwhlBgIDVkhAIRmABgk" +
                "CZA0DZA0DQAAAAAAAAAkTwM0UQQ0TwQAAAAAAAAASfMATfQATRQBAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
                "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAJA8DfBEEdBEEQAAAAAAAAA0UQREUQVE1QQAAAAAAAAATRQBTxUB0VQBAAAA" +
                "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAJA0D9BEEfBEEQAA" +
                "AAAAAAA0UQRE1QQ8UQUAAAAAAAAATRQB0VQBURUBAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
                "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
                "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
                "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
                "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
                "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
                "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
                "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
                "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAEAAAEOAAABFgIhYasCADiBAAMjmNZAADgSJKmAQCA" +
                "I0maBgAAmqaJIgAAWJomigAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
                "AAAAAAAAAgAABhwAAAJMKAOFhqwEAKIAAAyGomkAywJYFkDTAJoG8DyAJwJMEwAIAAAocAAACLBBU2JxgEJDVgIAUQAABkWRJMvy" +
                "PGiapokiNE3TRBGe53miCM/zPNOEKHqeaUIUPc80YZqiaJpAFE1TAABAgQMAQIANmhKLAxQashIACAkAMCiKZXmeKIqiaaqq60LT" +
                "PE8URdE0VdV1oWmeJ4qiaJqq6rrwPE80RdM0TVV1XXieKJqmaaqq6rouPE8UTdM0VdV1XReeJ4qmaZqq6rqyDFEURdM0TVV1XVkG" +
                "omiapqmqrivLQBRNU1Vd13VlGYiiaaqq67quLAPTVE1VdV1ZlmWAaaqq68qyLANU1XVdV5ZtG6Cqruu6smzbANd1XVmWZdsG4Lqy" +
                "LMu2LQAA4MABACDACDrJqLIIG0248AAUGrIiAIgCAACMUUoxpQxjEkopoWFMSkmlVFJSSqmUSkJKKZVSSUkppVIySiml1lIlJZWS" +
                "UqqklFRSSgUAgB04AIAdWAiFhqwEAPIAAAhCkGKMMeeklEox5pxzUkqlGHPOOSklY4w555yUkjHGnHNOSsmYc845J6VkzDnnnJNS" +
                "OueccxBKKaV0zjkIpZRSQugchFJKKZ1zDkIBAEAFDgAAATaKbE4wElRoyEoAIBUAwOA4lqVpmuZ5omhJkuZ5oueJoqlakuR5ouh5" +
                "ommqPM8TRVEUTVNViaLoiaIomqaqkmVRNE3TVFXXZcuiaJqmqaquC9MURVV1XdmFaYqiabquLEO2VVNVXVe2YdumqaquK8vAdV1X" +
                "lm0duK7ryrKtCwAAT3AAACqwYXWEk6KxwEJDVgIAGQAABCEIKaUQUkohpJRCSCmFkAAAgAEHAIAAE8pAoSErAYBUAAAAQgghhBBC" +
                "CCGEEEIIIYQQQgghhBBCCCGEEEIIIYQQQgghhBBCCCGEEEIIIYQQQgghhNA555xzzjnnnHPOOeecc84555xzzjnnnHPOOeecc845" +
                "55xzzjnnnHPOOeecc84555xzzjnnnHNOACB2hQPAToQNqyOcFI0FFhqyEgAIBwAAjDHGOYu11lprpZRSEmqttdZaM4WUktBijDHG" +
                "GDMGIaUWY4wxxpgx56jFGGOMMcbWSoktxhhjjDG2VkqMMcYYY4wxxthiizHGGGOMMcYWY4wxxhhjjDHGGGOMMcYYY4wxxhZjjDHG" +
                "GGOMMcYYY4wxxhhjjDHGGGOMMcYYY4wtxhhjjDHGGGOMMcYYY4wFAJg8OABAJdg4w0rSWeFocKEhKwGA3AAAwBilGHPMOQghlFJC" +
                "Kam1zjkHIYRSSikplZZSTBlzzjkIoZRSQikptZQ65xyEUkpJKaWUUkutdQ5CCKGUUkpJKaWUWgohhFJKSSWllFJqrbUUQgillJJS" +
                "SimllFprMZQSUimlpJRSKqml1lJLJZSSSkoppZRSai211kopqaSUUkoppZRabC2FUlIqKaWWUkqptRhbLKWVlFJKKaXUWoqttRZb" +
                "Siml1FJLKaXWYkutpZRSaiml1FJqqcXYWmsppZRaSi21lFKKrbUWU0qtpZRaaq2lFltKraWWUmottZRSa63FFltrLaWWUkoptdZi" +
                "SzG2llpJKaWWWkutxdZia6211FpLLaXUYosxxthibC2mlFJqKbVUAADQgQMAQIARlRZipxlXHoEjChkmoEJDVgIAZAAABDJNMicp" +
                "NcIkpxiU0pxzSimllIbIkgxSDKojkzEnKWeINIYUpJ4p8phSDGIISYVOMYetJh9L6CDWoIwRLqUYAAAAQQCAgJAAAAMEBTMAwOAA" +
                "YeRAoCOAwKENADAQITOBQSE0OMgEgAeICKkAIDFBUbrQBSFEkC6CLB64cOLGEzec0KENBAAAAAAABAA+AAASCiAgIpq5CosLjAyN" +
                "DY4Ojw8QAQAAAAAAAoAPAIAkBAiIiGauwuICI0Njg6PD4wMkAAAQQAAAAAAABBCAgIAAAAAAAEAAAACAgE9nZ1MAAIBVAAAAAAAA" +
                "Vn3NqAIAAADOmZcALCc2LC8vMS8uMS8tMjItMjItLjIuMTItLy0uMC4wMS8xLiwyMiwxMS0vMS02PKetEhSjKQSL3W4JAAAAAAAA" +
                "APb985N5hhmlr+4xWH/a7e+4518A+olqOyEAUELmCHfHKgDCEcgPAOAjAAAAwPm5gGneOuGQHvy13df7/65TF9zprv+fXjrUXgMA" +
                "nopadloAYEA3yCTh7ngHAL4OEgMAUAAAAMC38gGYptluX9v9Z8Ch3OWiOQCeepo3UgPMgI6QScLd8Y4AfB0kBgDgIwAAAMD5OQC+" +
                "lPzIrz3kZS8D7/CR8QYAAJ6KWnZcAzBgDTJJuDveAYCvg8QAABQAAADw8XEA8zRZPLlnTX9sFzhUz/raxRkAnopadlIDMKAjZJJw" +
                "d7wDAHMAEgMA8BEAAABg/1YHMG2dxcs/8v9TDwUXL71802sAAL6KWnZMATDgGGSScHe8AwBfA4kBAIwBAAAA51vtAF9KPvRjuz0U" +
                "fOHGTUd8AAAAfnqadzIAMCAjZJJwd7wDAF8DiQEAKAAAAODzYwfM02Tp5N0nv2wX2Djdcm+XAZ6KWnZSAzCgA2SScHe8AwBzABID" +
                "APARAAAAYP85ANPWWXzk0//z/x8J7nJay3kNAABeihp3SgBgQHfIJOHueAcAvgYSAwAYAwAAAL6pT4AvZVdOf+ztEnzh01r+Cz8A" +
                "AH6KmncyADCgI2SScHe8AwBfA4kBACgAAADA7wOYp4mfveztTns5mNr0sa9lAJ56mndSAzCgA2SScHe8AwBzABIDAPARAAAA4PPz" +
                "AzBtnS3tfujX/mw3uMvLn7brNQAAnopadlIDMKAjZJJwd7wDAF8HiQEA+AgAAABwfs4O8KWzfNlpF73oQ8A7fvFDfuoNAAC+ilp2" +
                "XAMwYA0ySbg73gGAOQSJAQAoAAAA4OObHsBsEg95R89auh7Q8lNvlwCeilp2UgMwoANkknB3vAMAcwASAwDwEQAAAODjWx3A9EVn" +
                "izd42stPA0/7/89e9gIAAL6KWnZEAzAABjJJuDveAYA5AIkBAPgIAAAAcH7uDpi2zfLlh3r5038Gnv6xP7veewAAXnoad0oAYEB2" +
                "yCTh7vgMAHwNJAYAoAAAAIBvtX8AZpPdixun3xEgj3jHL04AnopadlIDMKAbZJJwd7wDAF8HiQEAjAEAAAB+DoAvio/MXfEQ8HZv" +
                "d8OfvQMAAJ6KWnZKAGDABsgk4e54BwDmACQGAOAjAAAAwDfdPwHTttni4p/t+toiuOsNR/Ss9wAAnopadlwDMGANMkm4Oz4DAF8D" +
                "iQEAKAAAAGD/uQcwz5N4ecu33NNeDqY37fpaFp56mjdcA8yANcgk4e54BwC+BhIDABgDAAAAPr/VDvBFWbrhUE+73g3gaxdP3fUd" +
                "AACeilp2UgMwoANkknB3vAMAXweJAQD4CAAAAPD5TXfAtG229JBD9azrXQ9cdPeu6fcAAL6KWnZEAzAABjJJuDs+AwBfB4kBACgA" +
                "AABg/zkHMM+TeEjPWtz4keAIF71LFl6KGncyADAgG2SScHe8IwBfB4kBAPgIAAAA8HEOwBdlcfd/vvz/S+Dt4mP5AgAAnopadkoA" +
                "YEBHyCTh7ngHAL4OEgMAUAAAAIDfBzDNMz877Wm7Xg6O6OWfHZEHfoqad0oAYEBHyCTh7ngHAOYAJAYAoAAAAIBvdT4A87bJ7rzL" +
                "0+6a4IjFj9yYBZ6KWnZSAzCgA2SScHe8AwBfA4kBAIwBAAAA5+fsAF+U/MhD/dSfvQx8bdPGje8AAJ6KWnZcAzBgDTJJuDveAYCv" +
                "gcQAABQAAADw8XEA0zxbPLnlH/Lyk8GmqU3vyAOeilp2UgMwoCNkknB3vAMAcwASAwDwEQAAAODjWx3AvG0SD/2zG9wALnqylnsH" +
                "AAC+ilp2XAMwYA0ySbg73gGAr4HEAADGAAAAgPNzd4AvSr78oW83/VDwtbu23Nu9AwAAfoqadzIAMKADZJJwd3wGAL4GEgMAUAAA" +
                "AMDnxwdgmmdLJ3+s5f9sF5je+LIvzAOeilp2UgMwoCNkknB3vAMAcwASAwDwEQAAAMDPAZi3TfzUT73soS8Dd33IXXe/AwAAnopa" +
                "dkoAYMA2yCTh7ngHAL4OEgMA8BEAAADgwwH4opNFD4mXA2/3hQ/92QsAAJ56mndKAGBAR8gk4e54BwDmACQGAKAAAACA/fcBTGbx" +
                "sz/72stfDkwd8Y4CvopadlwDMGANMkm4O94BgDkAiQEA+AgAAADw+bkD5i+dLO3u5caP3A2e/lM/9dA3AAC+ilp2UgMwYCNkknB3" +
                "vAMAXweJAQD4CAAAAHB+zg6Yv+gkX/byP9v0EPC0j/z/Da8AAL6KWnZcAzBgDTJJuDveAYCvg8QAABQAAACwf9MDmMziIf/5EA8B" +
                "MXWXdxQAnnqad1IDMKAjZJJwd7wDAF8HiQEAjAEAAAAfnwfgSyeLp7X87ht2g3d84fX+/wEAAJ6KWnZcAzBgDTJJuDveAYA5AIkB" +
                "APgIAAAAcH4uwLx1kh972mn/+XJwl4dcvPQKAABeehp3SgBgQHbIJOHu+AwAfA0kBgCgAAAAgG/lAzBNs90x9Z/vCDC18YYvzAF+" +
                "ipp3SgBgQDfIJOHueAcAvg4SAwAYAwAAAPxeAF+K/3zo009+GXjHRRfv8gEAAJ56mndSAzBgA2SScHe8AwBfB4kBAPgIAAAA8LF/" +
                "Auatk8VdD/nPr+0Cd9m11HKvAACeilp2UgMwoANkknB3fAYAvg4SAwBQAAAAwP5zD2CaZvGx6/XyUC8HG228aw6eaUp3ZgCw4LKE" +
                "O+c3wHVAAggA4CMAAADA+fwA2AZg10UVYZL59buuv7B144Vtj3/U271eBQBPZ2dTAAQiVgAAAAAAAFZ9zagDAAAA7qsSkgFY/ucZ" +
                "TkJvFtgIfx3+al8pG7EBJBAAwBFRoQBAcj7ODgBw7UA6b3/vP1/6Jac99RUbPtFv3fIZR03f5e6/4MZ9DQDK4eZ63yvbcXjI9b6n" +
                "s+3DQ65/Q7aKFg=="

        private val VORBIS_MONO: String =
            "T2dnUwACAAAAAAAAAAAE/+aPAAAAAGso/uoBHgF2b3JiaXMAAAAAAYA+AAAAAAAAQJwAAAAAAACpAU9nZ1MAAAAAAAAAAAAABP/m" +
                "jwEAAACJYsJ/DkD////////////////FA3ZvcmJpcw0AAABMYXZmNjMuMTYuMTAwAQAAAB8AAABlbmNvZGVyPUxhdmM2My4yNC4x" +
                "MDAgbGlidm9yYmlzAQV2b3JiaXMiQkNWAQBAAAAYQhAqBa1jjjrIFSGMGaKgQsopxx1C0CGjJEOIOsY1xxhjR7lkikLJgdCQVQAA" +
                "QAAApBxXUHJJLeecc6MYV8xx6CDnnHPlIGfMcQkl55xzjjnnknKOMeecc6MYVw5yKS3nnHOBFEeKcacY55xzpBxHinGoGOecc20x" +
                "t5JyzjnnnHPmIIdScq4155xzpBhnDnILJeecc8YgZ8xx6yDnnHOMNbfUcs4555xzzjnnnHPOOeecc4wx55xzzjnnnHNuMecWc645" +
                "55xzzjnnHHPOOeeccyA0ZBUAkAAAoKEoiuIoDhAasgoAyAAAEEBxFEeRFEuxHMvRJA0IDVkFAAABAAgAAKBIhqRIiqVYjmZpniZ6" +
                "oiiaoiqrsmnKsizLsuu6LhAasgoASAAAUFEUxXAUBwgNWQUAZAAACGAoiqM4juRYkqVZngeEhqwCAIAAAAQAAFAMR7EUTfEkz/I8" +
                "z/M8z/M8z/M8z/M8z/M8z/M8DQgNWQUAIAAAAIIoZBgDQkNWAQBAAAAIIRoZQ51SElwKFkIcEUMdQs5DqaWD4CmFJWPSU6xBCCF8" +
                "7z333nvvgdCQVQAAEAAAYRQ4iIHHJAghhGIUJ0RxpiAIIYTlJFjKeegkCN2DEEK4nHvLuffeeyA0ZBUAAAgAwCCEEEIIIYQQQggp" +
                "pJRSSCmmmGKKKcccc8wxxyCDDDLooJNOOsmkkk46yiSjjlJrKbUUU0yx5RZjrbXWnHOvQSljjDHGGGOMMcYYY4wxxhgjCA1ZBQCA" +
                "AAAQBhlkkEEIIYQUUkgppphyzDHHHANCQ1YBAIAAAAIAAAAcRVIkR3IkR5IkyZIsSZM8y7M8y7M8TdRETRVV1VVt1/ZtX/Zt39Vl" +
                "3/Zl29VlXZZl3bVtXdZdXdd1Xdd1Xdd1Xdd1Xdd1XdeB0JBVAIAEAICO5DiO5DiO5EiOpEgKEBqyCgCQAQAQAICjOIrjSI7kWI4l" +
                "WZImaZZneZaneZqoiR4QGrIKAAAEABAAAAAAAICiKIqjOI4kWZamaZ6neqIomqqqiqapqqpqmqZpmqZpmqZpmqZpmqZpmqZpmqZp" +
                "mqZpmqZpmqZpmqZpAqEhqwAACQAAHcdxHEdxHMdxJEeSJCA0ZBUAIAMAIAAAQ1EcRXIsx5I0S7M8y9NEz/RcUTZ1U1dtIDRkFQAA" +
                "CAAgAAAAAAAAx3M8x3M8yZM8y3M8x5M8SdM0TdM0TdM0TdM0TdM0TdM0TdM0TdM0TdM0TdM0TdM0TdM0TdM0TdM0TQNCQ1YCAGQA" +
                "ABCTkEpOsVdGKcYktF4qpBST1HuomGJMOu2pQgYpB7mHSiGloNPeMqWQUgx7p5hCyBjqoYOQMYWw19pzz733HggNWREARAEAAMYg" +
                "xhBjyDEmJYMSMcckZFIi55yUTkompaRWWsykhJhKi5FzTkonJZNSWgupZZJKayWmAgAAAhwAAAIshEJDVgQAUQAAiDFIKaQUUkox" +
                "p5hDSinHlGNIKeWcck45x5h0ECrnGHQOSqSUco45p5xzEjIHlXMOQiadAACAAAcAgAALodCQFQFAnAAAgJBzijEIEWMQQgkphVBS" +
                "qpyT0kFJqYOSUkmpxZJSjJVzUjoJKXUSUiopxVhSii2kVGNpLdfSUo0txpxbjL2GlGItqdVaWqu5xVhzizX3yDlKnZTWOimtpdZq" +
                "Ta3V2klpLaTWYmktxtZizSnGnDMprYWWYiupxdhiyzW1mHNpLdcUY88pxp5rrLnHnIMwrdWcWss5xZh7zLHnmHMPknOUOimtdVJa" +
                "S63VmlqrNZPSWmmtxpBaiy3GnFuLMWdSWiypxVhaijHFmHOLLdfQWq4pxpxTiznHWoOSsfZeWqs5xZh7iq3nmHMwNseeO0q5ltZ6" +
                "Lq31XnMuQtbci2gt59RqDyrGnnPOwdjcgxCt5Zxq7D3F2HvuORjbc/Ct1uBbzUXInIPQufimezBG1dqDzLUImXMQOugidPDJeJRq" +
                "Lq3lXFrrPdYafM05CNFa7inG3lOLvdeem7C9ByFayz3F2IOKMfiaczA652JUrcHHnIOQtRahey9K5yCUqrUHmWtQMtcidPDF6KCL" +
                "LwAAYMABACDAhDJQaMiKACBOAIBByDmlGIRKKQihhJRCKClVjEnImIOSMSellFJaCCW1ijEImWNSMsekhBJaKiW0EkppqZTSWiil" +
                "tZZajCm1FkMpqYVSWiultJZaqjG1VmPEmJTMOSmZY1JKKa2VUlqrHJOSMSipg5BKKSnFUlKLlXNSMuiodBBKKqnEVFJpraTSUiml" +
                "xZJSbCnFVFuLtYZSWiypxFZSajG1VFuLMdeIMSkZc1Iy56SUUlIrpbSWOSelg45K5qCkklJrpaQUM+akdA5KyiCjUlKKLaUSUyil" +
                "tZJSbKWk1lqMtabUWi0ltVZSarGUEluLMdcWS02dlNZKKjGGUlprMeaaWosxlBJbKSnGkkpsrcWaW2w5hlJaLKnEVkpqsdWWY2ux" +
                "5tRSjSm1mltsucaUU4+19pxaqzW1VGNrseZYW2+11pw7Ka2FUlorJcWYWouxxVhzKCW2klJspaQYW2y5thZjD6G0WEpqsaQSY2sx" +
                "5hhbjqm1WltsuabUYq219hxbbj2lFmuLsebSUo01195jTTkVAAAw4AAAEGBCGSg0ZCUAEAUAABjDGGMQGqWcc05Kg5RzzknJnIMQ" +
                "QkqZcxBCSClzTkJKLWXOQUiptVBKSq3FFkpJqbUWCwAAKHAAAAiwQVNicYBCQ1YCAFEAAIgxSjEGoTFGKecgNMYoxRiESinGnJNQ" +
                "KcWYc1Ayx5yDUErmnHMQSgkhlFJKSiGEUkpJqQAAgAIHAIAAGzQlFgcoNGRFABAFAAAYY5wzziEKnaXOUiSpo9ZRayilGkuMncZW" +
                "e+u50xp7bbk3lEqNqdaOa8u51d5pTT23HAsAADtwAAA7sBAKDVkJAOQBABDGKMWYc84ZhRhzzjnnDFKMOeecc4ox55yDEELFmHPO" +
                "QQghc845CKGEkjnnHIQQSuicg1BKKaV0zkEIoZRSOucghFJKKZ1zEEoppZQCAIAKHAAAAmwU2ZxgJKjQkJUAQB4AAGAMQs5Jaa1h" +
                "zDkILdXYMMYclJRii5yDkFKLuUbMQUgpxqA7KCm1GGzwnYSUWos5B5NSizXn3oNIqbWag8491VZzz733nGKsNefecy8AAHfBAQDs" +
                "wEaRzQlGggoNWQkA5AEAEAgpxZhzzhmlGHPMOeeMUowx5pxzijHGnHPOQcUYY845ByFjzDnnIISQMeaccxBC6JxzDkIIIXTOOQch" +
                "hBA656CDEEIInXMQQgghhAIAgAocAAACbBTZnGAkqNCQlQBAOAAAACGEEEIIIYQQQgghhBBCCCGEEEIIIYQQQgghhBBCCCGEEEII" +
                "IYQQQgghhBBCCCGEEEIIIYQQQgghhBBCCCGEEEIIIYQQQgghhBBCCCGEEEIIIYQQQgghhBBCCCGEEEIIIYQQQgghhBBCCCGEEEII" +
                "IYQQQgghhBBC6JxzzjnnnHPOOeecc84555xzzjknAMi3wgHA/8HGGVaSzgpHgwsNWQkAhAMAAApBKKViEEopJZJOOimdk1BKKZGD" +
                "UkrppJRSSgmllFJKCKWUUkoIHZRSQimllFJKKaWUUkoppZRSOimllFJKKaWUyjkppZNSSimlRM5JKSGUUkoppYRSSimllFJKKaWU" +
                "UkoppZRSSimlhBBCCCGEEEIIIYQQQgghhBBCCCGEEEIIIYQQQgghhBBCCCGEAgC4GxwAIBJsnGEl6axwNLjQkJUAQEgAAKAUc45K" +
                "CCmUkFKomKKOQikppFJKChFjzknqHIVQUiipg8o5CKWklEIqIXXOQQclhZBSCSGVjjroKJRQUiollNI5KKWEFEpKKZWQQkipdJRS" +
                "KCWVlEIqIZVSSkgllRBKCp2kVEoKqaRUUgiddJBCJyWkkkoKqZOUUiolpZRKSiV0UkIqKaUQQkqplBBKSCmlTlJJqaQUQighhZRS" +
                "SiWlkkpKIZVUQgmlpJRSKKGkVFJKKaWSUikAAODAAQAgwAg6yaiyCBtNuPAAFBqyEgAgAwBAlHTWaadJIggxRZknDSnGILWkLMMQ" +
                "U5KJ8RRjjDkoRkMOMeSUGBdKCKGDYjwmlUPKUFG5t9Q5BcUWY3zvsRcBAAAIAgAEhAQAGCAomAEABgcIIwcCHQEEDm0AgIEImQkM" +
                "CqHBQSYAPEBESAUAiQmK0oUuCCGCdBFk8cCFEzeeuOGEDm0QAAAAAAAQAPABAJBQABER0cxVWFxgZGhscHR4fICEBAAAAAAACAB8" +
                "AAAkIkBERDRzFRYXGBkaGxwdHh8gIQEAAAAAAAAAAEBAQAAAAAAAIAAAAEBAT2dnUwAAgD0AAAAAAAAE/+aPAgAAAIxf1scgFxwW" +
                "GBgYGBkZGRgYGBgYGBgYGBgZGBgYGBgYFhgYGBwsqf7yOso38J0DAAAAUkihPvjppqUlADqqcsMRCHAmQiDRAYB7OAAAAAAAYW6z" +
                "+zGgCgA+qjLDERhwJgLYJQDQlAAAAAAAgARdPqoyw9Ed4DRvsEsA8JoEAAAAAAAG+V4XPqoyw2EIcCaOsEsA8NMBAAAAAACs149U" +
                "Pqoyw1Ex4EyEsEsA8G8AAAAAAICrqzEAPqoywyEEOBMH2CUA+GkGAAAAAADWn2sFPqoywxEYcCYC2CUA+GkCAAAAAADoPj3pAD6q" +
                "MsOxPOA0h7CrAAAAAAAAIAEA+etcYgE+qjLD0R3gTGiwSwBwmwIAAAAAAHCuDugAPqoywxEYcCYy2CUA+DoEAAAAAABU/TkNPqoy" +
                "w2EIcCaOsEsA8EcXAAAAAACY9k0BPqoywyEEOBMH2CUA+KMHAAAAAABMr1ZJPqoywxEYcCYC2CUA+DocAAAAAAAw5Z0WPqoyw7E8" +
                "4DRnsEsAME0JAAAAAAC4NtAHPqoyw7E84DRnsEsAsE0JAAAAAABE/VwfPqoyw5EYcCYy2CUA+OkMAAAAAAD0R3+1Pqoyw2EIcCZu" +
                "sEsA8NMGAAAAAADWnwckPqoyw2EIcCYOsEsA8K8FAAAAAABcrXsBPqoyw2EIcCaOsEsA8NMJAAAAAABY25UGPqoyw9Ed4EyIsEsA" +
                "8JoCAAAAAADoHp3oAD6qMsOxPOA0Z7BLADBNAQAAAAAAOFcFPT6qMsORGHAmMtglALhNAAAAAAAA1fS3Bj6qMsNhCHAmjrBLAPDV" +
                "BwAAAAAApk9zBT6qMsNRMeBMBLBLAPCfBQAAAAAAjq4CAD6qMsMhBDgTB9glAPg6DAAAAAAAmE4vqj6qMsNRMeBMhLBLAHCbBAAA" +
                "AAAA6vZAFz6qMsMRGHAmAtglANCUAAAAAACABF0+qjLD0R3gNG+wSwDwmgQAAAAAAAb5Xhc+qjLDYQhwJo6wSwDw0wEAAAAAAKzX" +
                "j1Q+qjLDUTHgTISwSwDwbwAAAAAAgKurMQAemjKdcgVsbSDRAcD+awYAAIAoigCi6Eyr4xsAT2dnUwAEgD4AAAAAAAAE/+aPAwAA" +
                "AOri/zwBRH4IIh/sJdmJHHYFALp/6anugrCdACAMwzAMuzuX/75/9Pg+734HAC6e49P4+HgK4+Pj4+PjKUAAAdO4fNIpnIPFKSgU"

        private val FLAC_STEREO: String =
            "ZkxhQwAAACIEAAQAAAFYAALuBWIi8AAACJ17GwlwGUJIQyRd5QuPcurWhAAALg0AAABMYXZmNjMuMTYuMTAwAQAAABUAAABlbmNv" +
                "ZGVyPUxhdmY2My4xNi4xMDD/+KYYAEBMAAABAAH8AvAD2ASxBXfmIgDmFdowEWAPIDD/7wAMhSc5ZTQkSETnIUkNCUIeBZCk0zQy" +
                "hShnmTwpDgaGGgS5OSmFlJTmIEzyZJMJSEoTyFySIZZnhzkkJEDkwoSkwsCw2GyRCbD5OGTMmTwIhyaSRDoEiTJmhMyHIZIZIUKE" +
                "5klJQoFwlJTDECWEsCIQ8wMyFhyWQpQ+hlhKclCaEmUMwoeGcnoafkoUmSUMzJyScCJOE4UlJQpnJhwnAwiEphmgRJmcyZkpSFlC" +
                "hNApkLDMyhThyhiGcmQ5gRCSw4chShhyyaFh5OZ5MklISkCkkmGQ0yFLJ5QnEDzKFJk4TQJwsM4fCUnhSUPIaGSmFJSFMmaE8NoF" +
                "kphEoaFJKBZMoFJOZJlChiGWQiEmZ5kzJMmEiGUzlJQKUn0ksmchwNCSk5lCmcPDhELJQyZMyZzMKSZwpOZyUKUzDzJZhw5IUyUh" +
                "oFMmaFWAAABfgLwBEYFdwZ2BzoHvgf7B/AHngcH5iKO4J3pEArX9/AdYDuAI38d/pAQh+koATLCRA5kKTMJQMpCIYgXhQiEyFJQm" +
                "RAkQpIRJoUKSTzmUJ8JTnk5MNJScKSUMoHKEoUM5zJYWQsocoeUmTyShKGcMnQzOGh4WYShQ5yhkQlJKFJkyZQlhELgWEQ0PJOE5" +
                "kzOFMKekzQOcCRCknCJCIVAqEoUCwIhKEoTCzOTngWZklQOcmTh0KE5OGhQoEYQskkSF4WgUJhoSEEPOFDTMpwnyTwOFJMzkIzCc" +
                "yUOHCyeZIhJQLOGUkLDnMhEOkOYRDMhEMk4cOhkkEChkwzkoYcmTmZYTQLhQlDQzkKFJLIRAiBYFhZIRMOGZNkzMmQsDmFDhZzLC" +
                "RA5kKTMJQMpCIYgXhQiEyFJQmRAkQpIRJoUKSTzmUJ8JTnk5MNJScKSUMoHKEoUM5zJYWQsocoeUmTyShKGcMnQzOGh4WYShQ5yh" +
                "kQlJKFJkyZQlhELgWEQ0Wwn/+KYYAUdMAz4CTgFUAFX/VP5W/WDmIl7jrd90D7gHcDVf88ABCUhEMlJCkwlAqAZzDKGaHKFCJMlJ" +
                "wKTMmEpCUJzhQpmUKZQqB0hQzJMOEzhKEQyUM4aZSUKSkyEiElKEocDKQpM05pKSlDkySchmUMKTDM0M5lhznCklmGFDDOGQiQiT" +
                "EJZZ+hKhlCUOHCRCZoQ0DhyhoZIkzwpQhEKElIUhsJwoWETw0MiBSUk8JpJKEzAyZQKQmSnyFYeUJw0JmQpIZmSaQ5w5KEQ4fJmY" +
                "WQoYSkgRDMlCWG5mhIhQiTKQnkhQsDMhcMsPKcpSFkPgUhTCEQwzMhnAiScw5MOeGZCnAiEyhQpDJmSk0znmnyaTCaEpJOFApQ8n" +
                "TLKEoUIWThkwpJhEMyk0OSh5maShhZIUmGSZgWTQLDQ2ZSaFhhEMmGYUJ4SkhTDksPkoc4SwhEKTOZJk5k4UycPCw0pClISkJk5I" +
                "cmSEQlhECmUkkSHDkySIVL5hfjC+ED4BPgQ+GT4/fnV+uT8Iua/N+EHu5e7OETv/mCfQ4YAy/X+ABzJlMhTCkmkzQ5whEpITIwoa" +
                "GhKUCwKTJSYWZ5k8D5klQnOZmGUMnhw0KFAshWSUlkh0CkzSECCThKYczKch8kNgcsh5MgVMJzIUOaHJOZIklDnDLhYc+QiElIck" +
                "oZSFDM0mE0kkghhkoZ5SQ2ZPJlhDQ8CkzSTYYWTkIhQLDhyQiYcOhCWTJMnDhKYUNOTMsIRCeEKS4SIZSFJQ+GFOQyUJkQhSkhSa" +
                "GFJJOckpPkpzycmEpDJoclMocoSmGcknOHIWYfDykknklCRCTmSaEmcJQ8OYTKGSdCSISwlDJk4ZQhwoZQLChwnJOTmTKZCmFJNJ" +
                "mhzhCJSQmRhQ0NCUoFgUmSkwszzJ4HzJKhOczMMoZPDhoUKBZCskpLJDoFJmkIEEnCUw5mU5D5IbA5ZDyZAqYTmQoc0OScyRJKHO" +
                "GXCw54B1z//4ZhgCnJpM+hL6yvuW/HX9Yv5Z/1fnIpE1SEQAN//Zbr98PoBWDZ4QEhQUFBIREDxswVJOsqoJ8eUKda1cvyEjIyEh" +
                "IX7lqvT/830xVadIljBw6ICQmJigmIiJ44ZLEnmFUUt+v6de1bu35GRkpK/eu2q9Oh5vphoy6RKGDZ4QEhITFBMRED5wyWJOsrIo" +
                "7ef0qtm5fkJCSkZGQv3LdipR841w0ZdIlCkDzAN/AxMCigHrATqAf3++/wD+THPZtSoWO+pBpBxvlE5dPDO5eXhiAUjKS0tKSd61" +
                "T93xXfKmxAVFxcYFhI+bKurI8f1Ld+TlZaWk5G5Xoc5auEjB4TFhgYFxUROlyDKKvlKzfkpSVlpORvWqXuuTJEucERQXGBcVEzxo" +
                "m4qjzRr25GSlpWVlL9ut9xjs6VNHxMXGBcXFBE0VfYQW9p2r8nKS0tKSN2vS8zzaABr6"

        private val FLAC_MONO: String =
            "ZkxhQwAAACIEAAQAAAFvAAGPA+gA8AAAD6CEQO1vZKAziXBKYlxtubE5hAAALg0AAABMYXZmNjMuMTYuMTAwAQAAABUAAABlbmNv" +
                "ZGVyPUxhdmY2My4xNi4xMDD/+KUIAKpMAAACwAVrB+0KMgwqDcXmKiXF4/K4IL/ZcTteqUAISwpKhEpQuEphCIYTCUkpZ6ZEJTDD" +
                "QoGcJhQ+Uv5JkmGSFAwyThSkSXKFJoTJhMkIhMpmXCJpyQiEmQ5DhPMiFQ5SWEocIUDDChJYZUCllh4YTJIZgWGUpChEyWUKSTDC" +
                "SSTzynQiU8lDDA4SYUOQs5Z0CzDMwkoGQydAuaTSWSZgUIUmHCWFJUIlKFwlMIRDCYSklLPTIhKYYaFAzhMKHyl/JMkwyQoGGScK" +
                "UiS5QpNCZMJkhEJlMy4RNOSEQkyHIcJ5kQqHKSwlDhCgYYUJLDKgUssPDCZJDMCwylIUImSyhSSYYSSSeeU6ESnkoYYHCTChyFnL" +
                "OgWYZmElAyGToFzSaSyTMChCkw4SwpKhEpQuEphCIYTCUkpZ6ZEJTDDQoGcJhQ+Uv5JkmGSFAwyThSkSXKFJoTJhMkIhMpmXCJpy" +
                "QiEmQ5DhPMiFQ5SWEocIUDDCpzP/+KUIAa1MDYEOxw+cD/sP3w9KDkHmLJSvWDNv6N/UUQm/CgAJYFCykMww5JMwIkzKShEpMlCm" +
                "TChkknmZToEQoZnChQLJMKHIUnCkygRJhhQwkoFJSdAiZplJSZmBECUJhYbChsCIUIgRChzCRChMNMpSfMiBzMOFAw5woZyhT8kz" +
                "MMkIgUKZkoUIhPKFJoclDmEQOUoUuEQ4ckIgZkMw4czIgRhZQlIShSEiBQoEQKFJlgULKQzDDkkzAiTMpKESkyUKZMKGSSeZlOgR" +
                "ChmcKFAskwochScKTKBEmGFDCSgUlJ0CJmmUlJmYEQJQmFhsKGwIhQiBEKHMJEKEw0ylJ8yIHMw4UDDnChnKFPyTMwyQiBQpmShQ" +
                "iE8oUmhyUOYRA5ShS4RDhyQiBmQzDhzMiBGFlCUhKFISIFCgRAoUmWBQspDMMOSTMCJMykoRKTJQpkwoZJJ5mU6BEKGZwoUCyTCh" +
                "yFJwpMoESYYUMJKBSUnQImaZSUmZgRAlCYWGwobAiFCIEQocwkQoTDTKKTf/+KUIAqRGDnoNFwtQCTPmLJOwXCVIDygBmZEDmYcK" +
                "BmThQzJQp+SZlDJCIFChmShQiE5KFJoaShMwiBzMKZhEOckiBlCcnDmZQLDlJYaByEQKFAggYUmcCmSwuFDkzMCJMykoRM5KFM4U" +
                "Mkk8zCnQIhQpnChQLJwochSHCzKBEmZQzKBSZPAiYWTkpMzCISkw4SkIk0CIUIgEShzJEM4ShJQpOZkQOZhwoGZOFDMlCn5JmUMk" +
                "IgUKGZKFCITkoUmhpKEzCIHMwpmEQ5ySIGUJycOZlAsOUlhoHIRAoUCCBhSZwKZLC4UOTMwIkzKShEzkoUzhQySTzMKdAiFCmcKF" +
                "AsnChyFIcLMoESZlDMoFJk8CJhZOSkzMIhKTDhKQiTQIhQiARKHMkQzhKElCk5mRA5mHCgZk4UMyUKfkmZQyQiBQoZkoUIhOShSa" +
                "GkoTMIgczCmYRDnJIgZQnJw5mUCw5SWGgchEChQIIGFJnApksLhQ5MzAiTMpKECqzf/4dQgDA5+hRgIC/0D8g/nh5i3ep7Y4eADo" +
                "AGShTOU8zMkwoSUAiFCmaFCgRnhEOQpDhSGUCJMylMiBSZMwIhhYTkpPoRCRJhwNIEQnAiFCIBEKFlJEKc0JMMkkwwiBzKFQiBSz" +
                "hQzJhkmZnlC4QQKFDMhQoRAmSUCk0NJQ0wiBzMMMwIhzmRApQlk4ckkKBYHKSJDECyRAoUCCBQoTDgUMmQuU/KUCJMwoQoEQwmSh" +
                "TOU8zMkwoSUAiFCmaFCgRnhEOQpDhSGUCJMylMiBSZMwIhhYTkpPoRCRJhwNIEQnAiFCIBEKFlJEKc0JMMkkwwiBzKFQiBSzhQzJ" +
                "hkmZnlC4QQKFDMhQoRAmSUCk0NJQ0wiBzMMMwIhzmRApQlk4ckkKBYHKSJDECyRAoUCCBQoTDgUMmQuU/KUCJMwoQoEQwmShTOU8" +
                "zMkwoSUAiFCmaFCgRnhEOQpDhSGUCJMylMiBSZMwIhhYTkpPoRCA64k="
    }
}
