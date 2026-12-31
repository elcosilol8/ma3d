package dev.ma3d.cli

import dev.ma3d.assets.ContentHash
import java.io.File

/** Result of one CLI invocation: exit code plus lines for stdout. */
public data class CliResult(
    public val exitCode: Int,
    public val lines: List<String>,
)

/**
 * Ma3d command line: new / check / cook.
 *
 * A project is a directory with `ma3d.project` (name=...), `scripts/` and
 * `assets/`. Cooking writes `cooked/manifest.txt` with a content hash per
 * asset in sorted order, so two cooks of the same tree are byte-identical.
 */
public object Ma3dCli {
    public fun run(
        args: List<String>,
        workingDir: File,
        stdin: List<String> = emptyList(),
    ): CliResult {
        if (args.isEmpty()) return CliResult(2, listOf(usage()))
        return when (args[0]) {
            "new" -> newProject(args.drop(1), workingDir)
            "check" -> checkProject(args.drop(1), workingDir)
            "cook" -> cookProject(args.drop(1), workingDir)
            "rot" -> RotlangCommands.run(args.drop(1), workingDir, stdin)
            "run", "fmt", "test", "docs", "examples", "repl" ->
                RotlangCommands.run(args, workingDir, stdin)
            "help", "--help" -> CliResult(0, listOf(usage()) + RotlangCommands.usage())
            else -> CliResult(2, listOf("unknown command: ${args[0]}", usage()))
        }
    }

    public fun usage(): String = "usage: ma3d <new|check|cook|rot> [project-dir]"

    private fun newProject(
        args: List<String>,
        workingDir: File,
    ): CliResult {
        val name = args.firstOrNull() ?: return CliResult(2, listOf("new needs a project name"))
        require(name.matches(Regex("[A-Za-z0-9_-]+"))) { "invalid project name" }
        val dir = File(workingDir, name)
        if (dir.exists()) return CliResult(1, listOf("already exists: ${dir.path}"))
        File(dir, "scripts").mkdirs()
        File(dir, "assets").mkdirs()
        File(dir, "ma3d.project").writeText("name=$name\nversion=1\n")
        File(dir, "scripts/main.rot").writeText(
            "// $name entry script\n" +
                "let speed = 4.0\n" +
                "fn update(dt: Float) -> Float { return speed * dt }\n" +
                "fn main() { print(\"hello from $name\") }\n",
        )
        File(dir, "rot.toml").writeText(
            "[package]\nname = \"$name\"\nversion = \"0.1.0\"\nentry = \"scripts/main.rot\"\n",
        )
        File(dir, "tests").mkdirs()
        File(dir, "tests/main_test.rot").writeText(
            "fn testSpeed() { assertTrue(4.0 > 0.0) }\n",
        )
        File(dir, "README.md").writeText("# $name\n\nA Ma3d project. Cook with: ma3d cook .\n")
        return CliResult(0, listOf("created project $name at ${dir.path}"))
    }

    private fun projectDir(
        args: List<String>,
        workingDir: File,
    ): File = if (args.isEmpty()) workingDir else File(workingDir, args[0])

    private fun checkProject(
        args: List<String>,
        workingDir: File,
    ): CliResult {
        val dir = projectDir(args, workingDir)
        val problems = mutableListOf<String>()
        val descriptor = File(dir, "ma3d.project")
        if (!descriptor.isFile) {
            problems.add("missing ma3d.project")
        } else {
            val text = descriptor.readText()
            if (!text.lines().any { it.startsWith("name=") }) problems.add("ma3d.project has no name")
            if (!text.lines().any { it.startsWith("version=") }) problems.add("ma3d.project has no version")
        }
        if (!File(dir, "scripts").isDirectory) problems.add("missing scripts/")
        if (!File(dir, "assets").isDirectory) problems.add("missing assets/")
        val scriptsDir = File(dir, "scripts")
        if (scriptsDir.isDirectory) {
            val registry = dev.ma3d.rotlang.HostRegistry()
            dev.ma3d.rotlang.stdlib.RotlangStdlib
                .registerAll(registry)
            scriptsDir
                .walkTopDown()
                .filter { it.isFile && it.extension == "rot" }
                .sortedBy { it.path }
                .forEach { script ->
                    val result =
                        dev.ma3d.rotlang.vm.Rotlang.compile(
                            script.readText(),
                            registry,
                            dev.ma3d.rotlang.vm.CompileOptions(
                                moduleSource =
                                    dev.ma3d.rotlang.vm.FileModuleSource(
                                        scriptsDir.toPath(),
                                    ),
                            ),
                        )
                    if (result is dev.ma3d.rotlang.vm.CompileResult.Failed) {
                        result.errors.forEach { error ->
                            problems.add("${script.name}: $error")
                        }
                    }
                }
        }
        return if (problems.isEmpty()) {
            CliResult(0, listOf("project ok: ${dir.path}"))
        } else {
            CliResult(1, problems.map { "problem: $it" })
        }
    }

    private fun cookProject(
        args: List<String>,
        workingDir: File,
    ): CliResult {
        val dir = projectDir(args, workingDir)
        val check = checkProject(args, workingDir)
        if (check.exitCode != 0) return check
        val assetsDir = File(dir, "assets")
        val files =
            assetsDir
                .walkTopDown()
                .filter { it.isFile }
                .sortedBy { it.relativeTo(assetsDir).path }
                .toList()
        val cookedDir = File(dir, "cooked")
        cookedDir.mkdirs()
        val lines =
            files.map { file ->
                val relative = file.relativeTo(assetsDir).path
                val hash = ContentHash.of(file.readBytes())
                "$relative ${hash.hex} ${hash.byteLength}"
            }
        val scriptsDir = File(dir, "scripts")
        val scripts =
            scriptsDir
                .walkTopDown()
                .filter { it.isFile && it.extension == "rot" }
                .sortedBy { it.relativeTo(scriptsDir).path }
                .toList()
        val scriptLines =
            scripts.map { script ->
                val relative = script.relativeTo(scriptsDir).path
                val hash = ContentHash.of(script.readBytes())
                "script $relative ${hash.hex} ${hash.byteLength}"
            }
        File(cookedDir, "manifest.txt").writeText(
            (
                listOf("ma3d-cook v1", "assets=${files.size}", "scripts=${scripts.size}") +
                    lines + scriptLines
            ).joinToString("\n") + "\n",
        )
        return CliResult(
            0,
            listOf("cooked ${files.size} assets and ${scripts.size} scripts into ${cookedDir.path}"),
        )
    }
}

public fun main(args: Array<String>) {
    val stdin =
        if (args.any { it == "repl" }) {
            generateSequence { readlnOrNull() }.toList()
        } else {
            emptyList()
        }
    val result = Ma3dCli.run(args.toList(), File(System.getProperty("user.dir")), stdin)
    result.lines.forEach(::println)
    if (result.exitCode != 0) kotlin.system.exitProcess(result.exitCode)
}
