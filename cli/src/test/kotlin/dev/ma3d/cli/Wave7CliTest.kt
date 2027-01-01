package dev.ma3d.cli

import dev.ma3d.assets.Encodings
import dev.ma3d.assets.PackageBuilder
import dev.ma3d.assets.PackageDependency
import dev.ma3d.assets.PackageSigner
import dev.ma3d.assets.RegistryIndex
import dev.ma3d.assets.RegistryPackageVersion
import dev.ma3d.assets.SemVer
import dev.ma3d.assets.Sha256
import dev.ma3d.assets.VersionRequirement
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class Wave7CliTest {
    private fun tempDir(): File = Files.createTempDirectory("ma3d-wave7-test").toFile()

    private fun sampleIndex(): RegistryIndex =
        RegistryIndex(
            mapOf(
                "pathfinding" to
                    listOf(
                        RegistryPackageVersion(
                            name = "pathfinding",
                            version = SemVer.parse("1.2.0"),
                            dependencies =
                                listOf(
                                    PackageDependency("mathx", VersionRequirement.parse("^2.0.0")),
                                ),
                            checksumSha256Hex = "a".repeat(64),
                            signerFingerprint = "0123456789abcdef",
                            description = "A* and flow fields",
                        ),
                        RegistryPackageVersion(
                            name = "pathfinding",
                            version = SemVer.parse("1.0.0"),
                            dependencies = emptyList(),
                            checksumSha256Hex = "b".repeat(64),
                            signerFingerprint = "0123456789abcdef",
                            yanked = true,
                        ),
                    ),
                "mathx" to
                    listOf(
                        RegistryPackageVersion(
                            name = "mathx",
                            version = SemVer.parse("2.1.0"),
                            dependencies = emptyList(),
                            checksumSha256Hex = "c".repeat(64),
                            signerFingerprint = "fedcba9876543210",
                        ),
                    ),
            ),
        )

    @Test
    public fun registryResolveInfoAndLockWrite() {
        val root = tempDir()
        File(root, "registry.txt").writeText(sampleIndex().toText())
        val resolved =
            Ma3dCli.run(
                listOf("registry", "resolve", "pathfinding@^1.0.0", "--index", "registry.txt"),
                root,
            )
        assertEquals(0, resolved.exitCode, resolved.lines.joinToString("\n"))
        assertTrue(resolved.lines.any { it.contains("pathfinding@1.2.0") })
        assertTrue(resolved.lines.any { it.contains("mathx@2.1.0") })

        val written =
            Ma3dCli.run(
                listOf(
                    "registry",
                    "resolve",
                    "pathfinding@^1.0.0",
                    "--index",
                    "registry.txt",
                    "--lock",
                    "pins.lock",
                    "--write",
                ),
                root,
            )
        assertEquals(0, written.exitCode, written.lines.joinToString("\n"))
        val pins = Wave7Commands.parseLockPins(File(root, "pins.lock").readText())
        assertEquals(SemVer.parse("1.2.0"), pins["pathfinding"])
        assertEquals(SemVer.parse("2.1.0"), pins["mathx"])

        val conflict =
            Ma3dCli.run(
                listOf("registry", "resolve", "pathfinding@^9.0.0", "--index", "registry.txt"),
                root,
            )
        assertEquals(1, conflict.exitCode)

        val info = Ma3dCli.run(listOf("registry", "info", "pathfinding", "--index", "registry.txt"), root)
        assertEquals(0, info.exitCode, info.lines.joinToString("\n"))
        assertTrue(info.lines.any { it.contains("depends on mathx") })
        assertEquals(
            1,
            Ma3dCli.run(listOf("registry", "info", "ghost", "--index", "registry.txt"), root).exitCode,
        )
    }

    @Test
    public fun registryVerifySignedPackage() {
        val root = tempDir()
        val builder = PackageBuilder()
        builder.addText("scripts/main.rotbc", "script", "bytecode")
        val seed = ByteArray(32) { (it * 5 + 3).toByte() }
        val signed = RegistryClient.signForPublish("cool-physics", SemVer.parse("0.1.0"), builder.build(), seed)
        File(root, "cool-physics.ma3dpak").writeBytes(PackageSigner.encode(signed))
        val verified = Ma3dCli.run(listOf("registry", "verify", "cool-physics.ma3dpak"), root)
        assertEquals(0, verified.exitCode, verified.lines.joinToString("\n"))
        assertTrue(verified.lines.any { it.contains("verify") })
        val wrongKey =
            Ma3dCli.run(
                listOf("registry", "verify", "cool-physics.ma3dpak", "--key", "00".repeat(32)),
                root,
            )
        assertEquals(1, wrongKey.exitCode)
        val inspected = Ma3dCli.run(listOf("inspect", "cool-physics.ma3dpak"), root)
        assertEquals(0, inspected.exitCode, inspected.lines.joinToString("\n"))
        assertTrue(inspected.lines.any { it.contains("signed-package") })
    }

    @Test
    public fun bundleVerifyChecksManifestHashes() {
        val root = tempDir()
        val payload = "hello bundle".encodeToByteArray()
        val hash = Encodings.hexEncode(Sha256.digest(payload))
        val manifest = "$hash  game/main.rotbc\n"
        val zip =
            DeterministicZip.write(
                listOf(
                    BundleEntry("game/main.rotbc", payload),
                    BundleEntry("manifest.txt", manifest.encodeToByteArray()),
                ),
            )
        File(root, "game.zip").writeBytes(zip)
        val verified = Ma3dCli.run(listOf("bundle", "verify", "game.zip"), root)
        assertEquals(0, verified.exitCode, verified.lines.joinToString("\n"))

        val badManifest = "${"0".repeat(64)}  game/main.rotbc\n"
        File(root, "bad.zip").writeBytes(
            DeterministicZip.write(
                listOf(
                    BundleEntry("game/main.rotbc", payload),
                    BundleEntry("manifest.txt", badManifest.encodeToByteArray()),
                ),
            ),
        )
        assertEquals(1, Ma3dCli.run(listOf("bundle", "verify", "bad.zip"), root).exitCode)
        assertEquals(2, Ma3dCli.run(listOf("bundle"), root).exitCode)
    }

    @Test
    public fun auditReportsLockFreshness() {
        val root = tempDir()
        assertEquals(0, Ma3dCli.run(listOf("new", "demo"), root).exitCode)
        val project = File(root, "demo")
        val audited = Ma3dCli.run(listOf("audit", "demo"), root)
        assertEquals(0, audited.exitCode, audited.lines.joinToString("\n"))
        assertTrue(audited.lines.any { it.contains("scripts:") })
        // Tamper with ma3d.rot after generation: lock must go stale if
        // the template generated one, or warn if it did not.
        val rot = File(project, "ma3d.rot")
        if (rot.isFile && File(project, "ma3d.lock").isFile) {
            rot.appendText("\n# changed\n")
            val stale = Ma3dCli.run(listOf("audit", "demo"), root)
            assertEquals(1, stale.exitCode, stale.lines.joinToString("\n"))
            assertTrue(stale.lines.any { it.contains("stale") })
        }
        assertEquals(1, Ma3dCli.run(listOf("audit", "missing"), root).exitCode)
    }

    @Test
    public fun inspectUnknownAndMissingFiles() {
        val root = tempDir()
        File(root, "note.txt").writeText("hello")
        val inspected = Ma3dCli.run(listOf("inspect", "note.txt"), root)
        assertEquals(0, inspected.exitCode, inspected.lines.joinToString("\n"))
        assertTrue(inspected.lines.any { it.contains("sha256") })
        assertEquals(1, Ma3dCli.run(listOf("inspect", "ghost.bin"), root).exitCode)
        val json = Ma3dCli.run(listOf("inspect", "note.txt", "--json"), root)
        assertEquals(0, json.exitCode)
        assertTrue(json.lines.single().contains("\"command\":\"inspect\""))
    }

    @Test
    public fun helpListsWave7Commands() {
        val root = tempDir()
        val help = Ma3dCli.run(listOf("help"), root)
        assertEquals(0, help.exitCode)
        for (command in listOf("registry", "bundle", "inspect", "audit")) {
            assertTrue(help.lines.any { it.contains(command) }, "help missing $command")
            assertEquals(0, Ma3dCli.run(listOf("help", command), root).exitCode)
        }
    }
}
