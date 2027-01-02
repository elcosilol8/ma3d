package dev.ma3d.rotlang

/**
 * Host API compatibility checking: compares two snapshots of the host
 * function surface (the signatures a game script was written against versus
 * the ones a new engine build registers) and classifies every difference.
 *
 * The host API is Rotlang's one path to the engine, so its evolution rules
 * matter as much as the language's: adding a function is safe, removing one
 * breaks every game that calls it, renaming a parameter breaks named
 * arguments, widening a parameter type is safe (old calls still typecheck),
 * and narrowing a return type is safe (old slots still accept the value,
 * with Int widening to Float where needed). Anything the checker cannot
 * prove safe is reported as breaking; silence is never treated as proof.
 *
 * The report suggests the semantic-version bump the change requires, which
 * is what Studio shows before an engine upgrade and what CI asserts when a
 * wave claims to be non-breaking.
 */
public object HostCompat {
    /** How one signature difference affects existing game scripts. */
    public enum class Impact {
        /** Existing scripts keep compiling and behaving the same. */
        COMPATIBLE,

        /** Existing scripts may stop compiling or change meaning. */
        BREAKING,
    }

    /** The kind of one signature difference. */
    public enum class ChangeKind {
        FUNCTION_ADDED,
        FUNCTION_REMOVED,
        PARAMETER_ADDED,
        PARAMETER_REMOVED,
        PARAMETER_RENAMED,
        PARAMETER_TYPE_CHANGED,
        RETURN_TYPE_CHANGED,
    }

    /** One classified difference between the old and new host surface. */
    public data class Change(
        public val kind: ChangeKind,
        public val functionName: String,
        public val impact: Impact,
        public val detail: String,
    ) {
        public val isBreaking: Boolean
            get() = impact == Impact.BREAKING

        override fun toString(): String = "${if (isBreaking) "BREAKING" else "ok      "} $functionName: $detail"
    }

    /** The full comparison of two host surfaces. */
    public data class Report(
        public val changes: List<Change>,
        public val oldFunctionCount: Int,
        public val newFunctionCount: Int,
    ) {
        public val breaking: List<Change>
            get() = changes.filter { it.isBreaking }

        public val compatible: List<Change>
            get() = changes.filter { !it.isBreaking }

        /** True when no existing script can break. */
        public val isCompatible: Boolean
            get() = breaking.isEmpty()

        /**
         * The smallest version bump that honestly describes this change:
         * major for breaking, minor for additions, patch when nothing (or
         * only provably-safe widenings) changed. Pre-1.0 versions follow
         * the semver convention that breaking changes bump minor.
         */
        public fun suggestedBump(current: SemVer): SemVer =
            when {
                breaking.isNotEmpty() && current.major == 0L -> current.bumpMinor()
                breaking.isNotEmpty() -> current.bumpMajor()
                changes.any { it.kind == ChangeKind.FUNCTION_ADDED } -> current.bumpMinor()
                else -> current.bumpPatch()
            }

        /** Human-readable report, breaking changes first. */
        public fun render(): String {
            val out = StringBuilder()
            out.append("Host API: $oldFunctionCount -> $newFunctionCount functions, ")
            out.append("${breaking.size} breaking, ${compatible.size} compatible change(s)\n")
            for (change in breaking + compatible) {
                out.append("  ").append(change.toString()).append('\n')
            }
            if (changes.isEmpty()) out.append("  (no changes)\n")
            return out.toString().trimEnd()
        }
    }

    /** Compares two signature snapshots (order does not matter). */
    public fun compare(
        old: List<HostSignature>,
        new: List<HostSignature>,
    ): Report {
        val oldByName = old.associateBy { it.name }
        val newByName = new.associateBy { it.name }
        val changes = mutableListOf<Change>()
        for (name in (oldByName.keys + newByName.keys).sorted()) {
            val before = oldByName[name]
            val after = newByName[name]
            when {
                before == null && after != null ->
                    changes +=
                        Change(
                            ChangeKind.FUNCTION_ADDED,
                            name,
                            Impact.COMPATIBLE,
                            "added ${after.render()}",
                        )
                before != null && after == null ->
                    changes +=
                        Change(
                            ChangeKind.FUNCTION_REMOVED,
                            name,
                            Impact.BREAKING,
                            "removed ${before.render()}; scripts calling it no longer compile",
                        )
                before != null && after != null -> changes += compareFunction(before, after)
            }
        }
        return Report(changes, old.size, new.size)
    }

    /** Compares the live signature surface of two registries. */
    public fun compare(
        old: HostRegistry,
        new: HostRegistry,
    ): Report = compare(old.signatures(), new.signatures())

