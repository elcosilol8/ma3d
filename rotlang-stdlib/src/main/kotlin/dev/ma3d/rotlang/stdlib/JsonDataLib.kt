package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostFunctionDoc
import dev.ma3d.rotlang.HostParameter
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostSignature
import dev.ma3d.rotlang.RotJson
import dev.ma3d.rotlang.RotRegex
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues

/** JSON Patch (RFC 6902), Merge Patch (RFC 7386) and structural diff over [RotValue]. */
public object RotJsonPatch {
    public sealed interface Result {
        public data class Ok(
            public val value: RotValue,
        ) : Result

        public data class Failed(
            public val message: String,
            public val operationIndex: Int,
        ) : Result
    }

    private class PatchFailure(
        message: String,
    ) : RuntimeException(message)

    /**
     * Applies a patch document (a List of operation maps with `op`, `path`,
     * and `value`/`from` as required). Paths are JSON Pointers; `-` appends
     * to a list on `add`. The input value is never mutated.
     */
    public fun apply(
        document: RotValue,
        patch: RotValue,
    ): Result {
        val operations =
            (patch as? RotValue.ListValue)?.values
                ?: return Result.Failed("Patch document must be a list of operations", -1)
        var current = document
        for ((index, operation) in operations.withIndex()) {
            current =
                try {
                    applyOne(current, operation)
                } catch (failure: PatchFailure) {
                    return Result.Failed(failure.message ?: "Patch failed", index)
                }
        }
        return Result.Ok(current)
    }

    private fun applyOne(
        document: RotValue,
        operation: RotValue,
    ): RotValue {
        val map =
            (operation as? RotValue.MapValue)?.entries
                ?: throw PatchFailure("Patch operation must be a map")
        val op =
            (map["op"] as? RotValue.StringValue)?.value
                ?: throw PatchFailure("Patch operation is missing 'op'")
        val path =
            (map["path"] as? RotValue.StringValue)?.value
                ?: throw PatchFailure("Patch operation '$op' is missing 'path'")
        val segments = parsePointer(path)
        return when (op) {
            "add" -> addAt(document, segments, requiredValue(map, op))
            "remove" -> removeAt(document, segments).first
            "replace" -> {
                if (segments.isEmpty()) {
                    requiredValue(map, op)
                } else {
                    val (without, _) = removeAt(document, segments)
                    addAt(without, segments, requiredValue(map, op))
                }
            }
            "test" -> {
                val actual =
                    getAt(document, segments)
                        ?: throw PatchFailure("Test path '$path' does not exist")
                if (!RotValues.deepEquals(actual, requiredValue(map, op))) {
                    throw PatchFailure("Test failed at '$path'")
                }
                document
            }
            "copy", "move" -> {
                val from =
                    (map["from"] as? RotValue.StringValue)?.value
                        ?: throw PatchFailure("Patch operation '$op' is missing 'from'")
                val fromSegments = parsePointer(from)
                val value =
                    getAt(document, fromSegments)
                        ?: throw PatchFailure("Source path '$from' does not exist")
                val base = if (op == "move") removeAt(document, fromSegments).first else document
                addAt(base, segments, value)
            }
            else -> throw PatchFailure("Unknown patch operation '$op'")
        }
    }

    private fun requiredValue(
        map: Map<String, RotValue>,
        op: String,
    ): RotValue = map["value"] ?: throw PatchFailure("Patch operation '$op' is missing 'value'")

    /** Splits a JSON Pointer into unescaped segments; the empty pointer is the root. */
    public fun parsePointer(pointer: String): List<String> {
        if (pointer.isEmpty()) return emptyList()
        if (!pointer.startsWith("/")) throw PatchFailure("JSON Pointer must be empty or start with '/'")
        return pointer.substring(1).split('/').map { it.replace("~1", "/").replace("~0", "~") }
    }

    public fun escapeSegment(segment: String): String = segment.replace("~", "~0").replace("/", "~1")

    public fun getAt(
        document: RotValue,
        segments: List<String>,
    ): RotValue? {
        var current = document
        for (segment in segments) {
            current =
                when (val node = current) {
                    is RotValue.MapValue -> node.entries[segment] ?: return null
                    is RotValue.ListValue -> {
                        val index = segment.toIntOrNull() ?: return null
                        node.values.getOrNull(index) ?: return null
                    }
                    else -> return null
                }
        }
        return current
    }

