package dev.ma3d.assets

import java.util.Base64
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Wave 8 interop: Zstd reference frames and the match-finding encoder.
 *
 * The embedded frames were produced by the reference `zstd` CLI
 * (v1.5.5) from deterministic payloads:
 * - runs: 200 runs of bytes 0..6, lengths (i*37)%500+1, level 3,
 * - mixed: 4000 bytes over "abcdefghij " (Python random, seed 42),
 *   levels 3 (checksum) and 19 (no checksum),
 * - text: first 20000 bytes of Etc2Eac.kt, level 19, no checksum,
 * - small/rep: repeated phrase payloads, level 3.
 * Expected content is checked by exact bytes where the payload is
 * regenerable in-test, and by xxHash64 + size + edge bytes elsewhere.
 * Encoder frames were additionally verified during development by
 * decoding them with the reference CLI; here they round-trip through
 * [Zstd] and must beat the literals-only encoder on compressible data.
 */
public class Wave8ZstdTest {
    private fun decodeBase64(encoded: String): ByteArray = Base64.getDecoder().decode(encoded)

    @Test
    public fun referenceRunsFrameDecodesExactly() {
        val expected = ByteArray(50500)
        var offset = 0
        for (i in 0 until 200) {
            val length = (i * 37) % 500 + 1
            expected.fill((i % 7).toByte(), offset, offset + length)
            offset += length
        }
        assertEquals(50500, offset)
        assertContentEquals(expected, Zstd.decompress(decodeBase64(RUNS_FRAME)))
    }

    @Test
    public fun referenceMixedFramesDecodeExactly() {
        for (frame in listOf(MIXED_FRAME, MIXED19_FRAME)) {
            val decoded = Zstd.decompress(decodeBase64(frame))
            assertEquals(4000, decoded.size)
            assertEquals(-1428854432386522102L, XxHash64.hash(decoded))
            assertEquals(" baeddcb ibjgaab", decoded.copyOfRange(0, 16).decodeToString())
            assertEquals("cafjdaeahifjdcbd", decoded.copyOfRange(3984, 4000).decodeToString())
        }
    }

    @Test
    public fun referenceTextFrameDecodesExactly() {
        val decoded = Zstd.decompress(decodeBase64(TEXT_FRAME))
        assertEquals(20000, decoded.size)
        assertEquals(-5260833851231900422L, XxHash64.hash(decoded))
        assertTrue(decoded.copyOfRange(0, 16).decodeToString().startsWith("package dev.ma3d"))
    }

    @Test
    public fun referencePredefinedTableFramesDecodeExactly() {
        val small = "hello ma3d zstd interop hello ma3d zstd interop hello".encodeToByteArray()
        assertContentEquals(small, Zstd.decompress(decodeBase64(SMALL_FRAME)))
        val rep = "hello ma3d zstd interop ".repeat(720).encodeToByteArray()
        assertEquals(17280, rep.size)
        assertContentEquals(rep, Zstd.decompress(decodeBase64(REP_FRAME)))
    }

    @Test
    public fun encoderRoundTripsAcrossPayloadShapes() {
        val random = Random(42)
        val payloads =
            listOf(
                ByteArray(0),
                byteArrayOf(65),
                ByteArray(1000) { 65 },
                ByteArray(300) { (it % 3).toByte() },
                ByteArray(5000) { random.nextInt(256).toByte() },
                ByteArray(30000) { "abcdefghij "[random.nextInt(11)].code.toByte() },
                ByteArray(50500) { index -> ((index / 251) % 7).toByte() },
                "the quick brown fox jumps over the lazy dog. ".repeat(2000).encodeToByteArray(),
            )
        for (payload in payloads) {
            for (level in listOf(1, 3, 9, 19)) {
                val compressed = ZstdEncoder.compress(payload, level)
                assertContentEquals(
                    payload,
                    Zstd.decompress(compressed),
                    "round-trip failed size=${payload.size} level=$level",
                )
                assertTrue(compressed.size <= ZstdEncoder.maxCompressedSize(payload.size))
            }
            val noChecksum = ZstdEncoder.compress(payload, 3, checksum = false)
            assertContentEquals(payload, Zstd.decompress(noChecksum))
        }
    }