    private fun compareFunction(
        before: HostSignature,
        after: HostSignature,
    ): List<Change> {
        val changes = mutableListOf<Change>()
        val common = minOf(before.parameters.size, after.parameters.size)
        for (index in 0 until common) {
            val oldParam = before.parameters[index]
            val newParam = after.parameters[index]
            if (oldParam.name != newParam.name) {
                changes +=
                    Change(
                        ChangeKind.PARAMETER_RENAMED,
                        before.name,
                        Impact.BREAKING,
                        "parameter ${index + 1} renamed '${oldParam.name}' -> '${newParam.name}'; " +
                            "named arguments using the old name break",
                    )
            }
            if (oldParam.typeName != newParam.typeName) {
                val widened = acceptsAtLeast(oldParam.typeName, newParam.typeName)
                changes +=
                    Change(
                        ChangeKind.PARAMETER_TYPE_CHANGED,
                        before.name,
                        if (widened) Impact.COMPATIBLE else Impact.BREAKING,
                        "parameter '${newParam.name}' type ${oldParam.typeName} -> ${newParam.typeName}" +
                            if (widened) " (accepts everything it did before)" else " (old calls may no longer typecheck)",
                    )
            }
        }
        if (after.parameters.size > before.parameters.size) {
            val added = after.parameters.drop(before.parameters.size)
            changes +=
                Change(
                    ChangeKind.PARAMETER_ADDED,
                    before.name,
                    Impact.BREAKING,
                    "gained required parameter(s) ${added.joinToString(", ") { "${it.name}: ${it.typeName}" }}; " +
                        "host functions have no defaults, so old calls have the wrong arity",
                )
        }
        if (before.parameters.size > after.parameters.size) {
            val removed = before.parameters.drop(after.parameters.size)
            changes +=
                Change(
                    ChangeKind.PARAMETER_REMOVED,
                    before.name,
                    Impact.BREAKING,
                    "lost parameter(s) ${removed.joinToString(", ") { "${it.name}: ${it.typeName}" }}; " +
                        "old calls have the wrong arity",
                )
        }
        if (before.returnTypeName != after.returnTypeName) {
            // A return type may narrow safely: every value the new type
            // produces must fit slots written for the old type.
            val narrowed = acceptsAtLeast(after.returnTypeName, before.returnTypeName)
            changes +=
                Change(
                    ChangeKind.RETURN_TYPE_CHANGED,
                    before.name,
                    if (narrowed) Impact.COMPATIBLE else Impact.BREAKING,
                    "return type ${before.returnTypeName} -> ${after.returnTypeName}" +
                        if (narrowed) {
                            " (new values fit old slots)"
                        } else {
                            " (old slots may reject new values)"
                        },
                )
        }
        return changes
    }

    /**
     * True when every value of type [narrower] is accepted where [wider] is
     * declared, under Rotlang's assignability: Int widens to Float, `T`
     * fits `T?` and `Any`, a union member fits the union, and containers
     * are covariant in their element type. Unparseable or unrelated types
     * are only accepted when identical, so unknown changes stay breaking.
     */
    public fun acceptsAtLeast(
        narrower: String,
        wider: String,
    ): Boolean {
        val from = parseType(narrower) ?: return narrower == wider
        val to = parseType(wider) ?: return false
        return accepts(from, to)
    }

    private sealed interface TypeShape {
        data class Named(
            val name: String,
        ) : TypeShape

        data class Generic(
            val name: String,
            val arguments: List<TypeShape>,
        ) : TypeShape

        data class Nullable(
            val inner: TypeShape,
        ) : TypeShape

        data class Union(
            val members: List<TypeShape>,
        ) : TypeShape

        data class Function(
            val parameters: List<TypeShape>,
            val returnType: TypeShape,
        ) : TypeShape
    }