    private fun addAt(
        document: RotValue,
        segments: List<String>,
        value: RotValue,
    ): RotValue {
        if (segments.isEmpty()) return value
        val head = segments.first()
        val rest = segments.drop(1)
        return when (val node = document) {
            is RotValue.MapValue -> {
                val child = node.entries[head]
                val newChild =
                    if (rest.isEmpty()) {
                        value
                    } else {
                        addAt(child ?: throw PatchFailure("Path segment '$head' does not exist"), rest, value)
                    }
                RotValue.MapValue(node.entries + (head to newChild))
            }
            is RotValue.ListValue -> {
                val values = node.values.toMutableList()
                if (head == "-") {
                    if (rest.isNotEmpty()) throw PatchFailure("'-' can only end an add path")
                    values += value
                } else {
                    val index =
                        head.toIntOrNull()
                            ?: throw PatchFailure("List index '$head' is not a number")
                    if (rest.isEmpty()) {
                        if (index !in 0..values.size) throw PatchFailure("List index $index out of bounds")
                        values.add(index, value)
                    } else {
                        if (index !in values.indices) throw PatchFailure("List index $index out of bounds")
                        values[index] = addAt(values[index], rest, value)
                    }
                }
                RotValue.ListValue(values)
            }
            else -> throw PatchFailure("Cannot add into a ${node.typeName} value")
        }
    }

    private fun removeAt(
        document: RotValue,
        segments: List<String>,
    ): Pair<RotValue, RotValue> {
        if (segments.isEmpty()) throw PatchFailure("Cannot remove the document root")
        val head = segments.first()
        val rest = segments.drop(1)
        return when (val node = document) {
            is RotValue.MapValue -> {
                val child =
                    node.entries[head]
                        ?: throw PatchFailure("Path segment '$head' does not exist")
                if (rest.isEmpty()) {
                    RotValue.MapValue(node.entries - head) to child
                } else {
                    val (newChild, removed) = removeAt(child, rest)
                    RotValue.MapValue(node.entries + (head to newChild)) to removed
                }
            }
            is RotValue.ListValue -> {
                val index =
                    head.toIntOrNull()
                        ?: throw PatchFailure("List index '$head' is not a number")
                if (index !in node.values.indices) throw PatchFailure("List index $index out of bounds")
                val values = node.values.toMutableList()
                if (rest.isEmpty()) {
                    val removed = values.removeAt(index)
                    RotValue.ListValue(values) to removed
                } else {
                    val (newChild, removed) = removeAt(values[index], rest)
                    values[index] = newChild
                    RotValue.ListValue(values) to removed
                }
            }
            else -> throw PatchFailure("Cannot remove from a ${node.typeName} value")
        }
    }

    /** RFC 7386 merge patch: null deletes a key, maps merge recursively. */
    public fun mergePatch(
        document: RotValue,
        patch: RotValue,
    ): RotValue {
        if (patch !is RotValue.MapValue) return patch
        val base = (document as? RotValue.MapValue)?.entries ?: emptyMap()
        val result = LinkedHashMap(base)
        for ((key, patchValue) in patch.entries) {
            if (patchValue == RotValue.NullValue) {
                result.remove(key)
            } else {
                result[key] = mergePatch(result[key] ?: RotValue.NullValue, patchValue)
            }
        }
        return RotValue.MapValue(result)
    }

    /**
     * Builds a patch that turns [from] into [to]. Maps diff key by key; lists
     * diff index by index with tail adds/removes, so the result is correct
     * but not always minimal.
     */
    public fun diff(
        from: RotValue,
        to: RotValue,
    ): RotValue {
        val operations = mutableListOf<RotValue>()
        diffInto(from, to, "", operations)
        return RotValue.ListValue(operations)
    }

    private fun operation(
        op: String,
        path: String,
        value: RotValue?,
    ): RotValue {
        val entries =
            linkedMapOf<String, RotValue>(
                "op" to RotValue.StringValue(op),
                "path" to RotValue.StringValue(path),
            )
        if (value != null) entries["value"] = value
        return RotValue.MapValue(entries)
    }

