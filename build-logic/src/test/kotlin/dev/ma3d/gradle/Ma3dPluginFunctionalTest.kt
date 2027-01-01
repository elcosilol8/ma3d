package dev.ma3d.gradle

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Functional tests: a real Gradle build applying `dev.ma3d` through
 * TestKit's plugin classpath, driving a fake toolchain (a single-file
 * Java program launched with the JDK, so the test is OS-independent)
 * that records its invocations and produces the outputs the real
 * toolchain would. This proves task wiring, argument passing and
 * up-to-date checking without needing the packaged `ma3d` binary.
 */
public class Ma3dPluginFunctionalTest {
    private fun tempDir(): File = Files.createTempDirectory("ma3d-plugin-functional").toFile()

    private fun writeFakeToolchain(dir: File): File {
        val fake = File(dir, "FakeToolchain.java")
        fake.writeText(
            """
            import java.io.File;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import java.nio.file.StandardOpenOption;
            import java.util.Arrays;

            public class FakeToolchain {
                public static void main(String[] args) throws Exception {
                    String log = System.getProperty("ma3d.fake.log");
                    if (log != null) {
                        Files.writeString(
                            Path.of(log),
                            String.join(" ", args) + "\n",
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                    }
                    String command = args[0];
                    if (command.equals("rot")) {
                        // rot fmt|test <file> [--write]
                        Path file = Path.of(args[2]);
                        if (args[1].equals("fmt") && !Arrays.asList(args).contains("--write")) {
                            System.out.print(Files.readString(file));
                        } else {
                            System.out.println("fake rot " + args[1] + " " + file.getFileName() + " ok");
                        }
                        return;
                    }
                    Path project = Path.of(args[1]);
                    System.out.println("fake ma3d " + command + " " + project.getFileName());
                    switch (command) {
                        case "check", "doctor", "info", "lock", "migrate", "run" -> { }
                        case "cook" -> {
                            Path cooked = project.resolve("cooked");
                            Files.createDirectories(cooked);
                            Files.writeString(cooked.resolve("manifest.txt"), "ma3d-cook v1\n");
                            Files.writeString(cooked.resolve("package.ma3dpak"), "pak");
                        }
                        case "build" -> {
                            Path cooked = project.resolve("cooked");
                            Files.createDirectories(cooked);
                            Files.writeString(cooked.resolve("manifest.txt"), "ma3d-cook v1\n");
                            String output = valueAfter(args, "--output");
                            Path out = output != null ? Path.of(output) : project.resolve("build");
                            Files.createDirectories(out);
                            Files.writeString(out.resolve("demo-game.ma3dpak"), "pak");
                            Files.writeString(out.resolve("build-report.json"), "{}\n");
                        }
                        case "export" -> {
                            String output = valueAfter(args, "--output");
                            Path out = Path.of(output);
                            Files.createDirectories(out.resolve("src"));
                            Files.writeString(out.resolve("src/lib.rs"), "// generated\n");
                            Files.writeString(out.resolve("export-report.json"), "{}\n");
                            if (!Arrays.asList(args).contains("--emit-only")) {
                                Files.writeString(out.resolve("libdemo_game.so"), "native");
                            }
                        }
                        case "clean" -> { }
                        default -> {
                            System.out.println("unknown command: " + command);
                            System.exit(2);
                        }
                    }
                }

                private static String valueAfter(String[] args, String flag) {
                    for (int i = 0; i + 1 < args.length; i++) {
                        if (args[i].equals(flag)) return args[i + 1];
                    }
                    return null;
                }
            }
            """.trimIndent(),
        )
        return fake
    }

    private fun writeGameProject(dir: File) {
        File(dir, "settings.gradle.kts").writeText("rootProject.name = \"demo-game\"\n")
        File(dir, "ma3d.rot").writeText(
            """
            project {
                schema = 1
                name = "demo-game"
                entry = "scripts/main.rot"
            }
            build {
                output = "build"
            }
            """.trimIndent(),
        )
        File(dir, "scripts").mkdirs()
        File(dir, "scripts/main.rot").writeText("fun main() { print(1) }\n")
        File(dir, "assets").mkdirs()
        File(dir, "assets/readme.txt").writeText("asset")
        File(dir, "tests").mkdirs()
        File(dir, "tests/main_test.rot").writeText("fun testOk() { assertTrue(true) }\n")
    }

    private fun writeBuildScript(
        dir: File,
        fakeToolchain: File,
        logFile: File,
        extraExtension: String = "",
    ) {
        val javaHome = System.getProperty("java.home")
        val java = File(javaHome, "bin/java").absolutePath.replace("\\", "\\\\")
        val fake = fakeToolchain.absolutePath.replace("\\", "\\\\")
        val log = logFile.absolutePath.replace("\\", "\\\\")
        File(dir, "build.gradle.kts").writeText(
            """
            plugins {
                id("dev.ma3d")
            }

            ma3d {
                toolchainCommand.set(
                    listOf("$java", "-Dma3d.fake.log=$log", "$fake"),
                )
                $extraExtension
            }
            """.trimIndent(),
        )
    }

    private fun runner(dir: File): GradleRunner =
        GradleRunner
            .create()
            .withProjectDir(dir)
            .withPluginClasspath()
            .withEnvironment(mapOf("JAVA_HOME" to System.getProperty("java.home")))

