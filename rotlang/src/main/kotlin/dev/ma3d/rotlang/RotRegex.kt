package dev.ma3d.rotlang

/**
 * A small regular-expression engine written for Rotlang: parser to AST,
 * compilation to a Thompson NFA program, and a backtracking matcher with a
 * step budget so hostile patterns fail as data instead of hanging.
 *
 * Supported: literals, `.`, character classes `[a-z]` / `[^a-z]` with escapes,
 * `\d \w \s \D \W \S`, `\b` word boundary, anchors `^` `$`, alternation `|`,
 * capturing groups `(...)`, non-capturing `(?:...)`, named groups
 * `(?<name>...)`, greedy and lazy quantifiers `* + ? {n} {n,} {n,m}`, and the
 * flags `i` (case-insensitive), `m` (multiline anchors), `s` (dot matches
 * newline). Backreferences and lookaround are intentionally unsupported.
 */
public class RotRegex private constructor(
    public val pattern: String,
    public val flags: String,
    private val program: List<Instr>,
    public val groupCount: Int,
    public val groupNames: Map<String, Int>,
) {
    /** One match: whole span plus capture groups (null entries did not participate). */
    public data class Match(
        public val value: String,
        public val start: Int,
        public val end: Int,
        public val groups: List<String?>,
        public val namedGroups: Map<String, String?>,
    ) {
        public fun group(index: Int): String? = groups.getOrNull(index)

        public fun group(name: String): String? = namedGroups[name]
    }

    public sealed interface CompileResult {
        public data class Ok(
            public val regex: RotRegex,
        ) : CompileResult

        public data class Failed(
            public val message: String,
            public val position: Int,
        ) : CompileResult
    }

    private sealed interface Instr {
        data class CharMatch(
            val predicate: (Char) -> Boolean,
            val description: String,
        ) : Instr

        data class Split(
            val first: Int,
            val second: Int,
        ) : Instr

        data class Jump(
            val target: Int,
        ) : Instr

        data class Save(
            val slot: Int,
        ) : Instr

        data class Assert(
            val kind: AssertKind,
        ) : Instr

        data object Match : Instr
    }

    private enum class AssertKind { START_TEXT, END_TEXT, START_LINE, END_LINE, WORD_BOUNDARY, NOT_WORD_BOUNDARY }

    private val multiline: Boolean = 'm' in flags

    /** First match anywhere in [input], or null. [stepLimit] bounds backtracking work. */
    public fun find(
        input: String,
        startAt: Int = 0,
        stepLimit: Int = DEFAULT_STEP_LIMIT,
    ): Match? {
        var start = startAt.coerceIn(0, input.length)
        while (start <= input.length) {
            val slots = runAt(input, start, stepLimit)
            if (slots != null) return toMatch(input, slots)
            start++
        }
        return null
    }

    /** Match anchored at the start of [input] (the pattern may end anywhere). */
    public fun matchPrefix(
        input: String,
        stepLimit: Int = DEFAULT_STEP_LIMIT,
    ): Match? {
        val slots = runAt(input, 0, stepLimit) ?: return null
        return toMatch(input, slots)
    }

    /** True when the pattern matches the whole [input]. */
    public fun matchesEntire(
        input: String,
        stepLimit: Int = DEFAULT_STEP_LIMIT,
    ): Boolean {
        val match = matchPrefix(input, stepLimit) ?: return false
        return match.end == input.length
    }

    public fun containsMatch(input: String): Boolean = find(input) != null

    /** All non-overlapping matches, left to right; empty matches advance by one. */
    public fun findAll(
        input: String,
        stepLimit: Int = DEFAULT_STEP_LIMIT,
    ): List<Match> {
        val result = mutableListOf<Match>()
        var position = 0
        while (position <= input.length) {
            val match = find(input, position, stepLimit) ?: break
            result += match
            position = if (match.end > match.start) match.end else match.end + 1
        }
        return result
    }

    /**
     * Replaces every match. [replacement] may reference groups as `$1`, `$name`
     * or `${name}`; `$$` is a literal dollar sign.
     */
    public fun replaceAll(
        input: String,
        replacement: String,
    ): String {
        val out = StringBuilder()
        var position = 0
        for (match in findAll(input)) {
            out.append(input, position, match.start)
            out.append(expandReplacement(replacement, match))
            position = match.end
        }
        out.append(input, position, input.length)
        return out.toString()
    }

    public fun replaceFirst(
        input: String,
        replacement: String,
    ): String {
        val match = find(input) ?: return input
        return input.substring(0, match.start) +
            expandReplacement(replacement, match) +
            input.substring(match.end)
    }

    /** Splits [input] around matches; [limit] caps the number of pieces (0 = no cap). */
    public fun split(
        input: String,
        limit: Int = 0,
    ): List<String> {
        val pieces = mutableListOf<String>()
        var position = 0
        for (match in findAll(input)) {
            if (limit > 0 && pieces.size >= limit - 1) break
            pieces += input.substring(position, match.start)
            position = match.end
        }
        pieces += input.substring(position)
        return pieces
    }

    private fun expandReplacement(
        replacement: String,
        match: Match,
    ): String {
        val out = StringBuilder()
        var i = 0
        while (i < replacement.length) {
            val ch = replacement[i]
            if (ch != '$' || i + 1 >= replacement.length) {
                out.append(ch)
                i++
                continue
            }
            val next = replacement[i + 1]
            when {
                next == '$' -> {
                    out.append('$')
                    i += 2
                }
                next == '{' -> {
                    val close = replacement.indexOf('}', i + 2)
                    if (close < 0) {
                        out.append(ch)
                        i++
                    } else {
                        val name = replacement.substring(i + 2, close)
                        out.append(match.group(name) ?: match.group(name.toIntOrNull() ?: -1) ?: "")
                        i = close + 1
                    }
                }
                next.isDigit() -> {
                    var j = i + 1
                    while (j < replacement.length && replacement[j].isDigit()) j++
                    val index = replacement.substring(i + 1, j).toInt()
                    out.append(match.group(index) ?: "")
                    i = j
                }
                next.isLetter() || next == '_' -> {
                    var j = i + 1
                    while (j < replacement.length &&
                        (replacement[j].isLetterOrDigit() || replacement[j] == '_')
                    ) {
                        j++
                    }
                    out.append(match.group(replacement.substring(i + 1, j)) ?: "")
                    i = j
                }
                else -> {
                    out.append(ch)
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun toMatch(
        input: String,
        slots: IntArray,
    ): Match {
        val start = slots[0]
        val end = slots[1]
        val groups =
            (0..groupCount).map { group ->
                val s = slots[group * 2]
                val e = slots[group * 2 + 1]
                if (s >= 0 && e >= s) input.substring(s, e) else null
            }
        val named = groupNames.mapValues { (_, index) -> groups.getOrNull(index) }
        return Match(input.substring(start, end), start, end, groups, named)
    }

    private class BacktrackFrame(
        val pc: Int,
        val position: Int,
        val slots: IntArray,
    )

    /** Runs the program anchored at [start]; returns capture slots or null. */
    private fun runAt(
        input: String,
        start: Int,
        stepLimit: Int,
    ): IntArray? {
        val slotCount = (groupCount + 1) * 2
        val initial = IntArray(slotCount) { -1 }
        initial[0] = start
        val stack = ArrayDeque<BacktrackFrame>()
        var pc = 0
        var position = start
        var slots = initial
        var steps = 0
        // Epsilon-loop guard: (pc, position) pairs already explored on this path.
        val visited = HashSet<Long>()
        while (true) {
            if (++steps > stepLimit) return null
            when (val instr = program[pc]) {
                is Instr.CharMatch -> {
                    if (position < input.length && instr.predicate(input[position])) {
                        position++
                        pc++
                        visited.clear()
                    } else if (!backtrack(stack)) {
                        return null
                    } else {
                        val frame = stack.removeLast()
                        pc = frame.pc
                        position = frame.position
                        slots = frame.slots
                    }
                }
                is Instr.Split -> {
                    val key = (pc.toLong() shl 32) or position.toLong()
                    if (!visited.add(key)) {
                        // Empty loop: take the exit branch only.
                        pc = instr.second
                    } else {
                        stack.addLast(BacktrackFrame(instr.second, position, slots.copyOf()))
                        pc = instr.first
                    }
                }
                is Instr.Jump -> {
                    val key = (pc.toLong() shl 32) or position.toLong()
                    if (!visited.add(key)) {
                        if (stack.isEmpty()) return null
                        val frame = stack.removeLast()
                        pc = frame.pc
                        position = frame.position
                        slots = frame.slots
                    } else {
                        pc = instr.target
                    }
                }
                is Instr.Save -> {
                    slots = slots.copyOf()
                    slots[instr.slot] = position
                    pc++
                }
                is Instr.Assert -> {
                    if (assertHolds(instr.kind, input, position)) {
                        pc++
                    } else if (stack.isEmpty()) {
                        return null
                    } else {
                        val frame = stack.removeLast()
                        pc = frame.pc
                        position = frame.position
                        slots = frame.slots
                    }
                }
                Instr.Match -> {
                    slots = slots.copyOf()
                    slots[1] = position
                    return slots
                }
            }
        }
    }

    private fun backtrack(stack: ArrayDeque<BacktrackFrame>): Boolean = stack.isNotEmpty()

    private fun assertHolds(
        kind: AssertKind,
        input: String,
        position: Int,
    ): Boolean =
        when (kind) {
            AssertKind.START_TEXT -> position == 0
            AssertKind.END_TEXT -> position == input.length
            AssertKind.START_LINE ->
                position == 0 || (multiline && input[position - 1] == '\n')
            AssertKind.END_LINE ->
                position == input.length || (multiline && input[position] == '\n')
            AssertKind.WORD_BOUNDARY -> isWordBoundary(input, position)
            AssertKind.NOT_WORD_BOUNDARY -> !isWordBoundary(input, position)
        }

    private fun isWordBoundary(
        input: String,
        position: Int,
    ): Boolean {
        val before = position > 0 && isWordChar(input[position - 1])
        val after = position < input.length && isWordChar(input[position])
        return before != after
    }

    public companion object {
        public const val DEFAULT_STEP_LIMIT: Int = 200_000

        internal fun isWordChar(ch: Char): Boolean = ch.isLetterOrDigit() || ch == '_'

        /** Compiles [pattern] with [flags] drawn from `ims`; errors are data. */
        public fun compile(
            pattern: String,
            flags: String = "",
        ): CompileResult {
            for (flag in flags) {
                if (flag !in "ims") {
                    return CompileResult.Failed("Unknown regex flag '$flag' (supported: i, m, s)", 0)
                }
            }
            val parser = PatternParser(pattern, flags)
            return try {
                val ast = parser.parse()
                val compiler = Compiler()
                compiler.emit(Instr.Save(0))
                compiler.compileNode(ast)
                compiler.emit(Instr.Match)
                CompileResult.Ok(
                    RotRegex(pattern, flags, compiler.program, parser.groupCount, parser.groupNames),
                )
            } catch (failure: PatternFailure) {
                CompileResult.Failed(failure.message ?: "Invalid pattern", failure.position)
            }
        }

        /** Compiles or throws [IllegalArgumentException]; for known-good patterns. */
        public fun of(
            pattern: String,
            flags: String = "",
        ): RotRegex =
            when (val result = compile(pattern, flags)) {
                is CompileResult.Ok -> result.regex
                is CompileResult.Failed ->
                    throw IllegalArgumentException("Invalid regex '$pattern': ${result.message}")
            }
    }

    private class PatternFailure(
        message: String,
        val position: Int,
    ) : RuntimeException(message)

    private sealed interface Node {
        data object Empty : Node

        data class CharNode(
            val predicate: (Char) -> Boolean,
            val description: String,
        ) : Node

        data class Sequence(
            val nodes: List<Node>,
        ) : Node

        data class Alternate(
            val branches: List<Node>,
        ) : Node

        data class Repeat(
            val node: Node,
            val min: Int,
            val max: Int,
            val greedy: Boolean,
        ) : Node

        data class Group(
            val index: Int?,
            val node: Node,
        ) : Node

        data class AssertNode(
            val kind: AssertKind,
        ) : Node
    }

    private class Compiler {
        val program: MutableList<Instr> = mutableListOf()

        fun emit(instr: Instr): Int {
            program += instr
            return program.size - 1
        }

        fun compileNode(node: Node) {
            when (node) {
                Node.Empty -> Unit
                is Node.CharNode -> emit(Instr.CharMatch(node.predicate, node.description))
                is Node.AssertNode -> emit(Instr.Assert(node.kind))
                is Node.Sequence -> node.nodes.forEach { compileNode(it) }
                is Node.Group -> {
                    if (node.index != null) emit(Instr.Save(node.index * 2))
                    compileNode(node.node)
                    if (node.index != null) emit(Instr.Save(node.index * 2 + 1))
                }
                is Node.Alternate -> compileAlternate(node.branches)
                is Node.Repeat -> compileRepeat(node)
            }
        }

        private fun compileAlternate(branches: List<Node>) {
            if (branches.size == 1) {
                compileNode(branches[0])
                return
            }
            val jumpFixups = mutableListOf<Int>()
            branches.forEachIndexed { index, branch ->
                if (index == branches.size - 1) {
                    compileNode(branch)
                } else {
                    val splitAt = emit(Instr.Split(0, 0))
                    val branchStart = program.size
                    compileNode(branch)
                    jumpFixups += emit(Instr.Jump(0))
                    val nextStart = program.size
                    program[splitAt] = Instr.Split(branchStart, nextStart)
                }
            }
            val end = program.size
            for (fixup in jumpFixups) program[fixup] = Instr.Jump(end)
        }

        private fun compileRepeat(node: Node.Repeat) {
            // Required copies first. For an unbounded repeat with min > 0 the
            // plus-tail loop below supplies the last required copy, so only
            // min - 1 are emitted here (otherwise a+? would require two).
            val required = if (node.max < 0 && node.min > 0) node.min - 1 else node.min
            repeat(required) { compileNode(node.node) }
            when {
                node.max < 0 -> {
                    if (node.min == 0) {
                        // Star: L: split(body, end) / body / jump L / end
                        val splitAt = emit(Instr.Split(0, 0))
                        val bodyStart = program.size
                        compileNode(node.node)
                        emit(Instr.Jump(splitAt))
                        val end = program.size
                        program[splitAt] =
                            if (node.greedy) {
                                Instr.Split(bodyStart, end)
                            } else {
                                Instr.Split(end, bodyStart)
                            }
                    } else {
                        // Plus-tail after the required copies.
                        val bodyStart = program.size
                        compileNode(node.node)
                        val splitAt = emit(Instr.Split(0, 0))
                        val end = program.size
                        program[splitAt] =
                            if (node.greedy) {
                                Instr.Split(bodyStart, end)
                            } else {
                                Instr.Split(end, bodyStart)
                            }
                    }
                }
                node.max > node.min -> {
                    // Optional copies, nested so skipping one skips the rest.
                    val splits = mutableListOf<Int>()
                    repeat(node.max - node.min) {
                        splits += emit(Instr.Split(0, 0))
                        val bodyStart = program.size
                        compileNode(node.node)
                        val splitAt = splits.last()
                        program[splitAt] =
                            if (node.greedy) {
                                Instr.Split(bodyStart, -1)
                            } else {
                                Instr.Split(-1, bodyStart)
                            }
                    }
                    val end = program.size
                    for (splitAt in splits) {
                        val split = program[splitAt] as Instr.Split
                        program[splitAt] =
                            Instr.Split(
                                if (split.first == -1) end else split.first,
                                if (split.second == -1) end else split.second,
                            )
                    }
                }
                else -> Unit // exact count already emitted
            }
        }
    }

    private class PatternParser(
        private val pattern: String,
        private val flags: String,
    ) {
        private var pos: Int = 0
        var groupCount: Int = 0
            private set
        val groupNames: MutableMap<String, Int> = mutableMapOf()

        private val ignoreCase: Boolean = 'i' in flags
        private val dotAll: Boolean = 's' in flags

        private fun peek(): Char = if (pos < pattern.length) pattern[pos] else '\u0000'

        private fun peekAt(distance: Int): Char = if (pos + distance < pattern.length) pattern[pos + distance] else '\u0000'

        private fun fail(message: String): Nothing = throw PatternFailure(message, pos)

        fun parse(): Node {
            val node = parseAlternate()
            if (pos < pattern.length) {
                fail("Unexpected '${pattern[pos]}' in pattern")
            }
            return node
        }

        private fun parseAlternate(): Node {
            val branches = mutableListOf(parseSequence())
            while (peek() == '|') {
                pos++
                branches += parseSequence()
            }
            return if (branches.size == 1) branches[0] else Node.Alternate(branches)
        }

        private fun parseSequence(): Node {
            val nodes = mutableListOf<Node>()
            while (pos < pattern.length && peek() != '|' && peek() != ')') {
                nodes += parseQuantified()
            }
            return when (nodes.size) {
                0 -> Node.Empty
                1 -> nodes[0]
                else -> Node.Sequence(nodes)
            }
        }

        private fun parseQuantified(): Node {
            var atom = parseAtom()
            while (true) {
                val (min, max) =
                    when (peek()) {
                        '*' -> {
                            pos++
                            0 to -1
                        }
                        '+' -> {
                            pos++
                            1 to -1
                        }
                        '?' -> {
                            pos++
                            0 to 1
                        }
                        '{' -> parseBraceQuantifier() ?: return atom
                        else -> return atom
                    }
                if (atom is Node.AssertNode) fail("Quantifier cannot follow an anchor")
                val greedy =
                    if (peek() == '?') {
                        pos++
                        false
                    } else {
                        true
                    }
                atom = Node.Repeat(atom, min, max, greedy)
            }
        }

        private fun parseBraceQuantifier(): Pair<Int, Int>? {
            // Only a quantifier when it looks like {n}, {n,} or {n,m}; else literal.
            var i = pos + 1
            val minStart = i
            while (i < pattern.length && pattern[i].isDigit()) i++
            if (i == minStart) return null
            val min = pattern.substring(minStart, i).toIntOrNull() ?: return null
            var max = min
            if (i < pattern.length && pattern[i] == ',') {
                i++
                val maxStart = i
                while (i < pattern.length && pattern[i].isDigit()) i++
                max =
                    if (i == maxStart) {
                        -1
                    } else {
                        pattern.substring(maxStart, i).toIntOrNull() ?: return null
                    }
            }
            if (i >= pattern.length || pattern[i] != '}') return null
            if (max in 0 until min) fail("Quantifier {$min,$max} has max < min")
            if (min > 1000 || max > 1000) fail("Quantifier bound too large (max 1000)")
            pos = i + 1
            return min to max
        }

        private fun charPredicate(ch: Char): (Char) -> Boolean =
            if (ignoreCase) {
                { candidate -> candidate.equals(ch, ignoreCase = true) }
            } else {
                { candidate -> candidate == ch }
            }

        private fun parseAtom(): Node =
            when (val ch = peek()) {
                '(' -> parseGroup()
                '[' -> parseClass()
                '.' -> {
                    pos++
                    Node.CharNode({ c -> dotAll || c != '\n' }, ".")
                }
                '^' -> {
                    pos++
                    Node.AssertNode(AssertKind.START_LINE)
                }
                '$' -> {
                    pos++
                    Node.AssertNode(AssertKind.END_LINE)
                }
                '\\' -> parseEscape()
                '*', '+', '?' -> fail("Quantifier '$ch' has nothing to repeat")
                else -> {
                    pos++
                    Node.CharNode(charPredicate(ch), ch.toString())
                }
            }

        private fun parseGroup(): Node {
            pos++ // (
            var capturing = true
            var name: String? = null
            if (peek() == '?') {
                when {
                    peekAt(1) == ':' -> {
                        pos += 2
                        capturing = false
                    }
                    peekAt(1) == '<' -> {
                        val close = pattern.indexOf('>', pos + 2)
                        if (close < 0) fail("Unclosed group name")
                        name = pattern.substring(pos + 2, close)
                        if (name.isEmpty() || !name.all { it.isLetterOrDigit() || it == '_' }) {
                            fail("Invalid group name '$name'")
                        }
                        pos = close + 1
                    }
                    else -> fail("Unsupported group syntax '(?${peekAt(1)}' (lookaround is not supported)")
                }
            }
            val index =
                if (capturing) {
                    groupCount++
                    if (name != null) {
                        if (name in groupNames) fail("Duplicate group name '$name'")
                        groupNames[name] = groupCount
                    }
                    groupCount
                } else {
                    null
                }
            val inner = parseAlternate()
            if (peek() != ')') fail("Unclosed group, expected ')'")
            pos++
            return Node.Group(index, inner)
        }

        private fun classPredicate(kind: Char): ((Char) -> Boolean)? =
            when (kind) {
                'd' -> ({ c: Char -> c.isDigit() })
                'D' -> ({ c: Char -> !c.isDigit() })
                'w' -> ({ c: Char -> isWordChar(c) })
                'W' -> ({ c: Char -> !isWordChar(c) })
                's' -> ({ c: Char -> c.isWhitespace() })
                'S' -> ({ c: Char -> !c.isWhitespace() })
                else -> null
            }

        private fun parseEscape(): Node {
            pos++ // backslash
            if (pos >= pattern.length) fail("Trailing backslash in pattern")
            val ch = pattern[pos++]
            classPredicate(ch)?.let { return Node.CharNode(it, "\\$ch") }
            return when (ch) {
                'b' -> Node.AssertNode(AssertKind.WORD_BOUNDARY)
                'B' -> Node.AssertNode(AssertKind.NOT_WORD_BOUNDARY)
                'A' -> Node.AssertNode(AssertKind.START_TEXT)
                'z' -> Node.AssertNode(AssertKind.END_TEXT)
                'n' -> Node.CharNode(charPredicate('\n'), "\\n")
                'r' -> Node.CharNode(charPredicate('\r'), "\\r")
                't' -> Node.CharNode(charPredicate('\t'), "\\t")
                'f' -> Node.CharNode(charPredicate('\u000C'), "\\f")
                'v' -> Node.CharNode(charPredicate('\u000B'), "\\v")
                '0' -> Node.CharNode(charPredicate('\u0000'), "\\0")
                'x' -> {
                    if (pos + 2 > pattern.length) fail("Truncated \\x escape")
                    val hex = pattern.substring(pos, pos + 2)
                    val code = hex.toIntOrNull(16) ?: fail("Invalid \\x escape '$hex'")
                    pos += 2
                    Node.CharNode(charPredicate(code.toChar()), "\\x$hex")
                }
                'u' -> {
                    if (pos + 4 > pattern.length) fail("Truncated \\u escape")
                    val hex = pattern.substring(pos, pos + 4)
                    val code = hex.toIntOrNull(16) ?: fail("Invalid \\u escape '$hex'")
                    pos += 4
                    Node.CharNode(charPredicate(code.toChar()), "\\u$hex")
                }
                else -> {
                    if (ch.isLetterOrDigit()) fail("Unknown escape '\\$ch'")
                    Node.CharNode(charPredicate(ch), "\\$ch")
                }
            }
        }

        private fun parseClass(): Node {
            pos++ // [
            var negated = false
            if (peek() == '^') {
                negated = true
                pos++
            }
            val predicates = mutableListOf<(Char) -> Boolean>()
            var first = true
            while (true) {
                if (pos >= pattern.length) fail("Unclosed character class")
                if (peek() == ']' && !first) {
                    pos++
                    break
                }
                first = false
                // One class item: escape-class, escaped char, or plain char,
                // possibly the low end of a range.
                var low: Char? = null
                if (peek() == '\\') {
                    pos++
                    if (pos >= pattern.length) fail("Trailing backslash in character class")
                    val esc = pattern[pos++]
                    val classPred = classPredicate(esc)
                    if (classPred != null) {
                        predicates += classPred
                        continue
                    }
                    low =
                        when (esc) {
                            'n' -> '\n'
                            'r' -> '\r'
                            't' -> '\t'
                            'f' -> '\u000C'
                            'v' -> '\u000B'
                            '0' -> '\u0000'
                            else -> {
                                if (esc.isLetterOrDigit()) fail("Unknown escape '\\$esc' in class")
                                esc
                            }
                        }
                } else {
                    low = pattern[pos++]
                }
                if (peek() == '-' && peekAt(1) != ']' && peekAt(1) != '\u0000') {
                    pos++ // -
                    var high: Char
                    if (peek() == '\\') {
                        pos++
                        if (pos >= pattern.length) fail("Trailing backslash in character class")
                        high = pattern[pos++]
                        high =
                            when (high) {
                                'n' -> '\n'
                                'r' -> '\r'
                                't' -> '\t'
                                else -> high
                            }
                    } else {
                        high = pattern[pos++]
                    }
                    if (high < low) fail("Invalid range '$low-$high' in character class")
                    val lo = low
                    val hi = high
                    predicates += { c: Char ->
                        c in lo..hi ||
                            (
                                ignoreCase &&
                                    (
                                        c.lowercaseChar() in lo..hi ||
                                            c.uppercaseChar() in lo..hi
                                    )
                            )
                    }
                } else {
                    val single = low
                    predicates += charPredicate(single)
                }
            }
            val combined: (Char) -> Boolean = { c -> predicates.any { it(c) } }
            return Node.CharNode(if (negated) ({ c: Char -> !combined(c) }) else combined, "[...]")
        }
    }
}