    private fun diffInto(
        from: RotValue,
        to: RotValue,
        path: String,
        operations: MutableList<RotValue>,
    ) {
        if (RotValues.deepEquals(from, to)) return
        when {
            from is RotValue.MapValue && to is RotValue.MapValue -> {
                for (key in from.entries.keys - to.entries.keys) {
                    operations += operation("remove", "$path/${escapeSegment(key)}", null)
                }
                for ((key, toValue) in to.entries) {
                    val childPath = "$path/${escapeSegment(key)}"
                    val fromValue = from.entries[key]
                    if (fromValue == null) {
                        operations += operation("add", childPath, toValue)
                    } else {
                        diffInto(fromValue, toValue, childPath, operations)
                    }
                }
            }
            from is RotValue.ListValue && to is RotValue.ListValue -> {
                val common = minOf(from.values.size, to.values.size)
                for (index in 0 until common) {
                    diffInto(from.values[index], to.values[index], "$path/$index", operations)
                }
                if (to.values.size > common) {
                    for (index in common until to.values.size) {
                        operations += operation("add", "$path/-", to.values[index])
                    }
                } else {
                    for (index in from.values.size - 1 downTo common) {
                        operations += operation("remove", "$path/$index", null)
                    }
                }
            }
            else -> operations += operation("replace", path, to)
        }
    }
}

/**
 * JSON-Schema subset validator. Supported keywords: `type` (string or list),
 * `enum`, `const`, `required`, `properties`, `additionalProperties` (boolean
 * or schema), `items`, `minItems`/`maxItems`, `minLength`/`maxLength`,
 * `pattern` (Rotlang regex, unanchored), `minimum`/`maximum`,
 * `exclusiveMinimum`/`exclusiveMaximum` (numbers), `multipleOf`, `allOf`,
 * `anyOf`, `oneOf`, `not`, and boolean schemas. Unknown keywords are ignored,
 * matching JSON Schema's annotation behaviour. Errors carry JSON-Pointer
 * paths; an empty error list means valid.
 */
public object RotJsonSchema {
    public data class ValidationError(
        public val path: String,
        public val message: String,
    ) {
        override fun toString(): String = "${if (path.isEmpty()) "/" else path}: $message"
    }

    public fun validate(
        value: RotValue,
        schema: RotValue,
    ): List<ValidationError> {
        val errors = mutableListOf<ValidationError>()
        validateInto(value, schema, "", errors)
        return errors
    }

    public fun isValid(
        value: RotValue,
        schema: RotValue,
    ): Boolean = validate(value, schema).isEmpty()

    private fun validateInto(
        value: RotValue,
        schema: RotValue,
        path: String,
        errors: MutableList<ValidationError>,
    ) {
        if (schema is RotValue.BoolValue) {
            if (!schema.value) errors += ValidationError(path, "value is not allowed here")
            return
        }
        val keywords = (schema as? RotValue.MapValue)?.entries ?: return
        checkType(value, keywords["type"], path, errors)
        (keywords["const"])?.let { const ->
            if (!RotValues.deepEquals(value, const)) {
                errors += ValidationError(path, "expected constant ${RotValues.debug(const)}")
            }
        }
        ((keywords["enum"] as? RotValue.ListValue)?.values)?.let { options ->
            if (options.none { RotValues.deepEquals(value, it) }) {
                errors += ValidationError(path, "value is not one of the allowed enum values")
            }
        }
        checkNumber(value, keywords, path, errors)
        checkString(value, keywords, path, errors)
        checkArray(value, keywords, path, errors)
        checkObject(value, keywords, path, errors)
        ((keywords["allOf"] as? RotValue.ListValue)?.values)?.forEach { sub ->
            validateInto(value, sub, path, errors)
        }
        ((keywords["anyOf"] as? RotValue.ListValue)?.values)?.let { options ->
            if (options.none { validate(value, it).isEmpty() }) {
                errors += ValidationError(path, "value matches none of the anyOf schemas")
            }
        }
        ((keywords["oneOf"] as? RotValue.ListValue)?.values)?.let { options ->
            val matches = options.count { validate(value, it).isEmpty() }
            if (matches != 1) {
                errors += ValidationError(path, "value matches $matches oneOf schemas, expected exactly 1")
            }
        }
        keywords["not"]?.let { sub ->
            if (validate(value, sub).isEmpty()) {
                errors += ValidationError(path, "value matches the forbidden 'not' schema")
            }
        }
    }

    private fun typeNameOf(value: RotValue): String =
        when (value) {
            is RotValue.IntValue -> "integer"
            is RotValue.FloatValue -> if (value.value == value.value.toLong().toDouble()) "integer" else "number"
            is RotValue.BoolValue -> "boolean"
            is RotValue.StringValue -> "string"
            RotValue.NullValue, RotValue.UnitValue -> "null"
            is RotValue.ListValue -> "array"
            is RotValue.MapValue -> "object"
            is RotValue.FunctionValue -> "function"
        }