    @Test
    public fun encoderActuallyCompresses() {
        val text = "the quick brown fox jumps over the lazy dog. ".repeat(2000).encodeToByteArray()
        val compressed = ZstdEncoder.compress(text, 3)
        assertTrue(
            compressed.size < text.size / 10,
            "expected strong compression, got ${compressed.size} for ${text.size}",
        )
        val runs = ByteArray(50500)
        var offset = 0
        for (i in 0 until 200) {
            val length = (i * 37) % 500 + 1
            runs.fill((i % 7).toByte(), offset, offset + length)
            offset += length
        }
        assertTrue(ZstdEncoder.compress(runs, 1).size < 600)
    }

    @Test
    public fun encoderHandlesMultiBlockPayloads() {
        val random = Random(7)
        val payload =
            ByteArray(400_000) { index ->
                if (index % 97 < 80) {
                    "ma3d"[index % 4].code.toByte()
                } else {
                    random.nextInt(256).toByte()
                }
            }
        val compressed = ZstdEncoder.compress(payload, 6)
        assertContentEquals(payload, Zstd.decompress(compressed))
        assertTrue(compressed.size < payload.size / 2)
    }

    @Test
    public fun encoderRejectsBadLevels() {
        assertFailsWith<IllegalArgumentException> { ZstdEncoder.compress(byteArrayOf(1), 0) }
        assertFailsWith<IllegalArgumentException> { ZstdEncoder.compress(byteArrayOf(1), 20) }
    }

    @Test
    public fun corruptedChecksumIsRejected() {
        val compressed = ZstdEncoder.compress("hello ma3d".repeat(100).encodeToByteArray(), 3)
        val corrupted = compressed.copyOf()
        corrupted[corrupted.size - 1] = (corrupted[corrupted.size - 1].toInt() xor 0xFF).toByte()
        assertFailsWith<ZstdException> { Zstd.decompress(corrupted) }
    }

