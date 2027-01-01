package dev.ma3d.cli

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class ToolchainUnitsTest {
    private fun tempDir(): File = Files.createTempDirectory("ma3d-toolchain-units").toFile()

    @Test
    public fun jsonRenderingEscapesAndOrders() {
        val value =
            jsonObj(
                "name" to JsonValue.Str("a\"b\\c\nd"),
                "count" to JsonValue.Num(3),
                "ratio" to JsonValue.Real(0.5),
                "whole" to JsonValue.Real(2.0),
                "nan" to JsonValue.Real(Double.NaN),
                "flag" to JsonValue.Bool(true),
                "missing" to JsonValue.Null,
                "items" to jsonStrings(listOf("x", "y")),
                "empty" to JsonValue.Arr(emptyList()),
            )
        assertEquals(
            """{"name":"a\"b\\c\nd","count":3,"ratio":0.5,"whole":2,"nan":null,""" +
                """"flag":true,"missing":null,"items":["x","y"],"empty":[]}""",
            value.render(),
        )
        val pretty = jsonObj("a" to JsonValue.Arr(listOf(JsonValue.Num(1)))).renderPretty()
        assertTrue(pretty.contains("\n  \"a\": [\n    1\n  ]\n"))
        assertEquals("\"\\u0001\"", JsonValue.quote("\u0001"))
    }

    @Test
    public fun optionsParserForms() {
        val specs =
            listOf(
                OptionSpec("frames", takesValue = true, shortName = 'f', valueName = "N"),
                OptionSpec("strict"),
            )
        val parsed = Options.parse(listOf("proj", "--frames=60", "--strict"), specs)
        assertTrue(parsed.isValid, "errors: ${parsed.errors}")
        assertEquals(listOf("proj"), parsed.positional)
        assertEquals(60, parsed.intValue("frames"))
        assertTrue(parsed.hasFlag("strict"))

        val spaced = Options.parse(listOf("-f", "30"), specs)
        assertEquals(30, spaced.intValue("frames"))
        val terminated = Options.parse(listOf("--", "--strict"), specs)
        assertEquals(listOf("--strict"), terminated.positional)
        assertFalse(terminated.hasFlag("strict"))

        assertFalse(Options.parse(listOf("--nope"), specs).isValid)
        assertFalse(Options.parse(listOf("--frames"), specs).isValid)
        assertFalse(Options.parse(listOf("--strict=yes"), specs).isValid)
        assertFalse(Options.parse(listOf("-x"), specs).isValid)
        // Negative numbers are positional values, not options.
        val negative = Options.parse(listOf("--frames", "-3"), specs)
        assertEquals(-3, negative.intValue("frames"))
    }

    @Test
    public fun descriptorParsing() {
        val sink = DiagnosticSink()
        val descriptor =
            ProjectDescriptor.parse(
                "# comment\nname=demo\nversion=1\nentry=scripts/game.rot\ntemplate=3d\n",
                sink,
            )
        assertEquals("demo", descriptor.name)
        assertEquals(1, descriptor.version)
        assertEquals("scripts/game.rot", descriptor.entry)
        assertEquals("3d", descriptor.template)
        assertFalse(sink.build().hasErrors)

        val badSink = DiagnosticSink()
        val bad = ProjectDescriptor.parse("version=soon\nname=\n", badSink)
        assertNull(bad.version)
        assertNull(bad.name)
        assertEquals(ProjectDescriptor.DEFAULT_ENTRY, bad.entry)
        assertTrue(badSink.build().errors.any { it.code == "E202" })
    }

    @Test
    public fun projectDiscoveryAndInventorySorting() {
        val root = tempDir()
        val project = File(root, "demo")
        File(project, "scripts/sub").mkdirs()
        File(project, "assets").mkdirs()
        File(project, "ma3d.project").writeText("name=demo\nversion=1\n")
        File(project, "scripts/z.rot").writeText("fn z() {}\n")
        File(project, "scripts/sub/a.rot").writeText("fn a() {}\n")
        File(project, "scripts/notes.txt").writeText("not a script")
        File(project, "assets/b.txt").writeText("b")
        File(project, "assets/a.txt").writeText("a")

        assertEquals(project.absoluteFile, ProjectLayout.discover(File(project, "scripts/sub")))
        assertNull(ProjectLayout.discover(root))
        val loaded = Ma3dProject.load(project, DiagnosticSink())
        assertTrue(loaded != null)
        assertEquals(
            listOf("scripts/sub/a.rot", "scripts/z.rot"),
            loaded.scripts().map { loaded.relativePath(it) },
        )
        assertEquals(
            listOf("assets/a.txt", "assets/b.txt"),
            loaded.assets().map { loaded.relativePath(it) },
        )
    }

    @Test
    public fun doctorJavaVersions() {
        assertEquals(21, Doctor.javaMajor("21.0.13"))
        assertEquals(17, Doctor.javaMajor("17"))
        assertEquals(8, Doctor.javaMajor("1.8.0_412"))
        assertEquals(21, Doctor.javaMajor("21-ea"))
        assertNull(Doctor.javaMajor(null))
        assertNull(Doctor.javaMajor("unknown"))
    }

    @Test
    public fun doctorChecksWithInjectedEnvironment() {
        val root = tempDir()
        val missingSdk =
            Doctor.checks(
                root,
                env = mapOf("ANDROID_HOME" to File(root, "no-sdk").path),
                properties = mapOf("java.version" to "11.0.2", "os.name" to "Linux", "os.arch" to "amd64"),
            )
        assertTrue(missingSdk.any { it.name == "java" && it.status == DoctorStatus.FAIL })
        assertTrue(missingSdk.any { it.name == "android-sdk" && it.status == DoctorStatus.FAIL })
        assertTrue(missingSdk.any { it.name == "project" && it.status == DoctorStatus.WARN })

        val sdk = File(root, "sdk")
        File(sdk, "platform-tools").mkdirs()
        val healthy =
            Doctor.checks(
                root,
                env = mapOf("ANDROID_HOME" to sdk.path),
                properties = mapOf("java.version" to "21.0.13", "os.name" to "Linux", "os.arch" to "amd64"),
            )
        assertTrue(healthy.any { it.name == "java" && it.status == DoctorStatus.OK })
        assertTrue(healthy.any { it.name == "android-sdk" && it.status == DoctorStatus.OK })
        assertFalse(healthy.any { it.status == DoctorStatus.FAIL })
    }

    @Test
    public fun diagnosticsRendering() {
        val diagnostic = Diagnostic.error("E301", "boom", "scripts/main.rot", 4)
        assertEquals("error[E301] scripts/main.rot:4: boom", diagnostic.render())
        assertTrue("\"code\":\"E301\"" in diagnostic.toJson().render())
        val sink = DiagnosticSink()
        sink.warning("W101", "careful")
        sink.info("I101", "note")
        val diagnostics = sink.build()
        assertFalse(diagnostics.hasErrors)
        assertEquals("0 error(s), 1 warning(s)", diagnostics.summary())
    }

    @Test
    public fun helpSuggestionDistance() {
        assertEquals("check", Help.suggest("chek"))
        assertEquals("build", Help.suggest("biuld"))
        assertEquals("doctor", Help.suggest("docter"))
        assertNull(Help.suggest("frobnicate"))
    }
}