    private fun checkType(
        value: RotValue,
        typeKeyword: RotValue?,
        path: String,
        errors: MutableList<ValidationError>,
    ) {
        val allowed =
            when (typeKeyword) {
                is RotValue.StringValue -> listOf(typeKeyword.value)
                is RotValue.ListValue -> typeKeyword.values.filterIsInstance<RotValue.StringValue>().map { it.value }
                else -> return
            }
        val actual = typeNameOf(value)
        val matches =
            allowed.any { expected ->
                expected == actual || (expected == "number" && actual == "integer")
            }
        if (!matches) {
            errors += ValidationError(path, "expected type ${allowed.joinToString(" or ")}, got $actual")
        }
    }

    private fun checkNumber(
        value: RotValue,
        keywords: Map<String, RotValue>,
        path: String,
        errors: MutableList<ValidationError>,
    ) {
        val number = RotValues.asDouble(value) ?: return

        fun bound(name: String): Double? = keywords[name]?.let { RotValues.asDouble(it) }
        bound("minimum")?.let { if (number < it) errors += ValidationError(path, "$number is below minimum $it") }
        bound("maximum")?.let { if (number > it) errors += ValidationError(path, "$number exceeds maximum $it") }
        bound("exclusiveMinimum")?.let {
            if (number <= it) errors += ValidationError(path, "$number is not above exclusiveMinimum $it")
        }
        bound("exclusiveMaximum")?.let {
            if (number >= it) errors += ValidationError(path, "$number is not below exclusiveMaximum $it")
        }
        bound("multipleOf")?.let { divisor ->
            if (divisor != 0.0) {
                val quotient = number / divisor
                if (kotlin.math.abs(quotient - kotlin.math.round(quotient)) > 1e-9) {
                    errors += ValidationError(path, "$number is not a multiple of $divisor")
                }
            }
        }
    }

    private fun checkString(
        value: RotValue,
        keywords: Map<String, RotValue>,
        path: String,
        errors: MutableList<ValidationError>,
    ) {
        val text = (value as? RotValue.StringValue)?.value ?: return
        val length = text.codePointCount(0, text.length)
        (keywords["minLength"] as? RotValue.IntValue)?.let {
            if (length < it.value) errors += ValidationError(path, "string shorter than minLength ${it.value}")
        }
        (keywords["maxLength"] as? RotValue.IntValue)?.let {
            if (length > it.value) errors += ValidationError(path, "string longer than maxLength ${it.value}")
        }
        (keywords["pattern"] as? RotValue.StringValue)?.let { pattern ->
            val regex = RotRegex.compile(pattern.value)
            val compiled = (regex as? RotRegex.CompileResult.Ok)?.regex
            if (compiled == null) {
                errors += ValidationError(path, "schema pattern '${pattern.value}' does not compile")
            } else if (!compiled.containsMatch(text)) {
                errors += ValidationError(path, "string does not match pattern '${pattern.value}'")
            }
        }
    }

    private fun checkArray(
        value: RotValue,
        keywords: Map<String, RotValue>,
        path: String,
        errors: MutableList<ValidationError>,
    ) {
        val items = (value as? RotValue.ListValue)?.values ?: return
        (keywords["minItems"] as? RotValue.IntValue)?.let {
            if (items.size < it.value) errors += ValidationError(path, "array shorter than minItems ${it.value}")
        }
        (keywords["maxItems"] as? RotValue.IntValue)?.let {
            if (items.size > it.value) errors += ValidationError(path, "array longer than maxItems ${it.value}")
        }
        if ((keywords["uniqueItems"] as? RotValue.BoolValue)?.value == true) {
            val duplicate =
                items.indices.any { i ->
                    (i + 1 until items.size).any { j -> RotValues.deepEquals(items[i], items[j]) }
                }
            if (duplicate) errors += ValidationError(path, "array items are not unique")
        }
        keywords["items"]?.let { itemSchema ->
            items.forEachIndexed { index, item -> validateInto(item, itemSchema, "$path/$index", errors) }
        }
    }

