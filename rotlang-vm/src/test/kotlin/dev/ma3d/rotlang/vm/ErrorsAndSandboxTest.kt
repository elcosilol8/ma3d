package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.HostParameter
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostSignature
import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

class ErrorsAndSandboxTest {
    private fun compileErrors(
        source: String,
        host: HostRegistry = HostRegistry(),
    ): List<ScriptError> =
        when (val result = Rotlang.compile(source, host)) {
            is CompileResult.Ok -> fail("Expected compile failure but it compiled:\n$source")
            is CompileResult.Failed -> result.errors
        }

    private fun loadAndCall(
        source: String,
        function: String = "main",
        args: List<RotValue> = emptyList(),
        host: HostRegistry = HostRegistry(),
        limits: VmLimits = VmLimits(),
    ): VmResult {
        val module = ScriptModule(host, limits)
        val load = module.load(source)
        if (load !is LoadResult.Ok) fail("Load failed: $load")
        return module.call(function, args)
    }

    @Test fun `lexer produces spans and skips comments`() {
        val result = Lexer("// hello\nlet speed = 6.5 /* block /* nested */ done */").tokenize()
        assertTrue(result.errors.isEmpty(), result.errors.toString())
        val kinds = result.tokens.map { it.kind }
        assertEquals(
            listOf(TokenKind.LET, TokenKind.IDENT, TokenKind.ASSIGN, TokenKind.FLOAT_LITERAL, TokenKind.EOF),
            kinds,
        )
        assertEquals(SourceSpan(2, 1, 9, 3), result.tokens[0].span)
        assertEquals(RotValue.FloatValue(6.5), result.tokens[3].literal)
    }

    @Test fun `lex and parse errors carry spans`() {
        val lexErrors = compileErrors("let s = \"unterminated")
        assertEquals(ErrorKind.LEX, lexErrors[0].kind)
        assertTrue("Unterminated string" in lexErrors[0].message)

        val parseErrors = compileErrors("fn main() -> Int {\n    let x = \n    return x\n}")
        assertEquals(ErrorKind.PARSE, parseErrors[0].kind)
        assertEquals(3, parseErrors[0].span?.line)

        // Local functions are part of the primary syntax now.
        val nested =
            Rotlang.compile(
                "fun main(): Int { fun inner(): Int = 7; return inner() }",
                HostRegistry(),
            )
        assertTrue(nested is CompileResult.Ok, nested.toString())
    }

    @Test fun `checker rejects undeclared immutable and duplicate`() {
        assertTrue(
            compileErrors("fn main() -> Int { return missing }")
                .any { "Undeclared variable 'missing'" in it.message },
        )
        assertTrue(
            compileErrors("fn main() { let x = 1\nx = 2 }")
                .any { "immutable" in it.message },
        )
        assertTrue(
            compileErrors("fn main(x: Int) { x = 2 }")
                .any { "immutable" in it.message },
        )
        assertTrue(
            compileErrors("fn main() { let x = 1\nlet x = 2 }")
                .any { "Duplicate declaration" in it.message },
        )
        assertTrue(
            compileErrors("break")
                .any { "'break' outside" in it.message },
        )
        assertTrue(
            compileErrors("return 1")
                .any { "'return' is only allowed" in it.message },
        )
    }

    @Test fun `checker rejects type errors`() {
        assertTrue(
            compileErrors("fn main() -> Int { return \"text\" }")
                .any { "declares return Int but returns String" in it.message },
        )
        assertTrue(
            compileErrors("fn main() { if (42) { print(1) } }")
                .any { "condition must be Bool" in it.message },
        )
        assertTrue(
            compileErrors("fn main() -> Int { let x: Int = true\nreturn x }")
                .any { "declared as Int but initialized with Bool" in it.message },
        )
        assertTrue(
            compileErrors("fn main() -> Bool { return 1 == \"a\" }")
                .any { "Cannot compare" in it.message },
        )
        assertTrue(
            compileErrors("fn main() -> Int { return \"a\" - 1 }")
                .any { "cannot combine" in it.message },
        )
        assertTrue(
            compileErrors("fn main() -> Float { let x = 1.0 }")
                .any { "may finish without returning" in it.message },
        )
        assertTrue(
            compileErrors("fn main() -> Int { return len(42) }")
                .any { "expects a String or List" in it.message },
        )
    }

