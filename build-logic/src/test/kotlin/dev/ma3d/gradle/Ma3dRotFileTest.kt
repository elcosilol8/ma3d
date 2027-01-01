package dev.ma3d.gradle

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class Ma3dRotFileTest {
    private val sample: String =
        """
        // ma3d.rot — Ma3d project file (ADR-0011).
        project {
            schema = 1
            name = "demo-game"
            version = "0.2.0"
            entry = "scripts/main.rot"
        }

        window {
            title = "Demo \"Game\""
            width = 1920
            height = 1080
            fullscreen = false
        }

        render {
            backend = "vulkan"
            msaa = 4
        }

        targets {
            desktop {
                enabled = true
            }
            android {
                enabled = true
                minSdk = 26
                applicationId = "dev.example.demo"
            }
        }

        assets {
            include = ["assets/**", "data/*.json"]
            compression = "deflate"
        }

        dependencies {
            rotlang("physics-extras", "1.2.0")
            rotlang("ui-kit", "0.9.1")
        }

        build {
            output = "dist"
            cook = true
            exportDesktop = true
            exportAndroid = false
        }

        profiles {
            debug {
                optimize = 0
                debugSymbols = true
            }
            release {
                optimize = 2
                debugSymbols = false
            }
        }
        """.trimIndent()

    @Test
    public fun parsesDeclarativeProjectFile() {
        val file = Ma3dRotFile.parse(sample)
        assertEquals(1, file.schema)
        assertEquals("demo-game", file.name)
        assertEquals("0.2.0", file.version)
        assertEquals("scripts/main.rot", file.entry)
        assertEquals("Demo \"Game\"", file.windowTitle)
        assertEquals(1920, file.windowWidth)
        assertEquals(1080, file.windowHeight)
        assertEquals("vulkan", file.renderBackend)
        assertEquals(true, file.desktopEnabled)
        assertEquals(true, file.androidEnabled)
        assertEquals("dev.example.demo", file.androidApplicationId)
        assertEquals(listOf("assets/**", "data/*.json"), file.assetsInclude)
        assertEquals("deflate", file.assetsCompression)
        assertEquals("dist", file.buildOutput)
        assertEquals(true, file.buildCook)
        assertEquals(true, file.exportDesktop)
        assertEquals(false, file.exportAndroid)
        assertEquals(
            listOf("physics-extras" to "1.2.0", "ui-kit" to "0.9.1"),
            file.dependencies,
        )
        assertEquals(2, file.profiles.size)
        assertEquals(Ma3dRotFile.Profile("debug", optimize = 0, debugSymbols = true), file.profile("debug"))
        assertEquals(Ma3dRotFile.Profile("release", optimize = 2, debugSymbols = false), file.profile("release"))
        assertNull(file.profile("missing"))
        assertTrue(file.warnings.isEmpty(), "warnings: ${file.warnings}")
    }

    @Test
    public fun unknownSectionsAndKeysWarnInsteadOfFailing() {
        val file =
            Ma3dRotFile.parse(
                """
                project {
                    name = "demo"
                    futureKey = "x"
                }
                holograms {
                    enabled = true
                }
                """.trimIndent(),
            )
        assertEquals("demo", file.name)
        assertTrue(file.warnings.any { "futureKey" in it }, "warnings: ${file.warnings}")
        assertTrue(file.warnings.any { "holograms" in it }, "warnings: ${file.warnings}")
    }

    @Test
    public fun malformedInputDegradesToWarnings() {
        val file = Ma3dRotFile.parse("project { name = ")
        assertNull(file.name)
        val empty = Ma3dRotFile.parse("")
        assertNull(empty.name)
        assertTrue(empty.profiles.isEmpty())
        val garbage = Ma3dRotFile.parse("@@@ }}} fun main() { print(1) }")
        assertNull(garbage.name)
    }

    @Test
    public fun commentsAndNumbers() {
        val file =
            Ma3dRotFile.parse(
                """
                /* block
                   comment */
                physics {
                    gravity = [0.0, -9.8, 0.0]
                    tickRate = 60
                }
                # hash comment
                project { name = "demo" } // trailing
                """.trimIndent(),
            )
        assertEquals("demo", file.name)
        assertTrue(file.warnings.isEmpty(), "warnings: ${file.warnings}")
    }

    @Test
    public fun readReturnsNullWhenMissing() {
        val dir = Files.createTempDirectory("ma3d-rotfile-test").toFile()
        assertNull(Ma3dRotFile.read(File(dir, "ma3d.rot")))
        val present = File(dir, "ma3d.rot")
        present.writeText("project { name = \"demo\" }\n")
        assertEquals("demo", Ma3dRotFile.read(present)?.name)
    }
}