    private fun checkObject(
        value: RotValue,
        keywords: Map<String, RotValue>,
        path: String,
        errors: MutableList<ValidationError>,
    ) {
        val entries = (value as? RotValue.MapValue)?.entries ?: return
        ((keywords["required"] as? RotValue.ListValue)?.values)
            ?.filterIsInstance<RotValue.StringValue>()
            ?.forEach { required ->
                if (required.value !in entries) {
                    errors += ValidationError(path, "missing required property '${required.value}'")
                }
            }
        val properties = (keywords["properties"] as? RotValue.MapValue)?.entries ?: emptyMap()
        for ((key, propertySchema) in properties) {
            entries[key]?.let { validateInto(it, propertySchema, "$path/${RotJsonPatch.escapeSegment(key)}", errors) }
        }
        when (val additional = keywords["additionalProperties"]) {
            is RotValue.BoolValue ->
                if (!additional.value) {
                    for (key in entries.keys - properties.keys) {
                        errors += ValidationError(path, "additional property '$key' is not allowed")
                    }
                }
            is RotValue.MapValue ->
                for ((key, entry) in entries) {
                    if (key !in properties) {
                        validateInto(entry, additional, "$path/${RotJsonPatch.escapeSegment(key)}", errors)
                    }
                }
            else -> Unit
        }
        (keywords["minProperties"] as? RotValue.IntValue)?.let {
            if (entries.size < it.value) errors += ValidationError(path, "object has fewer than ${it.value} properties")
        }
        (keywords["maxProperties"] as? RotValue.IntValue)?.let {
            if (entries.size > it.value) errors += ValidationError(path, "object has more than ${it.value} properties")
        }
    }
}

/** INI configuration files: `[section]` headers, `key = value`, `;`/`#` comments. */
public object RotIni {
    public data class Document(
        public val sections: Map<String, Map<String, String>>,
    ) {
        public fun get(
            section: String,
            key: String,
        ): String? = sections[section]?.get(key)

        public fun toRotValue(): RotValue =
            RotValue.MapValue(
                sections.mapValues { (_, entries) ->
                    RotValue.MapValue(entries.mapValues { (_, value) -> RotValue.StringValue(value) })
                },
            )
    }

    public sealed interface ParseResult {
        public data class Ok(
            public val document: Document,
        ) : ParseResult

        public data class Failed(
            public val message: String,
            public val line: Int,
        ) : ParseResult
    }

    /**
     * Parses INI text. Keys before any section land in the empty section `""`.
     * Values may be quoted with double quotes to keep spaces and comment
     * characters; unquoted values have trailing `;` comments stripped.
     * Duplicate keys keep the last value.
     */
    public fun parse(text: String): ParseResult {
        val sections = LinkedHashMap<String, LinkedHashMap<String, String>>()
        var current = sections.getOrPut("") { LinkedHashMap() }
        val lines = text.lines()
        for ((index, rawLine) in lines.withIndex()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith(";") || line.startsWith("#")) continue
            if (line.startsWith("[")) {
                if (!line.endsWith("]") || line.length < 3) {
                    return ParseResult.Failed("Malformed section header", index + 1)
                }
                val name = line.substring(1, line.length - 1).trim()
                if (name.isEmpty()) return ParseResult.Failed("Empty section name", index + 1)
                current = sections.getOrPut(name) { LinkedHashMap() }
                continue
            }
            val separator = line.indexOfFirst { it == '=' || it == ':' }
            if (separator <= 0) return ParseResult.Failed("Expected 'key = value'", index + 1)
            val key = line.substring(0, separator).trim()
            var value = line.substring(separator + 1).trim()
            value =
                if (value.length >= 2 && value.first() == '"' && value.last() == '"') {
                    value
                        .substring(1, value.length - 1)
                        .replace("\\\"", "\"")
                        .replace("\\n", "\n")
                        .replace("\\\\", "\\")
                } else {
                    val comment = value.indexOf(" ;")
                    if (comment >= 0) value.substring(0, comment).trim() else value
                }
            current[key] = value
        }
        val cleaned = sections.filterValues { it.isNotEmpty() }
        return ParseResult.Ok(Document(cleaned))
    }

    public fun render(document: Document): String {
        val out = StringBuilder()
        val ordered = document.sections.entries.sortedBy { if (it.key.isEmpty()) "" else "z" + it.key }
        for ((section, entries) in ordered) {
            if (section.isNotEmpty()) {
                if (out.isNotEmpty()) out.append('\n')
                out.append('[').append(section).append("]\n")
            }
            for ((key, value) in entries) {
                val rendered =
                    if (value.any { it == ';' || it == '#' } || value != value.trim()) {
                        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""
                    } else {
                        value
                    }
                out
                    .append(key)
                    .append(" = ")
                    .append(rendered)
                    .append('\n')
            }
        }
        return out.toString()
    }
}

