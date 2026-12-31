package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostResult
import dev.ma3d.rotlang.RotJson
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class JsonDataLibTest {
    private fun json(text: String): RotValue = (RotJson.parse(text) as RotJson.ParseResult.Ok).value

    private fun patched(
        document: String,
        patch: String,
    ): RotValue =
        when (val result = RotJsonPatch.apply(json(document), json(patch))) {
            is RotJsonPatch.Result.Ok -> result.value
            is RotJsonPatch.Result.Failed -> error("patch failed at ${result.operationIndex}: ${result.message}")
        }

    @Test
    public fun patchOperations() {
        assertEquals(
            json("""{"a":1,"b":2}"""),
            patched("""{"a":1}""", """[{"op":"add","path":"/b","value":2}]"""),
        )
        assertEquals(
            json("""{"a":1}"""),
            patched("""{"a":1,"b":2}""", """[{"op":"remove","path":"/b"}]"""),
        )
        assertEquals(
            json("""[1,9,3]"""),
            patched("""[1,2,3]""", """[{"op":"replace","path":"/1","value":9}]"""),
        )
        assertEquals(
            json("""[1,2,3,4]"""),
            patched("""[1,2,3]""", """[{"op":"add","path":"/-","value":4}]"""),
        )
        assertEquals(
            json("""{"a":{"x":1},"b":{"x":1}}"""),
            patched("""{"a":{"x":1}}""", """[{"op":"copy","from":"/a","path":"/b"}]"""),
        )
        assertEquals(
            json("""{"b":1}"""),
            patched("""{"a":1}""", """[{"op":"move","from":"/a","path":"/b"}]"""),
        )
        assertEquals(
            json("""{"a":1}"""),
            patched("""{"a":1}""", """[{"op":"test","path":"/a","value":1}]"""),
        )
        // Escaped pointer segments: ~1 is '/', ~0 is '~'.
        assertEquals(
            json("""{"a/b":{"c~d":2}}"""),
            patched("""{"a/b":{"c~d":1}}""", """[{"op":"replace","path":"/a~1b/c~0d","value":2}]"""),
        )
        // Root replacement and nested add.
        assertEquals(json("""[1]"""), patched("""{"a":1}""", """[{"op":"replace","path":"","value":[1]}]"""))
        assertEquals(
            json("""{"a":{"b":{"c":1}}}"""),
            patched("""{"a":{"b":{}}}""", """[{"op":"add","path":"/a/b/c","value":1}]"""),
        )
    }

    @Test
    public fun patchFailuresAreData() {
        val failed = RotJsonPatch.apply(json("""{"a":1}"""), json("""[{"op":"remove","path":"/missing"}]"""))
        assertTrue(failed is RotJsonPatch.Result.Failed)
        assertEquals(0, failed.operationIndex)
        val testFailed = RotJsonPatch.apply(json("""{"a":1}"""), json("""[{"op":"test","path":"/a","value":2}]"""))
        assertTrue(testFailed is RotJsonPatch.Result.Failed)
        val notList = RotJsonPatch.apply(json("""{}"""), json("""{"op":"add"}"""))
        assertTrue(notList is RotJsonPatch.Result.Failed)
        val unknown = RotJsonPatch.apply(json("""{}"""), json("""[{"op":"frobnicate","path":"/a"}]"""))
        assertTrue(unknown is RotJsonPatch.Result.Failed)
    }

    @Test
    public fun patchDoesNotMutateInput() {
        val document = json("""{"a":[1,2]}""")
        val before = RotValues.debug(document)
        patched("""{"a":[1,2]}""", """[{"op":"add","path":"/a/-","value":3}]""")
        RotJsonPatch.apply(document, json("""[{"op":"add","path":"/a/-","value":3}]"""))
        assertEquals(before, RotValues.debug(document))
    }

    @Test
    public fun mergePatchSemantics() {
        val document = json("""{"a":"b","c":{"d":"e","f":"g"}}""")
        val patch = json("""{"a":"z","c":{"f":null}}""")
        assertEquals(json("""{"a":"z","c":{"d":"e"}}"""), RotJsonPatch.mergePatch(document, patch))
        assertEquals(json("""[1,2]"""), RotJsonPatch.mergePatch(document, json("""[1,2]""")))
        assertEquals(
            json("""{"a":{"b":1}}"""),
            RotJsonPatch.mergePatch(json("""{"a":"scalar"}"""), json("""{"a":{"b":1}}""")),
        )
    }

    @Test
    public fun diffThenApplyRoundTrips() {
        val cases =
            listOf(
                """{"a":1,"b":[1,2,3]}""" to """{"a":2,"c":true,"b":[1,9]}""",
                """[1,2,3]""" to """[1,2,3,4,5]""",
                """[1,2,3,4]""" to """[4,3]""",
                """{"x":{"y":{"z":1}}}""" to """{"x":{"y":{"z":2,"w":[]}}}""",
                """1""" to """"text"""",
                """{"same":true}""" to """{"same":true}""",
            )
        for ((from, to) in cases) {
            val patch = RotJsonPatch.diff(json(from), json(to))
            val result = RotJsonPatch.apply(json(from), patch)
            assertTrue(result is RotJsonPatch.Result.Ok, "diff $from -> $to failed: $result")
            assertEquals(json(to), result.value, "diff $from -> $to")
        }
    }

    @Test
    public fun schemaValidation() {
        val schema =
            json(
                """
                {
                  "type": "object",
                  "required": ["name", "hp"],
                  "properties": {
                    "name": {"type": "string", "minLength": 1, "pattern": "^[a-z]+$"},
                    "hp": {"type": "integer", "minimum": 0, "maximum": 999},
                    "tags": {"type": "array", "items": {"type": "string"}, "uniqueItems": true}
                  },
                  "additionalProperties": false
                }
                """.trimIndent(),
            )
        assertTrue(RotJsonSchema.isValid(json("""{"name":"ada","hp":10,"tags":["a","b"]}"""), schema))
        val errors = RotJsonSchema.validate(json("""{"name":"Ada","hp":-1,"extra":1,"tags":["a","a",3]}"""), schema)
        val paths = errors.map { it.path }.toSet()
        assertTrue("/name" in paths, "errors: $errors")
        assertTrue("/hp" in paths, "errors: $errors")
        assertTrue("" in paths, "additional property error at root: $errors")
        assertTrue("/tags" in paths, "unique items: $errors")
        assertTrue("/tags/2" in paths, "item type: $errors")
        val missing = RotJsonSchema.validate(json("""{"name":"ada"}"""), schema)
        assertTrue(missing.any { it.message.contains("hp") })
    }

    @Test
    public fun schemaCombinatorsAndNumbers() {
        val schema = json("""{"anyOf":[{"type":"string"},{"type":"integer","multipleOf":3}]}""")
        assertTrue(RotJsonSchema.isValid(json(""""x""""), schema))
        assertTrue(RotJsonSchema.isValid(json("""9"""), schema))
        assertTrue(!RotJsonSchema.isValid(json("""10"""), schema))
        val oneOf = json("""{"oneOf":[{"type":"number"},{"type":"integer"}]}""")
        assertTrue(!RotJsonSchema.isValid(json("""5"""), oneOf))
        assertTrue(RotJsonSchema.isValid(json("""5.5"""), oneOf))
        val notSchema = json("""{"not":{"type":"null"}}""")
        assertTrue(RotJsonSchema.isValid(json("""1"""), notSchema))
        assertTrue(!RotJsonSchema.isValid(json("""null"""), notSchema))
        val enumSchema = json("""{"enum":["red","green",3]}""")
        assertTrue(RotJsonSchema.isValid(json("""3"""), enumSchema))
        assertTrue(!RotJsonSchema.isValid(json(""""blue""""), enumSchema))
        assertTrue(RotJsonSchema.isValid(json("""1"""), json("""true""")))
        assertTrue(!RotJsonSchema.isValid(json("""1"""), json("""false""")))
    }

    @Test
    public fun iniParseAndRender() {
        val parsed =
            RotIni.parse(
                """
                ; comment
                title = My Game
                [video]
                width = 1920 ; trailing comment
                title = "Quoted ; value"
                [audio]
                volume: 0.8
                """.trimIndent(),
            )
        assertTrue(parsed is RotIni.ParseResult.Ok)
        val document = parsed.document
        assertEquals("My Game", document.get("", "title"))
        assertEquals("1920", document.get("video", "width"))
        assertEquals("Quoted ; value", document.get("video", "title"))
        assertEquals("0.8", document.get("audio", "volume"))
        val reparsed = RotIni.parse(RotIni.render(document))
        assertTrue(reparsed is RotIni.ParseResult.Ok)
        assertEquals(document.sections, reparsed.document.sections)
        assertTrue(RotIni.parse("[broken\nkey = 1") is RotIni.ParseResult.Failed)
        assertTrue(RotIni.parse("just words") is RotIni.ParseResult.Failed)
    }

    @Test
    public fun hostFunctionsRegistered() {
        val registry = HostRegistry()
        val docs = registerDataFormatsLib(registry)
        assertEquals(9, docs.size)

        fun call(
            name: String,
            vararg args: String,
        ): RotValue {
            val result = registry.call(name, args.map { RotValue.StringValue(it) })
            assertTrue(result is HostResult.Ok, "$name failed: $result")
            return result.value
        }
        val node = call("xmlParse", "<a x=\"1\">hi</a>")
        assertTrue(node is RotValue.MapValue)
        val rendered = registry.call("xmlRender", listOf(node))
        assertTrue(rendered is HostResult.Ok)
        assertEquals("<a x=\"1\">hi</a>", (rendered.value as RotValue.StringValue).value)
        val table = call("csvTable", "name,age\nada,36")
        val firstRow = ((table as RotValue.ListValue).values[0] as RotValue.MapValue).entries
        assertEquals(RotValue.IntValue(36), firstRow["age"])
        assertEquals(RotValue.StringValue(";"), call("csvDelimiter", "a;b\n1;2"))
        assertEquals(
            RotValue.StringValue("""{"a":2}"""),
            call("jsonPatch", """{"a":1}""", """[{"op":"replace","path":"/a","value":2}]"""),
        )
        assertEquals(
            RotValue.StringValue("""{"a":1}"""),
            call("jsonMergePatch", """{"a":1,"b":2}""", """{"b":null}"""),
        )
        val errors = call("jsonValidate", """{"hp":-1}""", """{"properties":{"hp":{"minimum":0}}}""")
        assertEquals(1, (errors as RotValue.ListValue).values.size)
        val ini = call("iniParse", "[s]\nk = v")
        assertTrue(ini is RotValue.MapValue)
        val bad = registry.call("xmlParse", listOf(RotValue.StringValue("<a>")))
        assertTrue(bad is HostResult.Err)
    }
}