    @Suppress("CyclomaticComplexMethod") // exhaustive type-shape dispatch
    private fun accepts(
        from: TypeShape,
        to: TypeShape,
    ): Boolean {
        if (from == to) return true
        if (to is TypeShape.Named && to.name == "Any") return true
        if (from is TypeShape.Named && from.name == "Any") return false
        if (to is TypeShape.Nullable) {
            if (from is TypeShape.Named && from.name == "Null") return true
            val inner = if (from is TypeShape.Nullable) from.inner else from
            return accepts(inner, to.inner)
        }
        if (from is TypeShape.Nullable) return false
        // Source union first: every member must fit the target, which may
        // itself be a union each member fits into separately.
        if (from is TypeShape.Union) return from.members.all { accepts(it, to) }
        if (to is TypeShape.Union) return to.members.any { accepts(from, it) }
        if (from is TypeShape.Named && to is TypeShape.Named) {
            return from.name == "Int" && to.name == "Float"
        }
        if (from is TypeShape.Generic && to is TypeShape.Generic) {
            if (from.name != to.name || from.arguments.size != to.arguments.size) return false
            // Map keys are invariant (a Map<Int, _> is not a Map<Float, _>
            // for lookup), values and list elements are covariant.
            return from.arguments.zip(to.arguments).withIndex().all { (index, pair) ->
                if (from.name == "Map" && index == 0) pair.first == pair.second else accepts(pair.first, pair.second)
            }
        }
        if (from is TypeShape.Function && to is TypeShape.Function) {
            if (from.parameters.size != to.parameters.size) return false
            val parametersOk =
                from.parameters.zip(to.parameters).all { (fromParam, toParam) -> accepts(toParam, fromParam) }
            return parametersOk && accepts(from.returnType, to.returnType)
        }
        // Bare List/Map accept any parameterisation and vice versa only in
        // the widening direction: List<Int> fits List, List does not fit
        // List<Int>.
        if (from is TypeShape.Generic && to is TypeShape.Named) return from.name == to.name
        return false
    }

    /** Minimal parser for the host type grammar; null when malformed. */
    private fun parseType(text: String): TypeShape? {
        val parser = TypeShapeParser(text.trim())
        val shape = parser.parseUnion() ?: return null
        parser.skipSpaces()
        return if (parser.atEnd()) shape else null
    }

    private class TypeShapeParser(
        private val text: String,
    ) {
        private var position = 0

        fun atEnd(): Boolean = position >= text.length

        fun skipSpaces() {
            while (position < text.length && text[position] == ' ') position += 1
        }

        private fun peek(): Char? {
            skipSpaces()
            return text.getOrNull(position)
        }

        private fun expect(char: Char): Boolean {
            skipSpaces()
            if (text.getOrNull(position) != char) return false
            position += 1
            return true
        }

        fun parseUnion(): TypeShape? {
            val first = parsePostfix() ?: return null
            val members = mutableListOf(first)
            while (peek() == '|') {
                position += 1
                members += parsePostfix() ?: return null
            }
            return if (members.size == 1) first else TypeShape.Union(members)
        }

        private fun parsePostfix(): TypeShape? {
            var shape = parsePrimary() ?: return null
            while (peek() == '?') {
                position += 1
                shape = if (shape is TypeShape.Nullable) shape else TypeShape.Nullable(shape)
            }
            return shape
        }

        private fun parsePrimary(): TypeShape? {
            skipSpaces()
            if (peek() == '(') {
                position += 1
                val parameters = mutableListOf<TypeShape>()
                if (peek() != ')') {
                    while (true) {
                        // Named parameters `(amount: Int) -> Bool`: the
                        // name is documentation, the shape is the type.
                        val saved = position
                        val maybeName = parseName()
                        if (maybeName != null && peek() == ':') {
                            position += 1
                        } else {
                            position = saved
                        }
                        parameters += parseUnion() ?: return null
                        if (!expect(',')) break
                    }
                }
                if (!expect(')')) return null
                skipSpaces()
                if (!text.startsWith("->", position)) {
                    // Parenthesised single type, e.g. (Int | String)?
                    return if (parameters.size == 1) parameters[0] else null
                }
                position += 2
                val returnType = parseUnion() ?: return null
                return TypeShape.Function(parameters, returnType)
            }
            val name = parseName() ?: return null
            if (peek() == '.') {
                // Receiver function type `Int.() -> Unit`: the receiver
                // behaves like a leading parameter for compatibility.
                position += 1
                val rest = parsePrimary() as? TypeShape.Function ?: return null
                return TypeShape.Function(
                    listOf(TypeShape.Named(name)) + rest.parameters,
                    rest.returnType,
                )
            }
            if (peek() == '<') {
                position += 1
                val arguments = mutableListOf<TypeShape>()
                while (true) {
                    arguments += parseUnion() ?: return null
                    if (!expect(',')) break
                }
                if (!expect('>')) return null
                return TypeShape.Generic(name, arguments)
            }
            return TypeShape.Named(name)
        }

        private fun parseName(): String? {
            skipSpaces()
            val start = position
            while (position < text.length && (text[position].isLetterOrDigit() || text[position] == '_')) {
                position += 1
            }
            return if (position == start) null else text.substring(start, position)
        }
    }
}