    @Test fun `checker rejects bad calls for user host and builtin`() {
        assertTrue(
            compileErrors("fn f(a: Int) -> Int { return a }\nfn main() -> Int { return f(1, 2) }")
                .any { "expects 1 argument(s), got 2" in it.message },
        )
        assertTrue(
            compileErrors("fn f(a: Int) -> Int { return a }\nfn main() -> Int { return f(\"x\") }")
                .any { "expects Int, got String" in it.message },
        )
        assertTrue(
            compileErrors("fn main() { nope(1) }")
                .any { "Unknown function 'nope'" in it.message },
        )
        assertTrue(
            compileErrors("fn main() -> Int { return abs(1, 2) }")
                .any { "expects 1 argument(s), got 2" in it.message },
        )

        val host = HostRegistry()
        host.register(
            HostSignature("setSpeed", listOf(HostParameter("value", "Float")), "Unit"),
        ) { RotValue.UnitValue }
        assertTrue(
            compileErrors("fn main() { setSpeed(\"fast\") }", host)
                .any { "expects Float, got String" in it.message },
        )
        assertTrue(
            compileErrors("fn main() { setSpeed() }", host)
                .any { "expects 1 argument(s), got 0" in it.message },
        )
        // Int widens to the host's Float parameter.
        assertTrue(Rotlang.compile("fn main() { setSpeed(3) }", host) is CompileResult.Ok)
    }

    @Test fun `runtime errors are structured with spans`() {
        val divZero = loadAndCall("fn main() -> Int {\n    return 1 / 0\n}")
        assertTrue(divZero is VmResult.Err && divZero.error is VmError.DivisionByZero, divZero.toString())
        assertEquals(2, (divZero as VmResult.Err).span?.line)

        val index = loadAndCall("fn main() -> Any { let xs = [1]\nreturn xs[5] }")
        assertTrue(index is VmResult.Err && index.error is VmError.IndexOutOfBounds, index.toString())

        val anyType =
            loadAndCall(
                "fn f(x) -> Int { return x }",
                function = "f",
                args = listOf(RotValue.StringValue("nope")),
            )
        assertTrue(anyType is VmResult.Err && anyType.error is VmError.TypeError, anyType.toString())

        val unknown = loadAndCall("fn main() { }", function = "ghost")
        assertTrue(unknown is VmResult.Err && unknown.error is VmError.UnknownFunction, unknown.toString())

        val arity = loadAndCall("fn main(a: Int) { }", args = emptyList())
        assertTrue(arity is VmResult.Err && arity.error is VmError.ArityMismatch, arity.toString())
    }

    @Test fun `host failures propagate as structured errors`() {
        val host = HostRegistry()
        host.register(HostSignature("explode", emptyList(), "Unit")) {
            throw IllegalStateException("kaput")
        }
        val result = loadAndCall("fn main() { explode() }", host = host)
        assertTrue(result is VmResult.Err && result.error is VmError.HostFailed, result.toString())
        assertTrue("kaput" in (result as VmResult.Err).error.message)
    }

    @Test fun `sandbox cuts infinite loops and recursion`() {
        val loop =
            loadAndCall(
                "fn main() { while (true) { } }",
                limits = VmLimits(maxInstructions = 10_000),
            )
        assertTrue(loop is VmResult.Err && loop.error is VmError.InstructionLimit, loop.toString())

        val recursion =
            loadAndCall(
                "fn spin(n: Int) -> Int { return spin(n + 1) + 1 }\nfn main() -> Int { return spin(0) }",
                limits = VmLimits(maxCallDepth = 32),
            )
        assertTrue(recursion is VmResult.Err && recursion.error is VmError.CallDepthLimit, recursion.toString())

        val range =
            loadAndCall(
                "fn main() -> Int { return len(0..1000000) }",
                limits = VmLimits(maxRangeSize = 1_000),
            )
        assertTrue(range is VmResult.Err && range.error is VmError.RangeTooLarge, range.toString())
    }

    @Test fun `short circuit does not evaluate the right side`() {
        var hostCalls = 0
        val host = HostRegistry()
        host.register(HostSignature("probe", emptyList(), "Bool")) {
            hostCalls++
            RotValue.BoolValue(true)
        }
        val result =
            loadAndCall(
                "fn main() -> Bool { return false && probe() }",
                host = host,
            )
        assertEquals(RotValue.BoolValue(false), (result as VmResult.Ok).value)
        assertEquals(0, hostCalls)
        val result2 = loadAndCall("fn main() -> Bool { return true || probe() }", host = host)
        assertEquals(RotValue.BoolValue(true), (result2 as VmResult.Ok).value)
        assertEquals(0, hostCalls)
    }
}
