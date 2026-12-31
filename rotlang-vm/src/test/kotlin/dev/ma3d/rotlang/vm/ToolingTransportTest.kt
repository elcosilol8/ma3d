package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.HostRegistry
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

public class ToolingTransportTest {
    @Test
    public fun framingRoundTrip() {
        val output = ByteArrayOutputStream()
        LspTransport.writeMessage(output, """{"jsonrpc":"2.0","method":"initialize","id":1}""")
        LspTransport.writeMessage(output, """{"jsonrpc":"2.0","method":"exit"}""")
        val input = ByteArrayInputStream(output.toByteArray())
        assertEquals(
            """{"jsonrpc":"2.0","method":"initialize","id":1}""",
            LspTransport.readMessage(input),
        )
        assertEquals("""{"jsonrpc":"2.0","method":"exit"}""", LspTransport.readMessage(input))
        assertEquals(null, LspTransport.readMessage(input))
    }

    @Test
    public fun framingHandlesUtf8AndExtraHeaders() {
        val body = """{"method":"hover","params":{"text":"niño ✓"}}"""
        val bytes = body.toByteArray(Charsets.UTF_8)
        val framed =
            "Content-Type: application/vscode-jsonrpc; charset=utf-8\r\n" +
                "content-length: ${bytes.size}\r\n\r\n"
        val input = ByteArrayInputStream(framed.toByteArray(Charsets.US_ASCII) + bytes)
        assertEquals(body, LspTransport.readMessage(input))
        assertEquals("hover", LspTransport.methodOf(body))
        assertEquals(null, LspTransport.methodOf("not json"))
    }

    @Test
    public fun framingRejectsMalformedInput() {
        assertFailsWith<IllegalStateException> {
            LspTransport.readMessage(ByteArrayInputStream("Garbage\r\n\r\n{}".toByteArray()))
        }
        assertFailsWith<IllegalStateException> {
            LspTransport.readMessage(
                ByteArrayInputStream("Content-Length: 10\r\n\r\n{}".toByteArray()),
            )
        }
        assertEquals(null, LspTransport.readMessage(ByteArrayInputStream(ByteArray(0))))
    }