    @Test
    public fun buildLifecycleRunsCheckCookBuildAndIsUpToDate() {
        val dir = tempDir()
        writeGameProject(dir)
        val log = File(dir, "toolchain.log")
        writeBuildScript(dir, writeFakeToolchain(dir), log)

        val first = runner(dir).withArguments("build", "--console=plain").build()
        assertEquals(TaskOutcome.SUCCESS, first.task(":ma3dCheck")?.outcome, first.output)
        assertEquals(TaskOutcome.SUCCESS, first.task(":ma3dBuild")?.outcome, first.output)
        assertTrue(File(dir, "build/demo-game.ma3dpak").isFile)
        assertTrue(File(dir, "build/build-report.json").isFile)
        assertTrue(File(dir, "cooked/manifest.txt").isFile)
        val invocations = log.readLines()
        assertTrue(invocations.any { it.startsWith("check ") }, "invocations: $invocations")
        assertTrue(invocations.any { it.startsWith("build ") }, "invocations: $invocations")
        assertTrue(invocations.any { it.startsWith("rot test ") }, "check runs Rotlang tests: $invocations")

        val second = runner(dir).withArguments("build", "--console=plain").build()
        assertEquals(TaskOutcome.UP_TO_DATE, second.task(":ma3dCheck")?.outcome, second.output)
        assertEquals(TaskOutcome.UP_TO_DATE, second.task(":ma3dBuild")?.outcome, second.output)
        assertEquals(invocations.size, log.readLines().size, "no toolchain run when up-to-date")

        // Touching a script invalidates check and build.
        File(dir, "scripts/main.rot").writeText("fun main() { print(2) }\n")
        val third = runner(dir).withArguments("build", "--console=plain").build()
        assertEquals(TaskOutcome.SUCCESS, third.task(":ma3dCheck")?.outcome, third.output)
        assertEquals(TaskOutcome.SUCCESS, third.task(":ma3dBuild")?.outcome, third.output)
    }

    @Test
    public fun runCookExportDoctorTasksInvokeToolchain() {
        val dir = tempDir()
        writeGameProject(dir)
        val log = File(dir, "toolchain.log")
        writeBuildScript(
            dir,
            writeFakeToolchain(dir),
            log,
            extraExtension =
                """
                run { frames.set(120) }
                export {
                    target.set("linux")
                    profile.set("release")
                }
                """.trimIndent(),
        )
        val result =
            runner(dir)
                .withArguments(
                    "ma3dCook",
                    "ma3dRun",
                    "ma3dExport",
                    "ma3dDoctor",
                    "ma3dFmt",
                    "ma3dTest",
                    "--console=plain",
                ).build()
        for (task in listOf(":ma3dCook", ":ma3dRun", ":ma3dExport", ":ma3dDoctor", ":ma3dFmt", ":ma3dTest")) {
            assertEquals(TaskOutcome.SUCCESS, result.task(task)?.outcome, result.output)
        }
        assertTrue(File(dir, "cooked/package.ma3dpak").isFile)
        assertTrue(File(dir, "build/export/linux/libdemo_game.so").isFile)
        val invocations = log.readLines()
        assertTrue(invocations.any { it.startsWith("run ") && "--frames 120" in it }, "$invocations")
        assertTrue(
            invocations.any { it.startsWith("export ") && "--target linux" in it && "--profile release" in it },
            "$invocations",
        )
        assertTrue(invocations.any { it.startsWith("doctor ") }, "$invocations")
        assertTrue(invocations.any { it.startsWith("rot fmt ") }, "$invocations")
        assertTrue(invocations.any { it.startsWith("rot test ") && "main_test.rot" in it }, "$invocations")

        // Export is up-to-date on a second run; run/doctor always execute.
        val second =
            runner(dir).withArguments("ma3dExport", "ma3dRun", "--console=plain").build()
        assertEquals(TaskOutcome.UP_TO_DATE, second.task(":ma3dExport")?.outcome, second.output)
        assertEquals(TaskOutcome.SUCCESS, second.task(":ma3dRun")?.outcome, second.output)
    }

    @Test
    public fun missingToolchainFailsWithGuidance() {
        val dir = tempDir()
        writeGameProject(dir)
        File(dir, "build.gradle.kts").writeText(
            """
            plugins {
                id("dev.ma3d")
            }

            ma3d {
                toolchainCommand.set(listOf("ma3d-definitely-not-installed-xyz"))
            }
            """.trimIndent(),
        )
        val result = runner(dir).withArguments("ma3dCheck", "--console=plain").buildAndFail()
        assertTrue("Could not launch the Ma3d Toolchain" in result.output, result.output)
        assertTrue("MA3D_TOOLCHAIN" in result.output, result.output)
    }

    @Test
    public fun toolchainFailureFailsTheBuild() {
        val dir = tempDir()
        writeGameProject(dir)
        val log = File(dir, "toolchain.log")
        // The fake exits 2 for unknown commands; point check at a
        // command the fake rejects by using a wrapper argument trick:
        // toolchainCommand prefix ends with an extra arg the fake sees
        // as its command. Simpler: use `clean` via ma3dClean after
        // making the fake fail through a bogus first argument.
        val fake = writeFakeToolchain(dir)
        val java = File(System.getProperty("java.home"), "bin/java").absolutePath
        File(dir, "build.gradle.kts").writeText(
            """
            plugins {
                id("dev.ma3d")
            }

            ma3d {
                toolchainCommand.set(
                    listOf(
                        "${java.replace("\\", "\\\\")}",
                        "-Dma3d.fake.log=${log.absolutePath.replace("\\", "\\\\")}",
                        "${fake.absolutePath.replace("\\", "\\\\")}",
                        "bogus-command",
                    ),
                )
            }
            """.trimIndent(),
        )
        val result = runner(dir).withArguments("ma3dCheck", "--console=plain").buildAndFail()
        assertTrue("failed with exit code 2" in result.output, result.output)
    }
}
