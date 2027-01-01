package dev.ma3d.assets

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class Wave6AssetsTest {
    private fun hexBytes(hex: String): ByteArray = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    @Test
    public fun sha512KnownVectors() {
        assertEquals(
            "cf83e1357eefb8bdf1542850d66d8007d620e4050b5715dc83f4a921d36ce9ce" +
                "47d0d13c5d85f2b0ff8318d2877eec2f63b931bd47417a81a538327af927da3e",
            Sha512.hexDigest(ByteArray(0)),
        )
        assertEquals(
            "ddaf35a193617abacc417349ae20413112e6fa4e89a97ea20a9eeee64b55d39a" +
                "2192992a274fc1a836ba3c23a3feebbd454d4423643ce80e2a9ac94fa54ca49f",
            Sha512.hexDigest("abc".encodeToByteArray()),
        )
    }

    @Test
    public fun ed25519Rfc8032Vector() {
        // RFC 8032 TEST 1: empty message.
        val seed = hexBytes("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
        val keyPair = Ed25519.keyPairFromSeed(seed)
        assertEquals(
            "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a",
            Encodings.hexEncode(keyPair.publicKey),
        )
        val signature = Ed25519.sign(keyPair, ByteArray(0))
        assertEquals(
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
                "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
            Encodings.hexEncode(signature),
        )
        assertTrue(Ed25519.verify(keyPair.publicKey, ByteArray(0), signature))
        assertFalse(Ed25519.verify(keyPair.publicKey, byteArrayOf(1), signature))
        val tampered = signature.copyOf()
        tampered[10] = (tampered[10] + 1).toByte()
        assertFalse(Ed25519.verify(keyPair.publicKey, ByteArray(0), tampered))
    }

    private fun samplePackage(version: Int): ByteArray {
        val builder = PackageBuilder()
        builder.addText("levels/intro.level", "level", "intro v$version " + "x".repeat(500))
        builder.addText("scripts/main.rotbc", "script", "bytecode-$version")
        if (version >= 2) {
            builder.addText("audio/theme.ogg", "audio", "fake-ogg")
        }
        if (version < 2) {
            builder.addText("old.txt", "data", "to be removed")
        }
        return builder.build()
    }

    @Test
    public fun signedPackageVerifiesAndDetectsTampering() {
        val seed = ByteArray(32) { (it * 7 + 1).toByte() }
        val keyPair = Ed25519.keyPairFromSeed(seed)
        val signed = PackageSigner.sign("demo-game", "1.0.0", samplePackage(1), keyPair)
        assertTrue(PackageSigner.verify(signed, listOf(keyPair.publicKey)).isEmpty())
        val otherKey = Ed25519.keyPairFromSeed(ByteArray(32) { 9 }).publicKey
        assertTrue(PackageSigner.verify(signed, listOf(otherKey)).isNotEmpty())
        val encoded = PackageSigner.encode(signed)
        val decoded = PackageSigner.decode(encoded)
        assertTrue(PackageSigner.verify(decoded).isEmpty())
        assertEquals("demo-game", decoded.manifest.packageName)
        // Same manifest, different payload: content check must catch it.
        val swapped = SignedPackage(samplePackage(2), signed.manifest, signed.publicKey, signed.signature)
        assertTrue(PackageSigner.verify(swapped).isNotEmpty())
        val parsed = PackageManifest.parse(signed.manifest.canonicalText())
        assertEquals(signed.manifest.digestHex(), parsed.digestHex())
    }

    @Test
    public fun packageDeltaAppliesAndRejectsWrongBase() {
        val base = samplePackage(1)
        val target = samplePackage(2)
        val delta = PackageDeltas.create("demo-game", "1.0.0", base, "demo-game", "2.0.0", target)
        assertEquals(listOf("audio/theme.ogg"), delta.added.map { it.path })
        assertEquals(listOf("old.txt"), delta.removed)
        assertTrue(delta.changed.isNotEmpty())
        val rebuilt = PackageDeltas.apply("demo-game", "1.0.0", base, delta)
        val rebuiltPackage = AssetPackage.read(rebuilt)
        val targetPackage = AssetPackage.read(target)
        assertEquals(targetPackage.paths().sorted(), rebuiltPackage.paths().sorted())
        for (path in targetPackage.paths()) {
            assertTrue(
                rebuiltPackage.extract(path).contentEquals(targetPackage.extract(path)),
                "entry $path differs after delta",
            )
        }
        val decodedDelta = PackageDelta.decode(delta.encode())
        assertEquals(delta.baseManifestDigest, decodedDelta.baseManifestDigest)
        assertFailsWith<BinaryFormatException> {
            PackageDeltas.apply("demo-game", "2.0.0", target, delta)
        }
    }

    @Test
    public fun semVerOrderingAndRequirements() {
        assertTrue(SemVer.parse("1.0.0-alpha") < SemVer.parse("1.0.0-alpha.1"))
        assertTrue(SemVer.parse("1.0.0-alpha.1") < SemVer.parse("1.0.0-alpha.beta"))
        assertTrue(SemVer.parse("1.0.0-beta") < SemVer.parse("1.0.0-beta.2"))
        assertTrue(SemVer.parse("1.0.0-rc.1") < SemVer.parse("1.0.0"))
        assertEquals("1.2.3", SemVer.parse("v1.2.3").toString())
        assertTrue(VersionRequirement.parse("^1.2.3").satisfiedBy(SemVer.parse("1.9.0")))
        assertFalse(VersionRequirement.parse("^1.2.3").satisfiedBy(SemVer.parse("2.0.0")))
        assertTrue(VersionRequirement.parse("^0.2.3").satisfiedBy(SemVer.parse("0.2.9")))
        assertFalse(VersionRequirement.parse("^0.2.3").satisfiedBy(SemVer.parse("0.3.0")))
        assertTrue(VersionRequirement.parse("~1.2.3").satisfiedBy(SemVer.parse("1.2.9")))
        assertFalse(VersionRequirement.parse("~1.2.3").satisfiedBy(SemVer.parse("1.3.0")))
        assertTrue(VersionRequirement.parse(">=1.0.0, <1.5.0").satisfiedBy(SemVer.parse("1.4.9")))
        assertFalse(VersionRequirement.parse("^1.0.0").satisfiedBy(SemVer.parse("1.5.0-beta")))
        assertTrue(VersionRequirement.parse("1.2.x").satisfiedBy(SemVer.parse("1.2.7")))
        assertTrue(VersionRequirement.parse("^1.0.0").conflictsWith(VersionRequirement.parse("^2.0.0")))
        assertFalse(VersionRequirement.parse("^1.0.0").conflictsWith(VersionRequirement.parse(">=1.5.0")))
    }

    private fun registryFixture(): RegistryIndex {
        fun entry(
            name: String,
            version: String,
            deps: List<PackageDependency> = emptyList(),
            yanked: Boolean = false,
        ) = RegistryPackageVersion(
            name = name,
            version = SemVer.parse(version),
            dependencies = deps,
            checksumSha256Hex = Sha256.hexDigest("$name@$version"),
            signerFingerprint = "0123456789abcdef",
            yanked = yanked,
            description = "$name package",
        )
        return RegistryIndex(
            mapOf(
                "physics" to listOf(entry("physics", "1.0.0"), entry("physics", "1.2.0"), entry("physics", "2.0.0")),
                "audio" to
                    listOf(
                        entry("audio", "1.0.0", listOf(PackageDependency("physics", VersionRequirement.parse("^1.0.0")))),
                        entry("audio", "1.1.0", listOf(PackageDependency("physics", VersionRequirement.parse("^2.0.0")))),
                    ),
                "game-kit" to
                    listOf(
                        entry(
                            "game-kit",
                            "0.3.0",
                            listOf(
                                PackageDependency("audio", VersionRequirement.parse("^1.0.0")),
                                PackageDependency("physics", VersionRequirement.parse("^1.0.0")),
                            ),
                        ),
                    ),
                "broken" to listOf(entry("broken", "1.0.0", yanked = true)),
            ),
        )
    }

    @Test
    public fun resolverBacktracksAndExplainsConflicts() {
        val index = registryFixture()
        val resolved =
            DependencyResolver.resolve(
                index,
                listOf(PackageDependency("game-kit", VersionRequirement.parse("^0.3.0"))),
            )
        assertTrue(resolved is ResolutionResult.Resolved)
        val selected = (resolved as ResolutionResult.Resolved).selected
        // audio 1.1 needs physics 2, game-kit pins physics 1: backtrack.
        assertEquals(SemVer.parse("1.0.0"), selected.getValue("audio").version)
        assertEquals(SemVer.parse("1.2.0"), selected.getValue("physics").version)
        val lockfile = resolved.lockfileText()
        assertTrue(lockfile.contains("name = \"physics\""))
        assertEquals(SemVer.parse("1.2.0"), DependencyResolver.parseLockfile(lockfile)["physics"])

        val conflict =
            DependencyResolver.resolve(
                index,
                listOf(
                    PackageDependency("physics", VersionRequirement.parse("^1.0.0")),
                    PackageDependency("audio", VersionRequirement.parse("=1.1.0")),
                ),
            )
        assertTrue(conflict is ResolutionResult.Conflict)
        assertTrue((conflict as ResolutionResult.Conflict).describe().contains("physics"))

        val yankedOnly =
            DependencyResolver.resolve(
                index,
                listOf(PackageDependency("broken", VersionRequirement.ANY)),
            )
        assertTrue(yankedOnly is ResolutionResult.Conflict)
    }

    @Test
    public fun registryIndexTextRoundTripAndSearch() {
        val index = registryFixture()
        val parsed = RegistryIndex.parseText(index.toText())
        assertEquals(index.packages.keys, parsed.packages.keys)
        assertEquals(3, parsed.versionsOf("physics").size)
        assertEquals(
            SemVer.parse("2.0.0"),
            parsed.versionsOf("physics").first().version,
        )
        assertEquals("physics", index.search("phys").first().name)
        assertTrue(PackageNames.isValid("@ma3d/physics-2d"))
        assertFalse(PackageNames.isValid("Physics 2D"))
    }
}