    private companion object {
        private val RUNS_FRAME: String =
            "KLUv/WRExG0KAIIME4UhEREKLqfgcgoup+ByCi6n4HIKLqfgcgoup+ByCi6n4HIKLqfgcgoup+ByCi6n4HIKLqfgcgoup+ByCi6n" +
                "4HIKLqfgcgoup+ByCg6Ax5gQ8AcAEngFAoFAIAjBnyAIgiAIgQIRYBiK+ANoh3iUl/prBRQDa3XFg9pjNQbDZ4R0AGazUQHbbMdp" +
                "iHykvzqMBZsZIuuMh8b3apkNoR/igWzkXjEb2o/UFgVhn7VYGH1I+LM/JrovlhkOpSf+YT1rA0Z7LZDWMBoinysyGoBsrNojH81v" +
                "VhoPqysGlJuszqBttiKzPSJiP6wzHZsYibpLjtRfLWpAuMZICLidqwHut0tui2QEv1nRfJii4vOe8tKAttqMiP0REfeJe7Dd4J7s" +
                "NimS/2mrBck69gy+5aYDcb0pUXtIRuxnbsL0novyG6UlAdhqMzJMn0i7pQ0HUao="

        private val MIXED_FRAME: String =
            "KLUv/WSgDk07APq4uBQK4G1S0qadDSAAEEkBSAFGAVA0CcYjx0BtwDXxHTqBT2x44z+nJB9QiETAKmh1PUMybpAYdRINMA5yheRV" +
                "difIj9sSphp7Qgu5mql0VAEpEalcp3kVEGlS4QVQTJaDaSeJANkcgFQCRDTwW9oo9ycYLKy2OpgPzCMAVeGo3Kt7xl/07GIKXDBd" +
                "xwIh0iERCo8V8DBMCu+agYBMTINmfaK4RbmIBU5EDYtSFUBG3rK2clHwFrEjG7aktp9iQwWgKwPSqR+8xy+fBfZxFayiR0zUQyok" +
                "KJfqMMNCZMqiIFY0odKkEpGNYwAQZI9hE5PQzxKCSm1iErCQSz1mIqOiAXClxK+yCMgabZeQzoLmUcWhvKCwYjWI7gZaMIhq0e3d" +
                "QOBiVJTx/VYJSwITyFxWT0gMSEFNlCJ8AAWZ4QDVk1UgJp9Da15R9DPzNsKOGT2JC6TiJbIIfwWjSGMQM1I1qHFk6pW9oXPCq8H3" +
                "DVVSJk0xqUTcEoWiA3SeldRAHcT+6XDIllrATMsoPArgL8u7qZkQUOqbvmEYD6bqUdwUxjMLWQpg84ta99Th5fjZiBYB1IK4FO01" +
                "RFsx5jLBgLFFNs6RySkTcQDpwEaIZKI+DcyTWRLcpx4k8AIMrRrelAGEpbJVU+w4D2oADAgAvZQe8Gg/t4wspRr6obGgFFAqkPAk" +
                "cH8k4S6hZxpDg3lSKIIZ+FMawQyaF4MIYNOExRcZctUMFZHgb6M17lgXs0iI3CoRRpOZcogRlVUJAvqUhMmbzijKUPJwMOOhEfgs" +
                "QRHjhfhB5viIqurSqH8ZYwlSs8BHrUTp5OCKIiD1S+SS/66RAfCRN2pwiKiPEbAVUVaUI5X19ZIIayOTtjRTnioSSxdEQFJkqb7T" +
                "EeJQjOEnoU6mN1G9AVSvaC0FrAz8xXBIfBOJG+hygbBc3ABtMumojWOXqKNAFaTXsCr2TVHtIAJzIlHkU1gLzNIgZKDx1w0ZIgfe" +
                "lA2nwDvBAnEmpSJ19teMkk8FiMCsGC8EpP6W0Kx2wdfW0JC00qoIVYnpoZA9BGh6yA+9g3qqqnlv1smIC6dmPO7luqf0okoAp4ZQ" +
                "eUElmQ/Fd2MkmVUNPSNUCoFGfH4g/3pBKkOWRR6KUzDc7SJ3O2uChDKpIbCtgRFpnFC78qT40QwBHyBjEJxjqD9BQ/SphdmmxXte" +
                "OV4HYtoJCWnQSICpCc63iY4hyFE1tcs83I0OlpjrRWksTkSGzCxTDseQzCwq19VqCKK80FUu0WGEiCfp8wNRVetIEYoVALt3CN/w" +
                "0HoA4jDDVxFJEGos+gicok6uf7BOBFHXAtGIA3OAA/1EwAFPKSeEMsqnKBrycRRIgZjuqBCkocFnUGxGAlms/yyUiLGqHYmtVJKp" +
                "mTIVguMlITEBwfeVmZbmKGF8HUbETzFFNHgXK4etGmIwRpiEuHDXusLccgShxjdngiTgJYXo/xKOxzdBhlgjO7ONHpQ8NrAUHARY" +
                "xUHEBcEi4DXiosWHaFoejGwonGSQoZDQMAdtDU/D5yJhKYqa6r4qOrEljUp8BBNUWUgxcSIWoYBoe5UNYT/N7DCsfRUJ+wQ1LJYQ" +
                "BhOLbmg63NxRAHmqSjqGAwdANqjTaTahUiCBVxKKAta4HjnBEA8eGpcj+QmkLrUlDay74flXs5irisxxHWpsM+Ym/QwH2lWI8f+Z" +
                "ePTl7MxLDANevUjUPgywV5FTp/XRUNFyVcRQSXBRAeSQCKBIbvFfDcrDMzI07cCUWC4kBZdFQ2ojFbOCWLq0JwKA/KhxHOUQQggZ" +
                "MzMjM5IkSQcQRggxzPEBEOgekI3riJ/82EnvRcQICGEuvdG446cyFVlaCvAJTLJrT6UIvO+ayExgLVVtjZLg7LDhsUoNxkMnGo/w" +
                "gbj6y6Fteiv4cZLYoxzFsY+btbErhG45FTOsg7My+9yykFfNgZZmchIYi/ucHDSioXwvRT88khQCz4bg2GFa60zKObM5tVEpNKsz" +
                "JjTckoDp+Z2xO0Y12kfr9sArdcFKsYU5BwdRIGoNrs6NYgmYAcMyjSwmN8PehTAxtCggHJ2jLMQnL48m45ODPegh0WiWJjLEVM3h" +
                "IIcBrQMG1lwym/5iEtFi0a6ZE0bVmrAMql7719xIBelgkAlv9HnuMEe8YeAR+4gb5RrjM29m7pujVeHR8NtT+rBJePTIk4neZ66e" +
                "4nLcNPkjs+y+7IE3Xm6kWg6EOFzO+hREwvJaGff4kGeFojK0wanc0eu4iqiAReRLhKJmjpH+LAlDWACwo2cDbkho54wp4gjbLsJp" +
                "u0obr3AjWCsusgbpUY/og7MemdDetTpyXz8ZBI6sjfekCPsimBYZWQAgBIhST5rkAGLSNr9wCOQJGMUY0G1VET/EThW8dOsR0/b0" +
                "5B0iRF1ZSLl1HIHMjYYmi87uByqZq32TlzKQ8YudYAowcmaGpuwKO5yC61QZZHqTjtIEiHiIFSGitz8BQ5vJKXAvX7EV27CS74T7" +
                "L1F2pdsvw9C4NaMLGYAdTBWztz3Z0evXJ8aFqn3tWaoK5NvR"

        private val MIXED19_FRAME: String =
            "KLUv/WCgDi04ADr4pBsK0DeZSUTkABRQHLcBtAG3AUKYokLR/qdjeqomgDExOSurjYyeERiXC8GHBDcyYUHVtMbupap6CqciYCu6" +
                "pAeCbE8BvZgDTBwmSEY49RqLxElCmRkTvfSbaiOVIdiz3BXK4VNDQ+IgA3VVFg+Fpmq/Zo+GR6ULtJPWExRrQ1lR2tVAcYJVQWMp" +
                "ziFRIAIwTggO5nRKZKEOEFZVeIWjGxXcEUv97RC4BdUK1KeWEpUInmhk6JH5Mxk7/L5M9c9hysEPKWEhdaVWsywAITITUm0fLnyZ" +
                "bVpVZQbeqYp1lfiUuvlwVDSWZPuhMFLlq0QtwlQMgb5+NByqDESGLGIoY2SlgEZIVE+cTAhoIBovggcJ7x2zIIDpCOPPJiQ1Eycn" +
                "uPngq7ljSEgxl5NVBpJni47QZOhVKwuqpFgZi8FD/C4AghfISHjveAoNqNgNIXzAm+KJhi8ipAK3gVvqSKnFVXHxRk4CCowgJS8g" +
                "itA3bR25tD5xL+I0WQIyRDAV/EEh9c34+ICjQ9p8HHzualldLAj0Q6jVml9iwqsnVMIpgQBNvqlDHituMyEKmqcUjgwoRbU5yxum" +
                "iFiSJIYaMGXpJ4e6CAFa/BgiA1xejE4QVNyESDDUgQv/f9K5RUuooBNSH7xMulYBjgz7esgAoezwQASNBEKs0AsFsrBxT3B4njyY" +
                "KIn+HbtG4pGLpyyjgqMiohVFg/8cRoiYJIaA3o3fgtYPK7oNxYoUtZnSBjVqhyjqtwViJ9EQd5GsDC/3VRyHAOzhCWpmNh00qq3m" +
                "KnvBRYVMUGJE8nNnkNCUb1VYkisIyulaLaKhUNJ+eSNqIM2EjABUBWZ3bcMSL1OXOw8HFQGsoqEgt3LCgl1FANFMwKzgW9UrNaQT" +
                "xQt5kaYGOipHf8GDWJL0gmZUYmuquPKNbN3zKr1WE4wi0uZaA8zzQcnNOtnkGzABVEIQMMY8YqCCREpOqRACqE1GU6ZAO40kthBM" +
                "y1yj+pEbF9IDEOzG46ToBZaR1pqNzA+U9G4SNGk8MT89JErDoAIPbFxsm5IJlYwLVjAdzBRVha6Mp5siM74xbDyzRFlWLUbEqpco" +
                "0QABTJhjKbN71I+4Fo0Za4BPk+oBjq01QaUlQu5P5Du8qhmYU4fxksYtdufjGE1hD5+QGtCe+Ah4LrpA/cFLGqLh3bgUHFHJ9Fox" +
                "3h1QM6haMC4ROItWM2DgtyVs3IiUS+zQvETiZHSH+RygP4Dn2grIFwjKogAjHPbwIyjseWi7pSokMa36QEhBiYRM+zRDuzt0qZSY" +
                "IjAklq+EULUOyEnmSEYaf3twjIgfnWjp3Qj8blGHmcoXI7QqKpkHyMUFgZWhSBGoDigTZJG+nwdA4n2QFt/YutQtogMmnFRgCUxh" +
                "5kO5D4NPl4w+RbzkBxbpPmsiu18qh0OkaMb5GmMOhDZQNTSWDgg5givp7SpkNQQxcxBl/PA/D7FqACZciAZcaoQNjcxe4xCjqQSZ" +
                "fCBSxZjPxcSBCWq/4szJZJmR+Yi4Zhud7qDeo8sDXK80SgZhgSxae7hAqjYu2FQ5IvCU/1NNNagoXuGbAgDelwSdqAzWau6Xc5IX" +
                "FKg0UcLHW3kAqET8Ejz2HUJFIa0OMMRDC/GnKBFFkdh1AD2deDafYdWSTQ0IUFS1iKrY+ZrFfDKck1DExAlvRO1Bn81RsNq7Q1bc" +
                "VCewhFBOsZj5SaPRYQbFU+IZvncAZUalR9FEXhRUiSYM8CogdupG2LQITI6WZ0YkzaPKck52UN0ShwY0Mhi/HwIBGTAj5sKQohsG" +
                "pAhiSi/yTYVPPml0CH49k6qC8EwIRVdwWwEGEsMTAqeK26gSAsCgKb8LMTN4SRgkULMgx2Ohs2QHgxVCGROVZiRWqGIXZ9HUC3AC" +
                "XLlwOiAYXaAQcnGRpaZGCHzSjFm4BOyk4lCFpDtElAwCABeuykC3uRp+SsAJivnJAQGMbaDKLAWkw22r0kPO4UT9Y9tvXgAZYAEd" +
                "O7UaRHDWLKwFNpXXZQZTVRduJKjUYpDiVWNCjhXUGVs0hohkhY6SALxLBS1ArjIrxEYcGidmIQU7CB4BRq6o09BYKj1pM6HIpnk5" +
                "ut2swp1QSMQGGtynZihecyoQiYquqERo0hhGxsoNpw+Lv8sxl4ERKIZdr95fCQNBmSLG8djnaCuqfVBwhBRj1SzKRKxWi3ZvaCGK" +
                "szgi0JaloN0iVnFP8bjEOALCkGyafDENBdmhgeI1lyxV/2UILHVbQS1oE3J1gvdvucw2NjILrxyL4UXqlKS8oQZZiiZqJVOLChO0" +
                "VHkyRE+nwfDMRHTxkrMdKFXxRGD/u8HgkAdIosYaQ8oUu1q0J7FnQK0qopRAZ5S+llQMGyVAAavPGAYANHIkRVXgS3e5lnrpaal1" +
                "/MlEK66ZBg=="

        private val TEXT_FRAME: String =
            "KLUv/WAgTU2CAKpv0BQ8MGvbHMDAwMDAwMCAJQVUnBkxwnbrtmvWWrMvZtarwvd6qWWb39VVVZ2TvVT//992/832f9Z9lXBQAeUE" +
                "MAE+AUcBU4OolNP3UW0u566O6XNjV5fn7XKn83ub2GvfeV9ph6RCsnnjblqdubas6bnN0c8smnVIPFq1z/QF2vq193aUcXdYjeve" +
                "uM39urbjEOLOrDsbX4oyrLM3y5lVOw4+TIZjz9Fm9plx2py/Gne3WJta1zozS9IaVimGbXUXrnfWWXG46TQOt1bN/NuUQ3OG0b6m" +
                "zUNMrz1HNc6zbCuIr9WwNultDode2uwuykGvSo/hQoY8L6pNjur4mn1xpltvEAcucK69tfbbl7WyzR/Si/FAjBcSMhADgTmAuZCA" +
                "JYQNAghz7OW+Yavu+FXnW6OV3d5Z/rWcV0sx7stt1vqGZbXqEZmJSy4jNhOH/AGBSC4FXGkHV1PKcqVathvP13IbfTxy7VytJV3T" +
                "3CSOvt7Y3LAmF5eNyFZPqOzTZFxJ3Iq5zuysxB0mOneaxVWmzt4aSJS7xV3fezKlEP3zgEjOwRxy6g/KjT1Pq1HcweK2Bc70E0BA" +
                "5yPgQwH4x4KAB3hQoqhj6fMAmWLLvatn3NXe6PUAHzDgkz/0pR2FvrRSz7w347B5fB4fCKTeLveN8CiX/E3QYYQ6czt1CPhlWb5o" +
                "R1egGB3nUSBmKiwSZCRUHHDA4KJiUxGxwIFFd/OhJUKvsTY5hxgIY+HvAetszVqIO2TwzGB2gJgc//+AKKSV8dSs9y2qVR33kNy+" +
                "tDm6uq1oeu3OHYizNW+eJPKQQNVVkomvaz5KJs9cyvhSTq7TohxaMYqfsd0OL5JkSVCRJIqHHjcH1SAwFER1vmouPc8jp3ROvdPX" +
                "TphbVLfu6tvV1tX3ncdadyh3h2cr7mzrc2c9AVTrOJ/HG9ZGHAJRpx6RUI9EXgdjyOPxvE58VOnWoWDciRQjSaUioUnErAZ5jLDR" +
                "LNBQLNBImHig2WgwGFhIfwaoS6g33iCnjlvjtonfA3QOhVARCEV/D5oQNB32RMIJtg5jwrZuZ/Fxps+40onNa2RAh5DG2n0xCorO" +
                "pEOxdLirP5DNkgbNoK4x0Qw6eRbqFXapw74g1FidFxwGkoW/q/v6dIefBxU5zJ2FrIezlvSJfxyYWEQoaM2JzKuwi4foEvTaWYen" +
                "06cgdGiu3Sev9J4K+uRCFPRmnhJ3eBLTQJGTnCyXiTJpmEwXyiRGOVEumIqUcZpcKDE2WKLDKZpIAJHZ5MYcjv3VmcebMBeKZRIn" +
                "ipxYJOVwig3ysOESDyvwYQ4lhTgMJvUHA3fAuJjQUGgkGCjoPDnolfrqMq3Y3P6qwwndQSKxOlLGqKGRQV1CoMhfBM3LJUZLxTJV" +
                "KhQKxWWSFHntXSgs2KL5NsfM1VbIDiu1lXL6eq5Nr3mxZ9naDX9KKaMokjFK+XBKjPKCqcTIGxrkIRcCa2KskCrdOq37dtUG1Squ" +
                "jiIZI1MjA2MiYkFmg6GROBUnC/Sm+Gv/IibIU/16JGHEqt2mtQWsOjOm16ftyJsXyYC4bWrW1F2lOQPAJ4pkjJPnOexoZFB/Hnnq" +
                "4Z2rSgAP6c7WLFkzvZrr21l+lmnHJ5SFrMgnI3wUSncUJichhBhjcvI97PBdCGNzpfH8WFQVGFYp2EySBEBWsjutiljEHjRdtXNn" +
                "4pomN0p5qcQYfzOckWkGBsJos96OLnkwU8jCubcZyJgmiOCoAonU8FVLs0WvvlyEsb3WbT2eGXSPlmtzF+Zo7Zk1+w6VcgGE+6jD" +
                "6IOOOYZkRGYKkixjk1EYEBYZz2eEcdnzAXPRsZJgEAiEcIyBGJhBRBlikGFEGYnERESEKEkHE07BCQsGgN2tVWrh2nMqKvbDEjlo" +
                "C8GTIQFKH6dtqeexBuiP2dzj2GM1oqAey9AKkoVLhNOWQcKBbnfaeGBWxgIYPYEVYY6P+sAGH2X9+mXBYtJMREjmCu6IY8VPFLI8" +
                "pNWVV9UpRq8mrnxEM979ACWQc5RBnMcSg3EjN/CrXU1LQlyBn0Q0W+Jhd5KsbimkWWSGSq3A6izDVpht0BrP/QXiPrky0208wmMs" +
                "53ADcbep4eYaNUv0rm8QVtsWvBJpAoUpoMqc5XSqxbsEelr7IyBJ3xPphFEv/itnmTklmqhFaoj6GeUWNxSeXFcCl3RF/GYD2QxD" +
                "xj3+wVRQasBOZYGG/8NgcWGGhvrPcySOiO7NiUm/7aarKRQM22JI5W557nII6B5Ck6XMDtPeSJryDGEc1JwQwKn8xfZEknuSAxSp" +
                "4ErQ8Q2eaQ+MURfPJl6kuXgEfXiU5UqNB5pWrxo9xZrf0XWGZbKWqm31j+4jkiB3chSrIO6/A8+RN54hHPh/Mcf3D7Z4VjghjjvS" +
                "WGiFROP5LKnPQVCExXuD2VCk5XyMp8n2MMH/WkSSqgINrbQ4hk6CBKYsqwArw9pBigs9N6mvtpBUeFVthjROvMEFNjhxKcVoSGSk" +
                "ylQlT879q2LoVAA20+oG6ChzUNaYck8AI5eu6F2JGWRIqNmhRFdIbfLFD9U+qpom3wUnn0Z9Z+S5RxooCAj/QQnELKXFSNkfNawf" +
                "rQ4HBHtEeWQ+icomFKbgn2ONfPAYJL/BYiGRtnmyeJ8aTqx3P4tt/BWJsKbiZgzVuYYSCr0BQh1AI20xMGlu6hylfs5Yu6Q5m6MO" +
                "Ms3kIo3rRX8lB8nDzAn5ZuUwhe2GpCxBCZhgbtrVyIPZUPMBWE0GEkh9xxR/JnfnIrxvBHDNJvxvn7XGJTyvyNBaxAGM/YUW+rNt" +
                "9epsC3Fod1hP4zmn/DTkuSzzyIIkjUFtnHXgO+aPAdoma0HIDPEEVLHzWS/Qjq+yCLbX/VWX9QGZ/xRwk8iJDSqUhR97RseVy/aN" +
                "h6ArG7uOLRXYc3kXa+EuDdtsDTb7Et+FIGt74ywwlC5KPfdnbz++lqnh++csjRjJVVllEiiWjDbzgfKkF81rdKa5n8PSTNoOrxTG" +
                "27PlPS4KZH+DbCej2NpBi53SgqUwFjuIAJMlhAtl4wirzMKfovRcVMZWkuRLOsImIB+Mn2Arm9FJWU/NM/zEVebUy2HBu54xxnbM" +
                "NQlBvXFt7PMgxB860meB+jTj2sKP+LNSBOhvxE0QXo5R8mds0kKq65zXrdJKnpN7/XC6Y3A6ZHESeOcpzTFBN6ZG3tOnCcyX4ZRG" +
                "26njxHPM9CvhJAmMC3k3hZ0KKa2iJJGYhW3tITyB/5xGUgooWE5xSDfgiaW2fhyXSy3nEfF0iwIDdiKep4qST5HyaQWI02gQfGXt" +
                "ZCL5VSYhWOtDPw6B2Y9l8Jn8BBgm4mSYW/8doLXo4sn/2FSxiS7/z1yT/LpcN+ZazPMMiulAccCvb+vX8FmjEFexyxsClbgYzFyP" +
                "giEKKjohK3+Laf6YTTULV3DosUKDN7VEr5l+aDssBPaQtBpAT0o3jMJWA6A0gBYAb5uTZ7wmlvhT0UbLa2XTsLwRIvNdck2UE14g" +
                "eP3E2FUXjzNl4SKSb2MgNzkYIc3K9FefoLgi4feodFM/Khhf6ro+6ksolqQ6jLZx6fqON/0a6bYPi3keG1BDq4yKbHnvXQ5R95px" +
                "5Nd6kbHrb+9x6as+bxyfJ1LghsqIC03HbE8al8B3yFWAraJdJuy35tdrz6FPJUm2Cip9GJELay9mBZP03qDFIAHg6+GdbI4AfYIJ" +
                "Ztivlq5krjW2Dus7h8HX5VWekCkRJ5QEdmRoSQLZRl/hed6ZadIGR6SL6CscJxwF/Gu+CfETqdjpiCn+a/MHBzaUpkw9+RH2gJYg" +
                "QBbHgGRYGrepGTPMHpKt14/lsuqDaNN1ebT/OqPXSwa+sUEKHV4JBH5NDlLJdSj5BBbfYtozGbxAvPgwEE2cs+2L8dF/Vha95OA1" +
                "eW+xqJrm+VCsW1pTXHibyv3Lk5EuTCBJd2Ka6aBH+pe6EQe1HkiC3ShgJNAtWee5CowKf0li+vTfuhPtGNx+/KGPiGSOjSQRKFYT" +
                "/eBC1jcX7EX3v01EtG/XeJGoN9+OUgzUm4rTBoEB1HyHP3BiORnqbJ9bAyv8mCJ3LPm7KuA0y62oIy93Q9MhRrikeVvEkJDRRld4" +
                "AubE7jVuU+kJSZRDDs/AlGECdYJIQcqEPkDVLl7pGjocWGiqo2Sg/jjABJ+HMOISWh5tsF9e6inJajlCT/jlbTp/ViLQ5mPIgK0I" +
                "QBIYDK4sVR5OfrQGCFWCFuBGQKu0mJSaWRB1KWMPMMQjshXFekNHkTvBprQQ13agtULEccFKuENUAVg+paA2AZsn/VQAWUllVKJz" +
                "YuiTaa9hgRoP9nzHD0GAn5aI2axpuGGTzCSck8VUV5kLyVXOXbar3HUgq2O/lfMAtt1YglEQoSmMcRMVB6yPt5jjA1wrFDLu16KG" +
                "3283+zgRqnQS0/IosMHuWv4uqncuZtwXyVCxujVI5uFR0ypGI1Eb9WtYQugZeyMiLY6iS3B93ygayK88BZEncBWJUsmSDYrwqnds" +
                "NBfcBv9ltNDB684ASdqX71NhzaMZSldz1XKD3ayqgK6n7g5qBouAHRMTT3cZQMDSewHha5xFi3NeiKVr4XwIsi1+e0KpfLwlItTG" +
                "YmaLdG0pCanZEiQwNP5AkXmt45oIUpMNVBGniHG7jaByD5ibR53Wn6zSRgJctUoevPVkvVQ89ftCDrj7UlyNrMS/jPrMiZjHWHQK" +
                "fCYd+YzaYAaO8ciDEYMfgnKYSmjrIYy7+XcyIWcS3O8H4zUtNUqjxAybUiNMSWykuIUXBd0+INvAvxC7weCqUWNBZV1Zjkm18iVy" +
                "OOAJg6FmAeL8eiTKndBGdqZN7zpXol0aWMxnZBH1BzmQxdsLi0sp5qtAj698C/g5IE9L0mIRSqIFaUAN2LqgKfvTvu4WjsB6unXs" +
                "rWoCDg1xHwK4vdiTizQOAD0BEJapDAyqoPFay/wUT6rbOPIuGrDAYiOuY3Zlq8apQ5NkFhRrn3sIFvJTx7AAjDcH/sBtWP0QjFR8" +
                "WkR++eZ6x1NXITPnPnisTpmn8QWLOvwL3fgjuZDKXQaCuGQFWjzMC3vAqPNzHaHHcaI/HouOoybXgR3Xq9tZSpmhMqsajxw72S/U" +
                "gXuZaBwqXaP212ssJ1EL2L3raHiNkO0lPLELvS3zjVLOc2KfsQ6MDYDJ1YeBv9Vb25HZkZyx/u3XaXqhlmNLgr/51xAKGVnSiqkY" +
                "tnl/Mr2ea3WoAupZRiFxnh0fCgRqS5xIVI98MAdzsCmNA03DwUfpkpNRLC46r5EjfWE7jQbKhnTFwhL9OqYCQkAiXRP6JeMhVsZ8" +
                "8B9fus/5oTG0BFnRXtuTx78vgbaf2dB4C3dbJwYvkrbpYeLnYqmjuS6EdN684zzJXxbPBoRwyT8mp0wuALAmSW59h/+FhoX7ANxr" +
                "ray2kcIxzy7MG8OXjqL1gqvO+0qBgjaaC0c66bzPOI+WjXokERwwzh7UVmUualAnzupZ0EbDivnbRdizVVtMeSJ52XosWRnRSI3D" +
                "lBedvTi5KZNO6JuO9Qnv5CBahZr1EmE+BR/WeszxcR3iaOJKUc3Sw9W5eswCBK8yD/1nPOoG"

        private val SMALL_FRAME: String =
            "KLUv/SQ19QAAwGhlbGxvIG1hM2QgenN0ZCBpbnRlcm9wIAEA7D3HuiMQNw=="

        private val REP_FRAME: String =
            "KLUv/WSAQgUBAMBoZWxsbyBtYTNkIHpzdGQgaW50ZXJvcCABAJQNu88xdlZxeg=="
    }
}