internal fun registerDataFormatsLib(registry: HostRegistry): List<HostFunctionDoc> {
    val docs = mutableListOf<HostFunctionDoc>()

    fun register(
        name: String,
        params: List<HostParameter>,
        returnType: String,
        summary: String,
        body: (List<RotValue>) -> RotValue,
    ) {
        registry.register(HostSignature(name, params, returnType)) { args -> body(args) }
        docs +=
            HostFunctionDoc(
                name,
                "data",
                summary,
                "$name(${params.joinToString(", ") { "${it.name}: ${it.typeName}" }}) -> $returnType",
            )
    }

    fun text(
        args: List<RotValue>,
        index: Int,
    ): String = (args[index] as RotValue.StringValue).value

    fun json(
        args: List<RotValue>,
        index: Int,
    ): RotValue =
        when (val parsed = RotJson.parse(text(args, index))) {
            is RotJson.ParseResult.Ok -> parsed.value
            is RotJson.ParseResult.Failed ->
                throw IllegalArgumentException("Invalid JSON: ${parsed.error.message}")
        }
    register("xmlParse", listOf(HostParameter("text", "String")), "Map", "Parse XML into a node map") { args ->
        when (val parsed = RotXml.parse(text(args, 0))) {
            is RotXml.ParseResult.Ok -> parsed.root.toRotValue()
            is RotXml.ParseResult.Failed ->
                throw IllegalArgumentException("XML error at ${parsed.line}:${parsed.column}: ${parsed.message}")
        }
    }
    register("xmlRender", listOf(HostParameter("node", "Map")), "String", "Render an XML node map") { args ->
        val node =
            XmlNode.fromRotValue(args[0])
                ?: throw IllegalArgumentException("xmlRender needs a node map from xmlParse")
        RotValue.StringValue(RotXml.render(node))
    }
    register("csvTable", listOf(HostParameter("text", "String")), "List", "Parse CSV into typed row maps") { args ->
        RotValue.ListValue(RotCsvTable.parse(text(args, 0)).typedRows().map { RotValue.MapValue(it) })
    }
    register(
        "csvDelimiter",
        listOf(HostParameter("text", "String")),
        "String",
        "Sniff the CSV delimiter",
    ) { args ->
        RotValue.StringValue(RotCsvTable.sniffDelimiter(text(args, 0)).toString())
    }
    register(
        "jsonPatch",
        listOf(HostParameter("document", "String"), HostParameter("patch", "String")),
        "String",
        "Apply a JSON Patch document",
    ) { args ->
        when (val result = RotJsonPatch.apply(json(args, 0), json(args, 1))) {
            is RotJsonPatch.Result.Ok -> RotValue.StringValue(RotJson.stringify(result.value))
            is RotJsonPatch.Result.Failed ->
                throw IllegalArgumentException("JSON Patch failed at operation ${result.operationIndex}: ${result.message}")
        }
    }
    register(
        "jsonMergePatch",
        listOf(HostParameter("document", "String"), HostParameter("patch", "String")),
        "String",
        "Apply a JSON Merge Patch",
    ) { args ->
        RotValue.StringValue(RotJson.stringify(RotJsonPatch.mergePatch(json(args, 0), json(args, 1))))
    }
    register(
        "jsonDiff",
        listOf(HostParameter("from", "String"), HostParameter("to", "String")),
        "String",
        "Build a JSON Patch between two documents",
    ) { args ->
        RotValue.StringValue(RotJson.stringify(RotJsonPatch.diff(json(args, 0), json(args, 1))))
    }
    register(
        "jsonValidate",
        listOf(HostParameter("document", "String"), HostParameter("schema", "String")),
        "List",
        "Validate JSON against a schema; returns error strings",
    ) { args ->
        RotValue.ListValue(
            RotJsonSchema.validate(json(args, 0), json(args, 1)).map { RotValue.StringValue(it.toString()) },
        )
    }
    register("iniParse", listOf(HostParameter("text", "String")), "Map", "Parse an INI document") { args ->
        when (val parsed = RotIni.parse(text(args, 0))) {
            is RotIni.ParseResult.Ok -> parsed.document.toRotValue()
            is RotIni.ParseResult.Failed ->
                throw IllegalArgumentException("INI error at line ${parsed.line}: ${parsed.message}")
        }
    }
    return docs
}