    @Test
    public fun serveRunsLanguageServerSession() {
        val requests = ByteArrayOutputStream()
        LspTransport.writeMessage(
            requests,
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""",
        )
        LspTransport.writeMessage(
            requests,
            """{"jsonrpc":"2.0","method":"textDocument/didOpen","params":{"textDocument":""" +
                """{"uri":"file:///main.rot","version":1,"text":"fn main() -> Int { return 1 }"}}}""",
        )
        LspTransport.writeMessage(
            requests,
            """{"jsonrpc":"2.0","id":2,"method":"textDocument/documentSymbol",""" +
                """"params":{"textDocument":{"uri":"file:///main.rot"}}}""",
        )
        LspTransport.writeMessage(requests, """{"jsonrpc":"2.0","method":"exit"}""")
        LspTransport.writeMessage(
            requests,
            """{"jsonrpc":"2.0","id":3,"method":"initialize","params":{}}""",
        )
        val responses = ByteArrayOutputStream()
        val processed =
            LspTransport.serve(
                ByteArrayInputStream(requests.toByteArray()),
                responses,
                RotlangLanguageServer(),
            )
        assertEquals(4, processed)
        val input = ByteArrayInputStream(responses.toByteArray())
        val first = LspTransport.readMessage(input)
        assertTrue(first != null && first.contains("capabilities"), "first=$first")
        val second = LspTransport.readMessage(input)
        assertTrue(second != null && second.contains("main"), "second=$second")
    }

    @Test
    public fun linterFindsIssues() {
        val source =
            "fn Bad_Name() -> Int {\n" +
                "\tlet unused_value = 1\n" +
                "    var counter = 0\n" +
                "    let flag = true\n" +
                "    if (flag == true) { return counter }   \n" +
                "    return 0\n" +
                "}"
        val issues = RotlangLinter.lint(source)
        val rules = issues.map { it.rule }.toSet()
        assertTrue("naming" in rules, "issues=$issues")
        assertTrue("tab-indent" in rules)
        assertTrue("unused-variable" in rules)
        assertTrue("var-never-reassigned" in rules)
        assertTrue("boolean-compare" in rules)
        assertTrue("trailing-whitespace" in rules)
        assertTrue("final-newline" in rules)
        val disabled = RotlangLinter.lint(source, LintConfig(disabledRules = setOf("naming")))
        assertTrue(disabled.none { it.rule == "naming" })
    }

    @Test
    public fun linterCleanSourceAndAutofix() {
        val clean = "fn main() -> Int {\n    let value = 1\n    return value\n}\n"
        assertTrue(RotlangLinter.lint(clean).isEmpty(), "issues=${RotlangLinter.lint(clean)}")

        val messy = "fn main() -> Bool {\n\tlet flag = true   \n    return flag == true\n}"
        val fixed = RotlangLinter.fix(messy)
        assertTrue(fixed.endsWith("\n"))
        assertTrue("\t" !in fixed)
        assertTrue("flag == true" !in fixed)
        assertTrue("return flag" in fixed)
        assertEquals(fixed, RotlangLinter.fix(fixed))
        val fixedFalse = RotlangLinter.fix("fn f() -> Bool { let flag = true\n return flag == false }\n")
        assertTrue("return !flag" in fixedFalse, fixedFalse)
    }

    @Test
    public fun formatRulesNormalize() {
        val source = "fn main() -> Int {\n    let xs = [1,2 ,3]\n\n\n\n    return xs[0]   \n}"
        val normalized = RotlangFormatRules.normalize(source)
        assertTrue("[1, 2, 3]" in normalized, normalized)
        assertTrue("\n\n\n" !in normalized)
        assertTrue(normalized.endsWith("\n"))
        assertTrue(RotlangFormatRules.isNormalized(normalized))
        // String literals are not rewritten.
        val withString = "fn main() -> String { return \"a,b ,c\" }\n"
        assertEquals(withString, RotlangFormatRules.normalize(withString))
    }

    @Test
    public fun fuzzParserCheckerNeverThrow() {
        val random = Random(1234)
        val fragments =
            listOf(
                "fn",
                "let",
                "var",
                "return",
                "if",
                "else",
                "while",
                "for",
                "in",
                "match",
                "true",
                "false",
                "null",
                "x",
                "main",
                "Int",
                "1",
                "2.5",
                "\"text\"",
                "+",
                "-",
                "*",
                "/",
                "==",
                "<",
                ">",
                "&&",
                "||",
                "!",
                "(",
                ")",
                "{",
                "}",
                "[",
                "]",
                ",",
                ";",
                ":",
                ".",
                "->",
                "=>",
                "..",
                "?",
                "?:",
                "?.",
                "|",
                "_",
                "print",
                "try",
                "catch",
                "throw",
            )
        repeat(600) { iteration ->
            val length = random.nextInt(1, 40)
            val source = (1..length).joinToString(" ") { fragments[random.nextInt(fragments.size)] }
            // Every stage must return data, never throw, on arbitrary input.
            val lexed = Lexer(source).tokenize()
            Parser(lexed.tokens).parseProgram()
            Rotlang.parse(source)
            val compiled = Rotlang.compile(source, HostRegistry())
            if (compiled is CompileResult.Ok) {
                val module =
                    ScriptModule(
                        HostRegistry(),
                        limits = VmLimits(maxInstructions = 10_000),
                    )
                module.load(source)
            }
            RotlangLinter.lint(source)
            RotlangFormatRules.normalize(source)
            if (iteration % 50 == 0) {
                val formatted = AstFormatter.formatSource(source)
                if (formatted != null) {
                    assertEquals(formatted, AstFormatter.formatSource(formatted))
                }
            }
        }
    }

    @Test
    public fun fuzzMutationsOfValidProgram() {
        val valid =
            """
            fn classify(n: Int) -> String {
                if (n > 0) { return "positive" }
                let label = match n { 0 -> "zero", _ -> "negative" }
                return label
            }
            fn main() -> String { return classify(3) }
            """.trimIndent()
        val random = Random(77)
        repeat(400) {
            val chars = valid.toCharArray()
            repeat(random.nextInt(1, 6)) {
                val index = random.nextInt(chars.size)
                chars[index] = "abcxyz012{}()[]<>=+-*/\" ".random(random)
            }
            val mutated = String(chars)
            Rotlang.compile(mutated, HostRegistry())
            Rotlang.parse(mutated)
            RotlangLinter.fix(mutated)
        }
        // The unmutated program still compiles and runs.
        val module = ScriptModule(HostRegistry())
        assertTrue(module.load(valid) is LoadResult.Ok)
        val result = module.call("main")
        assertTrue(result is VmResult.Ok)
    }

    @Test
    public fun fuzzGeneratedExpressionsEvaluateConsistently() {
        val random = Random(2026)

        fun expr(depth: Int): String {
            if (depth == 0) return random.nextInt(-9, 10).toString()
            val left = expr(depth - 1)
            val right = expr(depth - 1)
            val op = listOf("+", "-", "*").random(random)
            return "($left $op $right)"
        }
        repeat(120) {
            val source = "fn main() -> Int { return ${expr(4)} }"
            val optimized = ScriptModule(HostRegistry(), compileOptions = CompileOptions(optimizeLevel = 2))
            val plain = ScriptModule(HostRegistry(), compileOptions = CompileOptions(optimizeLevel = 0))
            assertTrue(optimized.load(source) is LoadResult.Ok, source)
            assertTrue(plain.load(source) is LoadResult.Ok, source)
            val a = optimized.call("main")
            val b = plain.call("main")
            assertTrue(a is VmResult.Ok && b is VmResult.Ok, "$a vs $b for $source")
            assertEquals((b as VmResult.Ok).value, (a as VmResult.Ok).value, source)
        }
    }
}

public class DocGenTest {
    private val source =
        """
        // Adds two numbers.
        // Used everywhere.
        export fn add(a: Int, b: Int) -> Int { return a + b }

        fn helper(name: String) -> String { return name }
        """.trimIndent()

    @Test
    public fun extractsSignaturesAndComments() {
        val docs = RotlangDocGen.extract(source)
        assertEquals(2, docs.size)
        val add = docs.first { it.name == "add" }
        assertEquals("Adds two numbers. Used everywhere.", add.summary)
        assertEquals("export fn add(a: Int, b: Int) -> Int", add.signature)
        assertTrue(add.exported)
        assertEquals(listOf("a: Int", "b: Int"), add.parameters)
        val markdown = RotlangDocGen.renderMarkdown(source, "Math")
        assertTrue(markdown.startsWith("# Math"))
        assertTrue(markdown.indexOf("## `add`") < markdown.indexOf("## `helper`"))
        val json = RotlangDocGen.renderJson(source)
        assertTrue(json.contains("\"name\": \"add\""), json)
        assertTrue(RotlangDocGen.extract("fn broken( {").isEmpty())
    }
}
