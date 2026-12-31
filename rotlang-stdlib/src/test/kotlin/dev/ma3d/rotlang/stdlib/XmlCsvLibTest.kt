package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class XmlCsvLibTest {
    private fun parseOk(text: String): XmlNode =
        when (val result = RotXml.parse(text)) {
            is RotXml.ParseResult.Ok -> result.root
            is RotXml.ParseResult.Failed -> error("XML failed at ${result.line}:${result.column}: ${result.message}")
        }

    @Test
    public fun parsesDocumentWithPrologCommentsAndCdata() {
        val root =
            parseOk(
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <!-- inventory export -->
                <inventory warehouse="north &amp; south">
                  <item id="1" price="9.5">Apple &lt;red&gt;</item>
                  <item id="2"><![CDATA[Raw <not-a-tag> & stuff]]></item>
                  <empty/>
                </inventory>
                """.trimIndent(),
            )
        assertEquals("inventory", root.name)
        assertEquals("north & south", root.attributes["warehouse"])
        assertEquals(3, root.children.size)
        assertEquals("Apple <red>", root.children[0].text)
        assertEquals("Raw <not-a-tag> & stuff", root.children[1].text)
        assertEquals("empty", root.children[2].name)
        assertTrue(root.children[2].children.isEmpty())
    }

    @Test
    public fun entitiesAndNumericReferences() {
        val root = parseOk("<a>&#65;&#x42;&quot;q&quot;&apos;s&apos;</a>")
        assertEquals("AB\"q\"'s'", root.text)
        val bad = RotXml.parse("<a>&nbsp;</a>")
        assertTrue(bad is RotXml.ParseResult.Failed)
    }

    @Test
    public fun errorsCarryPosition() {
        val mismatched = RotXml.parse("<a>\n  <b>\n</a>")
        assertTrue(mismatched is RotXml.ParseResult.Failed)
        assertEquals(3, mismatched.line)
        assertTrue(RotXml.parse("<a b=1/>") is RotXml.ParseResult.Failed)
        assertTrue(RotXml.parse("<a b=\"1\" b=\"2\"/>") is RotXml.ParseResult.Failed)
        assertTrue(RotXml.parse("not xml") is RotXml.ParseResult.Failed)
        assertTrue(RotXml.parse("<a/><b/>") is RotXml.ParseResult.Failed)
        assertTrue(RotXml.parse("<a>") is RotXml.ParseResult.Failed)
    }

    @Test
    public fun renderRoundTrips() {
        val source = "<root a=\"1 &amp; 2\"><child>text &lt;x&gt;</child><empty/></root>"
        val node = parseOk(source)
        val compact = RotXml.render(node, pretty = false)
        assertEquals(node, parseOk(compact))
        val pretty = RotXml.render(node)
        assertEquals(node, parseOk(pretty))
        assertTrue(pretty.contains("\n  <child>"))
    }

    @Test
    public fun queryAndFindAll() {
        val root =
            parseOk(
                "<shop><shelf><item><price>3</price></item><item><price>4</price></item></shelf>" +
                    "<shelf><item><price>5</price></item></shelf></shop>",
            )
        assertEquals(listOf("3", "4", "5"), root.findAll("price").map { it.text })
        assertEquals(2, root.query("shop/shelf").size)
        assertEquals(2, root.query("shelf").size)
        assertEquals(listOf("3", "4"), root.query("shelf/item/price").take(2).map { it.text })
        assertEquals(3, root.query("*/item").size)
        assertEquals(listOf(root), root.query("shop"))
        assertTrue(root.query("missing/path").isEmpty())
        assertEquals("345", root.textContent())
    }

    @Test
    public fun rotValueRoundTrip() {
        val node = parseOk("<a x=\"1\">hi<b/></a>")
        assertEquals(node, XmlNode.fromRotValue(node.toRotValue()))
        assertEquals(null, XmlNode.fromRotValue(RotValue.StringValue("nope")))
    }

    @Test
    public fun doctypeWithInternalSubsetIsSkipped() {
        val root = parseOk("<!DOCTYPE greeting [ <!ENTITY x \"y\"> ]><greeting>hi</greeting>")
        assertEquals("hi", root.text)
    }

    @Test
    public fun sniffDelimiter() {
        assertEquals(',', RotCsvTable.sniffDelimiter("a,b,c\n1,2,3"))
        assertEquals(';', RotCsvTable.sniffDelimiter("a;b;c\n1;2;3"))
        assertEquals('\t', RotCsvTable.sniffDelimiter("a\tb\tc\n1\t2\t3"))
        assertEquals('|', RotCsvTable.sniffDelimiter("a|b|c\n1|2|3"))
        assertEquals(',', RotCsvTable.sniffDelimiter(""))
        // Delimiters inside quotes do not count.
        assertEquals(';', RotCsvTable.sniffDelimiter("\"a,b,c\";d\n\"e,f\";g"))
    }

    @Test
    public fun typedTableInference() {
        val table =
            RotCsvTable.parse(
                """
                name,age,score,active,note
                ada,36,9.5,true,
                grace,85,7,false,hello
                """.trimIndent(),
            )
        assertEquals(listOf("name", "age", "score", "active", "note"), table.header)
        assertEquals(
            listOf(
                CsvColumnType.STRING,
                CsvColumnType.INT,
                CsvColumnType.FLOAT,
                CsvColumnType.BOOL,
                CsvColumnType.STRING,
            ),
            table.columnTypes,
        )
        val rows = table.typedRows()
        assertEquals(RotValue.IntValue(36), rows[0]["age"])
        assertEquals(RotValue.FloatValue(9.5), rows[0]["score"])
        assertEquals(RotValue.BoolValue(true), rows[0]["active"])
        assertEquals(RotValue.NullValue, rows[0]["note"])
        assertEquals(listOf("ada", "grace"), table.column("name"))
    }

    @Test
    public fun quotedFieldsAndRenderRoundTrip() {
        val text = "name,quote\n\"ada, a.\",\"she said \"\"hi\"\"\nthen left\"\n"
        val table = RotCsvTable.parse(text)
        assertEquals("ada, a.", table.rows[0][0])
        assertEquals("she said \"hi\"\nthen left", table.rows[0][1])
        val reparsed = RotCsvTable.parse(table.render())
        assertEquals(table.header, reparsed.header)
        assertEquals(table.rows, reparsed.rows)
    }

    @Test
    public fun semicolonAndCommentsAndDuplicateHeaders() {
        val table =
            RotCsvTable.parse(
                "# exported\nname;name;value\nada;lovelace;1\n",
                RotCsvTable.Options(commentPrefix = "#"),
            )
        assertEquals(';', table.delimiter)
        assertEquals(listOf("name", "name#2", "value"), table.header)
        assertEquals("lovelace", table.rowMaps()[0]["name#2"])
    }

    @Test
    public fun crlfAndBlankLinesAndTrim() {
        val table =
            RotCsvTable.parse(
                "a , b\r\n\r\n 1 , 2 \r\n",
                RotCsvTable.Options(trimCells = true),
            )
        assertEquals(listOf("a", "b"), table.header)
        assertEquals(listOf(listOf("1", "2")), table.rows)
    }

    @Test
    public fun emptyCsv() {
        val table = RotCsvTable.parse("")
        assertTrue(table.header.isEmpty())
        assertTrue(table.rows.isEmpty())
        assertEquals("", table.render())
    }
}

public class XmlCsvEditTest {
    @Test
    public fun nodeEditsAreImmutable() {
        val root = (RotXml.parse("<a><b>1</b><c>2</c></a>") as RotXml.ParseResult.Ok).root
        val edited = root.withAttribute("id", "7").withChild(XmlNode("d", text = "3"))
        assertEquals(null, root.attributes["id"])
        assertEquals(2, root.children.size)
        assertEquals("7", edited.attributes["id"])
        assertEquals(3, edited.children.size)
        assertEquals(
            listOf("b", "c"),
            edited
                .withoutAttribute("id")
                .children
                .take(2)
                .map { it.name },
        )
        val renamed = root.renameAll("b", "bee")
        assertEquals(listOf("bee", "c"), renamed.children.map { it.name })
        assertEquals(listOf("c"), root.prune("b").children.map { it.name })
        assertEquals("new", root.withText("new").text)
        assertTrue(RotXml.renderDocument(root).startsWith("<?xml version=\"1.0\""))
    }

    @Test
    public fun tableOperations() {
        val table = RotCsvTable.parse("name,score,team\nada,10,red\ngrace,30,blue\nlinus,20,red")
        assertEquals(listOf("name", "score"), table.selectColumns(listOf("name", "score")).header)
        assertEquals(2, table.filterRows("team") { it == "red" }.rows.size)
        assertEquals(
            listOf("ada", "linus", "grace"),
            table.sortByColumn("score").column("name"),
        )
        assertEquals(
            listOf("grace", "linus", "ada"),
            table.sortByColumn("score", descending = true).column("name"),
        )
        assertEquals(
            listOf("ada", "grace", "linus"),
            table.sortByColumn("name").column("name"),
        )
        assertEquals(listOf("red" to 2, "blue" to 1), table.valueCounts("team"))
    }
}
