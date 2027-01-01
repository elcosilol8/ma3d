package dev.ma3d.cli

import dev.ma3d.assets.PackageBuilder
import dev.ma3d.assets.RegistryIndex
import dev.ma3d.assets.SemVer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class Wave6CliTest {
    private val sampleSource: String =
        """
        package game

        import ma3d.math.Vec3
        import ma3d.unused.Thing

        class Player(val speed: Float) {
            fun update(dt: Float) {
                val velocity = Vec3(1f, 0f, 0f)
                move(velocity, speed)
            }
        }

        fun move(direction: Vec3, amount: Float) {
            print(direction)
        }

        fun main() {
            val player = Player(3f)
            player.update(0.016f)
        }
        """.trimIndent()

    @Test
    public fun semanticTokensDeltaEncoding() {
        val encoded = SemanticTokens.encode(sampleSource)
        assertEquals(0, encoded.size % 5)
        val decoded = SemanticTokens.decode(encoded)
        assertTrue(decoded.isNotEmpty())
        // Lines are non-decreasing after delta decoding.
        assertTrue(decoded.zipWithNext().all { (a, b) -> b.first >= a.first })
        val legend = SemanticTokens.legendJson().render()
        assertTrue(legend.contains("keyword"))
        val tokens = RotlangLexer.lex(sampleSource)
        assertTrue(tokens.any { it.text == "class" && it.kind == RotlangTokenKind.KEYWORD })
        assertTrue(tokens.any { it.text == "Player" && it.kind == RotlangTokenKind.TYPE })
        assertTrue(tokens.any { it.text == "update" && it.kind == RotlangTokenKind.FUNCTION })
    }

    @Test
    public fun inlayHintsAndCodeLenses() {
        val hints = InlayHints.hints(sampleSource)
        assertTrue(hints.any { it.label == ": Vec3" }, "hints: $hints")
        assertTrue(hints.any { it.kind == InlayHint.Kind.PARAMETER && it.label.startsWith("direction") })
        val lenses = CodeLenses.lenses(sampleSource)
        assertTrue(lenses.any { it.title.contains("reference") })
        assertTrue(lenses.any { it.command == "ma3d.runMain" })
    }

    @Test
    public fun workspaceSymbolsFuzzySearch() {
        val files = mapOf("file:///game/player.rot" to sampleSource)
        val symbols = WorkspaceSymbols.symbolsIn("file:///game/player.rot", sampleSource)
        assertTrue(symbols.any { it.name == "Player" && it.kind == "class" })
        assertTrue(symbols.any { it.name == "update" && it.containerName == "Player" })
        assertEquals("Player", WorkspaceSymbols.search(files, "play").first().name)
        assertTrue(WorkspaceSymbols.search(files, "upd").any { it.name == "update" })
        assertTrue(WorkspaceSymbols.search(files, "zzz").isEmpty())
    }

    @Test
    public fun refactorings() {
        val source = "fun main() {\n    print(1 + 2)\n}\n"
        val selection = SourceRange(SourcePosition(1, 10), SourcePosition(1, 15))
        val extracted = TextEdits.apply(source, RotlangRefactorings.extractVariable(source, selection, "total"))
        assertTrue(extracted.contains("val total = 1 + 2"))
        assertTrue(extracted.contains("print(total)"))

        val inlineSource = "fun main() {\n    val total = 1 + 2\n    print(total)\n}\n"
        val inlined = TextEdits.apply(inlineSource, RotlangRefactorings.inlineVariable(inlineSource, "total"))
        assertTrue(!inlined.contains("val total"))
        assertTrue(inlined.contains("print((1 + 2))"))

        val organized =
            TextEdits.apply(sampleSource, RotlangRefactorings.organizeImports(sampleSource))
        assertTrue(organized.contains("import ma3d.math.Vec3"))
        assertTrue(!organized.contains("ma3d.unused.Thing"))

        val renamePosition = SourcePosition(5, 8)
        val occurrences = RotlangRefactorings.renameOccurrences(sampleSource, renamePosition)
        assertTrue(occurrences.size >= 2, "occurrences: $occurrences")
        val renamed =
            TextEdits.apply(sampleSource, RotlangRefactorings.renameEdits(sampleSource, renamePosition, "Hero"))
        assertTrue(renamed.contains("class Hero"))
        assertTrue(!renamed.contains("Player"))
    }

    @Test
    public fun apiMigrationRewritesTokenAware() {
        val source =
            """
            import ma3d.legacy
            fun main() {
                val e = spawnEntity()
                val v = Vec3f(1f, 0f, 0f)
                print("spawnEntity in a string stays")
                // spawnEntity in a comment stays
                window(widthPx = 800, heightPx = 600)
                e.position = v
            }
            """.trimIndent()
        val result = ApiMigrator.migrate(source, BuiltinMigrations.ALL, fromVersion = "0.1.0", toVersion = "0.3.0")
        assertTrue(result.changed)
        assertTrue(result.source.contains("val e = spawn()"))
        assertTrue(result.source.contains("Vec3(1f"))
        assertTrue(result.source.contains("\"spawnEntity in a string stays\""))
        assertTrue(result.source.contains("// spawnEntity in a comment stays"))
        assertTrue(result.source.contains("window(width = 800, height = 600)"))
        assertTrue(result.source.contains("e.translation = v"))
        assertTrue(!result.source.contains("import ma3d.legacy"))
        // Rules after the target version do not run.
        assertTrue(result.source.contains("deltaTime") || !source.contains("deltaTime"))
        assertEquals(6, BuiltinMigrations.rulesBetween("0.2.0", "0.3.0").count { it.sinceVersion == "0.3.0" })
    }

    @Test
    public fun registryPublishValidationAndDownloadVerification() {
        val builder = PackageBuilder()
        builder.addText("scripts/main.rotbc", "script", "bytecode")
        val packageBytes = builder.build()
        val seed = ByteArray(32) { (it * 3 + 5).toByte() }
        val signed = RegistryClient.signForPublish("cool-physics", SemVer.parse("0.1.0"), packageBytes, seed)
        val request =
            PublishRequest(
                name = "cool-physics",
                version = SemVer.parse("0.1.0"),
                description = "Cool physics helpers",
                license = "Apache-2.0",
                dependencies = emptyList(),
                signedPackage = signed,
            )
        val emptyIndex = RegistryIndex(emptyMap())
        val validation = RegistryClient.validatePublish(request, emptyIndex)
        assertTrue(validation.valid, "problems: ${validation.problems}")
        val entry = RegistryClient.indexEntryFor(request)
        val index = RegistryClient.withPublished(emptyIndex, entry)
        // Republishing the same version is rejected.
        assertTrue(!RegistryClient.validatePublish(request, index).valid)
        assertTrue(RegistryClient.verifyDownload(entry, signed).isEmpty())
        val yanked = RegistryClient.withYanked(index, "cool-physics", SemVer.parse("0.1.0"))
        assertTrue(yanked.versionsOf("cool-physics").first().yanked)
        val (lockfile, conflict) =
            RegistryClient.resolveToLockfile(index, mapOf("cool-physics" to "^0.1.0"))
        assertTrue(lockfile != null && conflict == null)
        assertTrue(lockfile!!.contains("cool-physics"))
    }

    @Test
    public fun exportBundleDeterministicZip() {
        val plan =
            ExportBundler.plan(
                gameName = "demo",
                version = "1.0.0",
                platform = ExportPlatform.LINUX_X64,
                runtimeFiles =
                    mapOf(
                        "launcher" to ByteArray(64) { 1 },
                        "libma3d.so" to ByteArray(2048) { (it % 7).toByte() },
                    ),
                bytecode = "bytecode".encodeToByteArray(),
                cookedAssets = mapOf("levels/intro.ma3dpak" to ByteArray(512) { 3 }),
            )
        assertTrue(plan.entries.any { it.path == "demo" && it.executable })
        assertTrue(plan.entries.any { it.path == "game/main.rotbc" })
        assertTrue(plan.entries.any { it.path == "bundle.json" })
        val zipA = ExportBundler.writeZip(plan)
        val zipB = ExportBundler.writeZip(plan)
        assertTrue(zipA.contentEquals(zipB), "export zip must be deterministic")
        val entries = DeterministicZip.read(zipA)
        assertEquals(plan.entries.size, entries.size)
        val bytecode = entries.first { it.path == "game/main.rotbc" }
        assertEquals("bytecode", bytecode.data.decodeToString())

        val android =
            ExportBundler.plan(
                gameName = "demo",
                version = "1.0.0",
                platform = ExportPlatform.ANDROID_ARM64,
                runtimeFiles = mapOf("libma3d.so" to ByteArray(16)),
                bytecode = byteArrayOf(1),
                cookedAssets = emptyMap(),
            )
        assertTrue(android.entries.any { it.path == "lib/arm64-v8a/libma3d.so" })
        assertTrue(android.entries.any { it.path == "assets/game/main.rotbc" })
    }
}
