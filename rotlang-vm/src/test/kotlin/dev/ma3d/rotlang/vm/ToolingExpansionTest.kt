package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.HostRegistry
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class ToolingExpansionTest {
    private fun runAt(
        source: String,
        level: Int,
    ): Pair<List<String>, String> {
        val module =
            ScriptModule(
                HostRegistry(),
                compileOptions = CompileOptions(optimizeLevel = level),
            )
        val load = module.load(source)
        if (load !is LoadResult.Ok) return module.output to "load:$load"
        if ("main" !in module.functionNames()) return module.output to "unit"
        return when (val result = module.call("main")) {
            is VmResult.Ok -> module.output to result.value.toString()
            is VmResult.Err -> module.output to "error:${result.error.message}"
        }
    }

    @Test
    public fun optimizerPreservesSemantics() {
        val programs =
            listOf(
                "fn main() { print(1 + 2 * 3) print(10 / 3) print(2 ** 8) }",
                "fn main() { let x = 5 print(x * 0 + 1) if (true) { print(\"a\") } else { print(\"b\") } }",
                "fn main() { var i = 0 while (i < 5) { i = i + 1 } print(i) }",
                "fn f(x) { return x + 1 } fn main() { print(f(1) + f(2)) }",
                "fn main() { print([1, 2, 3]) print(\"a\" + \"b\") print(1 < 2 && 3 < 4) }",
                "fn main() { try { throw 7 } catch (e) { print(e) } }",
                "fn main() { let xs = map([1, 2], fn(x) => x * 2) print(xs) }",
                "fn main() { print(match 3 { 1 -> \"a\", 3 -> \"c\", _ -> \"z\" }) }",
                "fn main() { var total = 0 for (i in 1..10) { if (i % 2 == 0) { total = total + i } } print(total) }",
                "fn main() { let unused = 42 print(\"done\") }",
                "fn main() { print(false && (1 / 0 == 0)) print(true || (1 / 0 == 0)) }",
                "fn main() { let x = null print(x ?: 9) print(x?.field) }",
            )
        for (program in programs) {
            val expected = runAt(program, 0)
            assertEquals(expected, runAt(program, 1), "level1: $program")
            assertEquals(expected, runAt(program, 2), "level2: $program")
        }
    }

    @Test
    public fun optimizerReportsStats() {
        val result =
            Rotlang.compile(
                "fn main() { print(1 + 2 + 3) if (false) { print(\"never\") } }",
                HostRegistry(),
                CompileOptions(optimizeLevel = 2),
            )
        assertTrue(result is CompileResult.Ok)
        val stats = (result as CompileResult.Ok).optimizerStats
        assertTrue(
            stats.constantsFolded > 0 || stats.branchesRemoved > 0,
            "stats: $stats",
        )
    }

    @Test
    public fun formatterIsIdempotentAndPreservesMeaning() {
        val messy = "fn   main( ){let x=1+2;if(x>2){print(x)}else{print(0)}print([1,2,3])}"
        val formatted = AstFormatter.formatSource(messy)
        assertNotNull(formatted)
        assertEquals(formatted, AstFormatter.formatSource(formatted))
        assertEquals(runAt(messy, 0), runAt(formatted, 0))
        val withMap =
            AstFormatter.formatSource(
                "fn main() { let p = {name: \"Ada\", hp: 30} print(p.name) }",
            )
        assertNotNull(withMap)
        assertEquals(withMap, AstFormatter.formatSource(withMap))
        assertNull(AstFormatter.formatSource("fn main( {"))
    }

    @Test
    public fun transpilerEmitsKotlin() {
        val kotlin =
            KotlinTranspiler.transpileSource(
                """
                let speed = 4.0
                fn update(dt: Float) -> Float { return speed * dt }
                fn main() {
                    let xs = map([1, 2, 3], fn(x) => x * 2)
                    print(xs)
                    print(match 2 { 1 -> "a", _ -> "z" })
                }
                """.trimIndent(),
                KotlinTranspiler.Options(objectName = "DemoScript"),
            )
        assertNotNull(kotlin)
        assertTrue("object DemoScript" in kotlin, kotlin)
        assertTrue("fun update" in kotlin)
        assertTrue("fun main" in kotlin)
        assertTrue("RotKt" in kotlin)
        assertNull(KotlinTranspiler.transpileSource("fn broken( {"))
    }

    @Test
    public fun lspFeatures() {
        val server = RotlangLanguageServer(HostRegistry())
        val uri = "file:///main.rot"
        val source =
            """
            let speed = 4.0
            fn update(dt) {
                return speed * dt
            }
            fn main() {
                print(update(2.0))
            }
            """.trimIndent()
        server.didOpen(uri, source)
        assertEquals(emptyList(), server.diagnostics(uri).filter { it.severity == 1 })
        val symbols = server.documentSymbols(uri)
        assertTrue(symbols.any { it.name == "speed" }, "symbols: $symbols")
        assertTrue(symbols.any { it.name == "update" })
        assertTrue(symbols.any { it.name == "main" })
        // Definition of `update` used on line 3 (0-based line 2).
        val definition = server.definition(uri, LspPosition(5, 12))
        assertNotNull(definition)
        assertEquals(1, definition.range.start.line)
        val references = server.references(uri, LspPosition(1, 4))
        assertTrue(references.size >= 2, "references: $references")
        val hover = server.hover(uri, LspPosition(1, 4))
        assertNotNull(hover)
        assertTrue("update" in hover.contents)
        val completions = server.completion(uri, LspPosition(5, 10))
        assertTrue(completions.any { it.label == "update" }, "completions: $completions")
        assertTrue(completions.any { it.label == "print" })
        val signature = server.signatureHelp(uri, LspPosition(5, 17))
        assertNotNull(signature)
        assertTrue(signature.label.isNotEmpty())
        val rename = server.rename(uri, LspPosition(1, 4), "tick")
        assertNotNull(rename)
        assertTrue(rename.size >= 2)
        assertTrue(server.foldingRanges(uri).isNotEmpty())
        assertTrue(server.semanticTokens(uri).isNotEmpty())
        server.formatting(uri)
        server.didClose(uri)
        assertEquals(emptyList(), server.diagnostics(uri))
    }

    @Test
    public fun lspDiagnosticsAndJsonRpc() {
        val server = RotlangLanguageServer(HostRegistry())
        val uri = "file:///bad.rot"
        server.didOpen(uri, "fn main() { let x: Int = \"text\" }")
        val diagnostics = server.diagnostics(uri)
        assertTrue(diagnostics.any { it.severity == 1 }, "diagnostics: $diagnostics")
        val response =
            server.handleJsonRpc(
                """{"jsonrpc":"2.0","id":1,"method":"textDocument/documentSymbol",""" +
                    """"params":{"textDocument":{"uri":"$uri"}}}""",
            )
        assertNotNull(response)
        assertTrue("\"result\"" in response, "response: $response")
        val unknown =
            server.handleJsonRpc(
                """{"jsonrpc":"2.0","id":2,"method":"nope/nope","params":{}}""",
            )
        assertNotNull(unknown)
        assertTrue("\"error\"" in unknown, "response: $unknown")
    }

    @Test
    public fun debuggerBreakpointsStepsAndEvaluate() {
        val source =
            """
            fn main() {
                var total = 0
                for (i in 1..3) {
                    total = total + i
                }
                print(total)
            }
            """.trimIndent()
        val session = RotlangDebugSession(HostRegistry())
        session.setBreakpoint(4)
        val run = session.run(source, "main")
        assertTrue(run.result is VmResult.Ok, "result: ${run.result}")
        assertTrue(run.stops.isNotEmpty(), "stops: ${run.stops}")
        val stop = run.stops.first()
        assertEquals(4, stop.line)
        assertTrue(stop.locals.containsKey("total"), "locals: ${stop.locals}")
        val evaluated = session.evaluate("total + 100", stop)
        assertTrue(
            evaluated is RotlangDebugSession.RotResult2.Ok,
            "eval: $evaluated",
        )
        val watches = session.watch(run, listOf("i"))
        assertTrue(watches.isNotEmpty() && watches.first().containsKey("i"))
        val continued = run.continueToBreakpoint(stop)
        assertNotNull(continued)
        assertEquals(4, continued.line)
        val stepped = run.stepForward(stop)
        assertNotNull(stepped)
        val back = run.stepBackward(stepped)
        assertNotNull(back)
        assertEquals(stop.index, back.index)
        assertEquals(listOf("6"), run.output)
    }

    @Test
    public fun replSession() {
        val repl = RotlangRepl(HostRegistry())
        assertTrue(repl.eval("let x = 40").lines.isEmpty())
        assertEquals(listOf("42"), repl.eval("x + 2").lines)
        repl.eval("fn double(v) { return v * 2 }")
        assertEquals(listOf("84"), repl.eval("double(x + 2)").lines)
        val type = repl.eval(":type x + 1")
        assertTrue(type.lines.any { "Int" in it }, "type: $type")
        assertTrue(repl.eval(":vars").lines.any { "x" in it })
        assertTrue(repl.eval(":fns").lines.any { "double" in it })
        val error = repl.eval("let broken = = 1")
        assertTrue(error.isError)
        // Session survives errors.
        assertEquals(listOf("40"), repl.eval("x").lines)
        val multiline = repl.eval("fn f() {")
        assertTrue(multiline.needsMoreInput)
        repl.eval("return 1")
        repl.eval("}")
        assertEquals(listOf("1"), repl.eval("f()").lines)
        assertTrue(repl.eval(":quit").shouldQuit)
    }

    @Test
    public fun packageManagerResolveAndLockfile() {
        val registry = InMemoryPackageRegistry()
        registry.publish("lib", "1.0.0", source = "export fn value() { return 1 }")
        registry.publish("lib", "1.2.0", source = "export fn value() { return 2 }")
        registry.publish("lib", "2.0.0", source = "export fn value() { return 3 }")
        registry.publish(
            "util",
            "0.3.0",
            dependencies = mapOf("lib" to "^1.0.0"),
            source = "export fn helper() { return 9 }",
        )
        val (root, errors) =
            PackageManifest.parse(
                """
                [package]
                name = "game"
                version = "0.1.0"
                [dependencies]
                util = "^0.3.0"
                lib = "^1.0.0"
                """.trimIndent(),
            )
        assertNotNull(root, "errors: $errors")
        val resolved = PackageResolver(registry).resolve(root)
        assertTrue(resolved is ResolveResult.Ok, "resolved: $resolved")
        val packages = (resolved as ResolveResult.Ok).packages
        assertEquals("1.2.0", packages.first { it.name == "lib" }.version.toString())
        val lockText = Lockfile.render(root, packages)
        val (parsed, parseErrors) = Lockfile.parse(lockText)
        assertNotNull(parsed, "parse errors: $parseErrors")
        assertEquals(packages.size, parsed.size)
        assertEquals(emptyList(), Lockfile.verify(parsed, registry))
        val plan = installPlan(packages, registry)
        val module =
            ScriptModule(
                HostRegistry(),
                compileOptions = CompileOptions(moduleSource = plan.moduleSource),
            )
        val load =
            module.load(
                "import { value } from \"lib\"\nfn main() { print(value()) }",
            )
        assertTrue(load is LoadResult.Ok, "load: $load")
        assertTrue(module.call("main") is VmResult.Ok)
        assertEquals(listOf("2"), module.output)
    }

    @Test
    public fun packageConflictExplained() {
        val registry = InMemoryPackageRegistry()
        registry.publish("lib", "1.0.0")
        registry.publish("lib", "2.0.0")
        val (root, _) =
            PackageManifest.parse(
                """
                [package]
                name = "game"
                version = "0.1.0"
                [dependencies]
                lib = "^1.0.0"
                other = "^1.0.0"
                """.trimIndent(),
            )
        assertNotNull(root)
        val resolved = PackageResolver(registry).resolve(root)
        assertTrue(resolved is ResolveResult.Conflict, "resolved: $resolved")
        assertTrue(
            (resolved as ResolveResult.Conflict).explanation.isNotBlank(),
        )
        val (bad, badErrors) = PackageManifest.parse("not a manifest")
        assertNull(bad)
        assertTrue(badErrors.isNotEmpty())
    }

    @Test
    public fun fuzzParserAndCheckerNeverCrash() {
        val random = Random(1234)
        val alphabet = "fnletvarifelsewhileforreturnprint(){}[];,=+-*/<>!&|\"0123456789 abcxyz._?:"
        repeat(400) {
            val length = random.nextInt(0, 80)
            val source =
                buildString {
                    repeat(length) { append(alphabet[random.nextInt(alphabet.length)]) }
                }
            // Must return a structured result, never throw.
            Rotlang.compile(source, HostRegistry())
            Rotlang.parse(source)
            AstFormatter.formatSource(source)
        }
        // Mutations of a valid program.
        val base = "fn main() { let xs = [1, 2, 3] for (x in xs) { print(x * 2) } }"
        repeat(400) {
            val chars = base.toCharArray()
            repeat(random.nextInt(1, 5)) {
                val index = random.nextInt(chars.size)
                chars[index] = alphabet[random.nextInt(alphabet.length)]
            }
            Rotlang.compile(String(chars), HostRegistry())
        }
    }

    @Test
    public fun generatedProgramsOptimizerProperty() {
        val random = Random(99)

        fun expr(depth: Int): String {
            if (depth == 0) return random.nextInt(0, 20).toString()
            return when (random.nextInt(5)) {
                0 -> "(${expr(depth - 1)} + ${expr(depth - 1)})"
                1 -> "(${expr(depth - 1)} * ${expr(depth - 1)})"
                2 -> "(${expr(depth - 1)} - ${expr(depth - 1)})"
                3 -> "(if (${expr(depth - 1)} > 5) { ${expr(depth - 1)} } else { ${expr(depth - 1)} })"
                else -> "abs(${expr(depth - 1)} - 10)"
            }
        }

        // Note: if is a statement in Rotlang; use ternary in expressions.
        fun safeExpr(depth: Int): String {
            if (depth == 0) return random.nextInt(0, 20).toString()
            return when (random.nextInt(5)) {
                0 -> "(${safeExpr(depth - 1)} + ${safeExpr(depth - 1)})"
                1 -> "(${safeExpr(depth - 1)} * ${safeExpr(depth - 1)})"
                2 -> "(${safeExpr(depth - 1)} - ${safeExpr(depth - 1)})"
                3 -> "(${safeExpr(depth - 1)} > 5 ? ${safeExpr(depth - 1)} : ${safeExpr(depth - 1)})"
                else -> "abs(${safeExpr(depth - 1)} - 10)"
            }
        }
        repeat(60) {
            val program = "fn main() { print(${safeExpr(3)}) }"
            assertEquals(runAt(program, 0), runAt(program, 2), program)
        }
        assertTrue(expr(1).isNotEmpty())
    }
}
