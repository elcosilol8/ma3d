package dev.ma3d.rotlang.stdlib

/**
 * A regular-expression engine for Rotlang scripts, written from scratch:
 * parser -> AST -> Thompson NFA -> Pike VM simulation.
 *
 * Why not backtracking: the Pike VM runs in O(pattern x text) with no
 * catastrophic cases, so scripts can run user patterns safely, and it still
 * reports capture groups with leftmost-first (Perl-like) semantics because
 * thread priority follows alternation/quantifier greediness.
 *
 * Supported: literals, `.`, classes `[a-z]`, `[^...]`, escapes
 * `\d \D \w \W \s \S` and escaped punctuation, anchors `^ $`, word boundary
 * `\b \B`, alternation `|`, groups `(...)`, non-capturing `(?:...)`,
 * quantifiers `* + ? {n} {n,} {n,m}` each optionally lazy (`*?`), and
 * flags `i` (case-insensitive), `m` (multiline anchors), `s` (dot matches
 * newline). Backreferences and lookaround are intentionally absent: they
 * would break the linear-time guarantee.
 */

public class RegexSyntaxException(
    message: String,
    public val position: Int,
) : IllegalArgumentException("$message at position $position")

public data class RegexMatch(
    public val value: String,
    public val start: Int,
    public val end: Int,
    public val groups: List<String?>,
    public val groupRanges: List<IntRange?>,
) {
    public fun group(index: Int): String? = groups.getOrNull(index)

    public fun namedGroup(
        name: String,
        names: Map<String, Int>,
    ): String? = names[name]?.let { groups.getOrNull(it) }
}

private sealed interface RegexNode

private data class LiteralNode(
    val char: Char,
) : RegexNode

private data object AnyCharNode : RegexNode

private data class ClassNode(
    val ranges: List<Pair<Char, Char>>,
    val negated: Boolean,
    val builtinClasses: List<BuiltinClass>,
) : RegexNode

private enum class BuiltinClass { DIGIT, NOT_DIGIT, WORD, NOT_WORD, SPACE, NOT_SPACE }

private data class BuiltinNode(
    val kind: BuiltinClass,
) : RegexNode

private data object StartAnchorNode : RegexNode

private data object EndAnchorNode : RegexNode

private data class WordBoundaryNode(
    val negated: Boolean,
) : RegexNode

private data class ConcatNode(
    val parts: List<RegexNode>,
) : RegexNode

private data class AlternateNode(
    val branches: List<RegexNode>,
) : RegexNode

private data class RepeatNode(
    val child: RegexNode,
    val min: Int,
    val max: Int,
    val greedy: Boolean,
) : RegexNode

private data class GroupNode(
    val index: Int,
    val child: RegexNode,
) : RegexNode

private data object EmptyNode : RegexNode

private class RegexParser(
    private val pattern: String,
) {
    private var position: Int = 0
    public var groupCount: Int = 0
        private set
    public val groupNames: MutableMap<String, Int> = mutableMapOf()

    private fun peek(): Char? = pattern.getOrNull(position)

    private fun next(): Char? = pattern.getOrNull(position++)

    private fun error(message: String): Nothing = throw RegexSyntaxException(message, position)

    public fun parse(): RegexNode {
        val node = parseAlternation()
        if (position < pattern.length) {
            error("unexpected '${pattern[position]}'")
        }
        return node
    }

    private fun parseAlternation(): RegexNode {
        val branches = mutableListOf(parseConcat())
        while (peek() == '|') {
            position++
            branches += parseConcat()
        }
        return if (branches.size == 1) branches[0] else AlternateNode(branches)
    }

    private fun parseConcat(): RegexNode {
        val parts = mutableListOf<RegexNode>()
        while (true) {
            val char = peek() ?: break
            if (char == '|' || char == ')') break
            parts += parseQuantified()
        }
        return when (parts.size) {
            0 -> EmptyNode
            1 -> parts[0]
            else -> ConcatNode(parts)
        }
    }

    private fun parseQuantified(): RegexNode {
        var atom = parseAtom()
        while (true) {
            val char = peek() ?: return atom
            val (min, max) =
                when (char) {
                    '*' -> {
                        position++
                        0 to -1
                    }
                    '+' -> {
                        position++
                        1 to -1
                    }
                    '?' -> {
                        position++
                        0 to 1
                    }
                    '{' -> parseBraceQuantifier() ?: return atom
                    else -> return atom
                }
            if (atom is StartAnchorNode || atom is EndAnchorNode || atom is WordBoundaryNode) {
                error("quantifier cannot follow an anchor")
            }
            var greedy = true
            if (peek() == '?') {
                position++
                greedy = false
            }
            atom = RepeatNode(atom, min, max, greedy)
        }
    }

    /** Parses {n}, {n,}, {n,m}; returns null when '{' is a literal. */
    private fun parseBraceQuantifier(): Pair<Int, Int>? {
        val saved = position
        position++ // consume '{'
        val minText = readDigits()
        if (minText.isEmpty()) {
            position = saved
            return null
        }
        val min = minText.toIntOrNull() ?: error("repeat count too large")
        var max = min
        if (peek() == ',') {
            position++
            val maxText = readDigits()
            max = if (maxText.isEmpty()) -1 else maxText.toIntOrNull() ?: error("repeat count too large")
        }
        if (peek() != '}') {
            position = saved
            return null
        }
        position++
        if (max >= 0 && max < min) error("repeat range {$min,$max} is inverted")
        if (min > MAX_REPEAT || max > MAX_REPEAT) error("repeat count exceeds $MAX_REPEAT")
        return min to max
    }

    private fun readDigits(): String {
        val start = position
        while (peek()?.isDigit() == true) position++
        return pattern.substring(start, position)
    }

    private fun parseAtom(): RegexNode {
        val char = next() ?: error("unexpected end of pattern")
        return when (char) {
            '(' -> parseGroup()
            '[' -> parseClass()
            '.' -> AnyCharNode
            '^' -> StartAnchorNode
            '$' -> EndAnchorNode
            '\\' -> parseEscape(inClass = false)
            '*', '+', '?' -> error("quantifier '$char' has nothing to repeat")
            else -> LiteralNode(char)
        }
    }

    private fun parseGroup(): RegexNode {
        var captureIndex = -1
        if (peek() == '?') {
            position++
            when (next()) {
                ':' -> Unit
                '<' -> {
                    val name = readGroupName()
                    captureIndex = ++groupCount
                    if (name in groupNames) error("duplicate group name '$name'")
                    groupNames[name] = captureIndex
                }
                else -> error("unsupported group construct '(?'")
            }
        } else {
            captureIndex = ++groupCount
        }
        val child = parseAlternation()
        if (next() != ')') error("unclosed group")
        return if (captureIndex < 0) child else GroupNode(captureIndex, child)
    }

    private fun readGroupName(): String {
        val start = position
        while (peek() != null && peek() != '>') position++
        if (peek() != '>') error("unclosed group name")
        val name = pattern.substring(start, position)
        position++
        if (name.isEmpty() || !name.all { it.isLetterOrDigit() || it == '_' }) {
            error("invalid group name '$name'")
        }
        return name
    }

    private fun parseClass(): RegexNode {
        var negated = false
        if (peek() == '^') {
            negated = true
            position++
        }
        val ranges = mutableListOf<Pair<Char, Char>>()
        val builtins = mutableListOf<BuiltinClass>()
        var first = true
        while (true) {
            val char = peek() ?: error("unclosed character class")
            if (char == ']' && !first) {
                position++
                break
            }
            first = false
            val low: Char =
                if (char == '\\') {
                    position++
                    when (val escaped = parseEscape(inClass = true)) {
                        is BuiltinNode -> {
                            builtins += escaped.kind
                            continue
                        }
                        is LiteralNode -> escaped.char
                        else -> error("unsupported escape in class")
                    }
                } else {
                    position++
                    char
                }
            if (peek() == '-' &&
                pattern.getOrNull(position + 1) != null &&
                pattern[position + 1] != ']'
            ) {
                position++ // '-'
                val highChar = next() ?: error("unclosed character class")
                val high =
                    if (highChar == '\\') {
                        when (val escaped = parseEscape(inClass = true)) {
                            is LiteralNode -> escaped.char
                            else -> error("class range endpoint cannot be a builtin class")
                        }
                    } else {
                        highChar
                    }
                if (high < low) error("class range '$low-$high' is inverted")
                ranges += low to high
            } else {
                ranges += low to low
            }
        }
        if (ranges.isEmpty() && builtins.isEmpty()) error("empty character class")
        return ClassNode(ranges, negated, builtins)
    }

    private fun parseEscape(inClass: Boolean): RegexNode {
        val char = next() ?: error("trailing backslash")
        return when (char) {
            'd' -> BuiltinNode(BuiltinClass.DIGIT)
            'D' -> BuiltinNode(BuiltinClass.NOT_DIGIT)
            'w' -> BuiltinNode(BuiltinClass.WORD)
            'W' -> BuiltinNode(BuiltinClass.NOT_WORD)
            's' -> BuiltinNode(BuiltinClass.SPACE)
            'S' -> BuiltinNode(BuiltinClass.NOT_SPACE)
            'b' -> if (inClass) LiteralNode('\b') else WordBoundaryNode(negated = false)
            'B' -> if (inClass) error("\\B not allowed in class") else WordBoundaryNode(negated = true)
            'n' -> LiteralNode('\n')
            'r' -> LiteralNode('\r')
            't' -> LiteralNode('\t')
            'f' -> LiteralNode('\u000C')
            'v' -> LiteralNode('\u000B')
            '0' -> LiteralNode('\u0000')
            'x' -> LiteralNode(readHex(2))
            'u' -> LiteralNode(readHex(4))
            in '1'..'9' -> error("backreferences are not supported")
            else -> {
                if (char.isLetterOrDigit()) error("unknown escape '\\$char'")
                LiteralNode(char)
            }
        }
    }

    private fun readHex(digits: Int): Char {
        if (position + digits > pattern.length) error("truncated hex escape")
        val text = pattern.substring(position, position + digits)
        val value = text.toIntOrNull(16) ?: error("invalid hex escape '$text'")
        position += digits
        return value.toChar()
    }

    private companion object {
        const val MAX_REPEAT: Int = 1000
    }
}

private sealed interface Instruction

private data class CharInstruction(
    val predicate: (Char) -> Boolean,
    val description: String,
) : Instruction

private data class SplitInstruction(
    var first: Int,
    var second: Int,
) : Instruction

private data class JumpInstruction(
    var target: Int,
) : Instruction

private data class SaveInstruction(
    val slot: Int,
) : Instruction

private data object AssertStartInstruction : Instruction

private data object AssertEndInstruction : Instruction

private data class AssertWordBoundaryInstruction(
    val negated: Boolean,
) : Instruction

private data object MatchInstruction : Instruction

private class NfaCompiler(
    private val ignoreCase: Boolean,
    private val dotAll: Boolean,
) {
    public val program: MutableList<Instruction> = mutableListOf()

    private fun emit(instruction: Instruction): Int {
        program += instruction
        return program.lastIndex
    }

    public fun compile(node: RegexNode) {
        emit(SaveInstruction(0))
        compileNode(node)
        emit(SaveInstruction(1))
        emit(MatchInstruction)
    }

    private fun compileNode(node: RegexNode) {
        when (node) {
            is EmptyNode -> Unit
            is LiteralNode -> {
                val expected = node.char
                emit(
                    CharInstruction(
                        predicate = { char ->
                            if (ignoreCase) {
                                char.lowercaseChar() == expected.lowercaseChar()
                            } else {
                                char == expected
                            }
                        },
                        description = expected.toString(),
                    ),
                )
            }
            is AnyCharNode ->
                emit(
                    CharInstruction(
                        predicate = { char -> dotAll || char != '\n' },
                        description = ".",
                    ),
                )
            is BuiltinNode ->
                emit(CharInstruction(predicate = { builtinMatches(node.kind, it) }, description = node.kind.name))
            is ClassNode ->
                emit(
                    CharInstruction(
                        predicate = { char -> classMatches(node, char) },
                        description = "[...]",
                    ),
                )
            is StartAnchorNode -> emit(AssertStartInstruction)
            is EndAnchorNode -> emit(AssertEndInstruction)
            is WordBoundaryNode -> emit(AssertWordBoundaryInstruction(node.negated))
            is ConcatNode -> node.parts.forEach(::compileNode)
            is GroupNode -> {
                emit(SaveInstruction(node.index * 2))
                compileNode(node.child)
                emit(SaveInstruction(node.index * 2 + 1))
            }
            is AlternateNode -> compileAlternate(node.branches)
            is RepeatNode -> compileRepeat(node)
        }
    }

    private fun compileAlternate(branches: List<RegexNode>) {
        val jumpFixups = mutableListOf<JumpInstruction>()
        for ((index, branch) in branches.withIndex()) {
            if (index == branches.lastIndex) {
                compileNode(branch)
            } else {
                val split = SplitInstruction(first = program.size + 1, second = -1)
                emit(split)
                compileNode(branch)
                val jump = JumpInstruction(target = -1)
                emit(jump)
                jumpFixups += jump
                split.second = program.size
            }
        }
        val end = program.size
        for (jump in jumpFixups) jump.target = end
    }

    private fun compileRepeat(node: RepeatNode) {
        // Mandatory copies.
        repeat(node.min) { compileNode(node.child) }
        when {
            node.max < 0 -> {
                if (node.min == 0) {
                    // star: L: split(body, end); body; jmp L; end:
                    val split = SplitInstruction(first = -1, second = -1)
                    val splitIndex = emit(split)
                    val bodyStart = program.size
                    compileNode(node.child)
                    emit(JumpInstruction(splitIndex))
                    val end = program.size
                    if (node.greedy) {
                        split.first = bodyStart
                        split.second = end
                    } else {
                        split.first = end
                        split.second = bodyStart
                    }
                } else {
                    // plus-like tail after mandatory copies: split back or exit.
                    val split = SplitInstruction(first = -1, second = -1)
                    val splitIndex = emit(split)
                    val bodyStart = program.size
                    compileNode(node.child)
                    emit(JumpInstruction(splitIndex))
                    val end = program.size
                    if (node.greedy) {
                        split.first = bodyStart
                        split.second = end
                    } else {
                        split.first = end
                        split.second = bodyStart
                    }
                }
            }
            node.max > node.min -> {
                // Optional copies, each guarded by a split; nested so that
                // skipping copy k also skips later copies.
                val splits = mutableListOf<Pair<SplitInstruction, Int>>()
                repeat(node.max - node.min) {
                    val split = SplitInstruction(first = -1, second = -1)
                    val splitIndex = emit(split)
                    splits += split to splitIndex
                    if (node.greedy) split.first = program.size
                    compileNode(node.child)
                }
                val end = program.size
                for ((split, splitIndex) in splits) {
                    if (node.greedy) {
                        split.second = end
                    } else {
                        split.first = end
                        split.second = splitIndex + 1
                    }
                }
            }
        }
    }

    private fun classMatches(
        node: ClassNode,
        char: Char,
    ): Boolean {
        fun inRanges(candidate: Char): Boolean = node.ranges.any { (low, high) -> candidate in low..high }
        var matched = inRanges(char)
        if (!matched && ignoreCase) {
            matched = inRanges(char.lowercaseChar()) || inRanges(char.uppercaseChar())
        }
        if (!matched) {
            matched = node.builtinClasses.any { builtinMatches(it, char) }
        }
        return if (node.negated) !matched else matched
    }

    private fun builtinMatches(
        kind: BuiltinClass,
        char: Char,
    ): Boolean =
        when (kind) {
            BuiltinClass.DIGIT -> char.isDigit()
            BuiltinClass.NOT_DIGIT -> !char.isDigit()
            BuiltinClass.WORD -> char.isLetterOrDigit() || char == '_'
            BuiltinClass.NOT_WORD -> !(char.isLetterOrDigit() || char == '_')
            BuiltinClass.SPACE -> char.isWhitespace()
            BuiltinClass.NOT_SPACE -> !char.isWhitespace()
        }
}

private class Thread(
    val pc: Int,
    val captures: IntArray,
)

/**
 * A compiled pattern. Thread-safe for concurrent matching: all state is
 * per-call. Compile once, match many.
 */
public class RotRegex private constructor(
    public val pattern: String,
    public val flags: String,
    private val program: List<Instruction>,
    public val groupCount: Int,
    public val groupNames: Map<String, Int>,
    private val multiline: Boolean,
) {
    public val instructionCount: Int get() = program.size

    private fun isWordChar(char: Char?): Boolean = char != null && (char.isLetterOrDigit() || char == '_')

    /**
     * Adds a thread and its epsilon closure (splits/jumps/saves/asserts)
     * to [list] in priority order, deduplicating program counters.
     */
    private fun addThread(
        list: MutableList<Thread>,
        seen: MutableSet<Int>,
        pc: Int,
        captures: IntArray,
        text: String,
        position: Int,
    ) {
        if (!seen.add(pc)) return
        when (val instruction = program[pc]) {
            is JumpInstruction -> addThread(list, seen, instruction.target, captures, text, position)
            is SplitInstruction -> {
                addThread(list, seen, instruction.first, captures.copyOf(), text, position)
                addThread(list, seen, instruction.second, captures, text, position)
            }
            is SaveInstruction -> {
                val updated = captures.copyOf()
                updated[instruction.slot] = position
                addThread(list, seen, pc + 1, updated, text, position)
            }
            is AssertStartInstruction -> {
                val ok = position == 0 || (multiline && text[position - 1] == '\n')
                if (ok) addThread(list, seen, pc + 1, captures, text, position)
            }
            is AssertEndInstruction -> {
                val ok =
                    position == text.length ||
                        (multiline && position < text.length && text[position] == '\n') ||
                        (position == text.length - 1 && text[position] == '\n' && !multiline)
                if (ok) addThread(list, seen, pc + 1, captures, text, position)
            }
            is AssertWordBoundaryInstruction -> {
                val before = isWordChar(text.getOrNull(position - 1))
                val after = isWordChar(text.getOrNull(position))
                val boundary = before != after
                if (boundary != instruction.negated) {
                    addThread(list, seen, pc + 1, captures, text, position)
                }
            }
            else -> list += Thread(pc, captures)
        }
    }

    /**
     * Leftmost-first search starting at or after [startIndex]. Returns the
     * match with capture groups, or null.
     */
    public fun find(
        text: String,
        startIndex: Int = 0,
    ): RegexMatch? {
        require(startIndex in 0..text.length) { "startIndex out of range: $startIndex" }
        val slots = (groupCount + 1) * 2
        var current = mutableListOf<Thread>()
        var matchedCaptures: IntArray? = null
        var position = startIndex
        while (position <= text.length) {
            if (matchedCaptures == null) {
                // Inject a new start thread at lowest priority.
                val seen = current.map { it.pc }.toMutableSet()
                addThread(current, seen, 0, IntArray(slots) { -1 }, text, position)
            }
            if (current.isEmpty()) {
                if (matchedCaptures != null) break
                position++
                continue
            }
            val next = mutableListOf<Thread>()
            val nextSeen = mutableSetOf<Int>()
            var cutLowerPriority = false
            for (thread in current) {
                if (cutLowerPriority) break
                when (val instruction = program[thread.pc]) {
                    is CharInstruction -> {
                        if (position < text.length && instruction.predicate(text[position])) {
                            addThread(next, nextSeen, thread.pc + 1, thread.captures, text, position + 1)
                        }
                    }
                    is MatchInstruction -> {
                        matchedCaptures = thread.captures
                        // Lower-priority threads cannot beat this match;
                        // higher-priority ones already added to `next` may
                        // still extend it (greedy semantics).
                        cutLowerPriority = true
                    }
                    else -> error("epsilon instruction leaked into thread list")
                }
            }
            current = next
            position++
            if (current.isEmpty() && matchedCaptures != null) break
        }
        val captures = matchedCaptures ?: return null
        return buildMatch(text, captures)
    }

    private fun buildMatch(
        text: String,
        captures: IntArray,
    ): RegexMatch {
        val start = captures[0]
        val end = captures[1]
        val groups = mutableListOf<String?>()
        val ranges = mutableListOf<IntRange?>()
        for (group in 0..groupCount) {
            val groupStart = captures[group * 2]
            val groupEnd = captures[group * 2 + 1]
            if (groupStart >= 0 && groupEnd >= groupStart) {
                groups += text.substring(groupStart, groupEnd)
                ranges += groupStart until groupEnd
            } else {
                groups += null
                ranges += null
            }
        }
        return RegexMatch(
            value = text.substring(start, end),
            start = start,
            end = end,
            groups = groups,
            groupRanges = ranges,
        )
    }

    public fun matches(text: String): Boolean {
        val match = find(text) ?: return false
        return match.start == 0 && match.end == text.length
    }

    public fun containsMatch(text: String): Boolean = find(text) != null

    /** All non-overlapping matches, left to right. */
    public fun findAll(text: String): List<RegexMatch> {
        val results = mutableListOf<RegexMatch>()
        var index = 0
        while (index <= text.length) {
            val match = find(text, index) ?: break
            results += match
            index = if (match.end > match.start) match.end else match.end + 1
        }
        return results
    }

    /** Replaces every match; [replacement] may use $1..$9 and $& / $$. */
    public fun replaceAll(
        text: String,
        replacement: String,
    ): String {
        val builder = StringBuilder()
        var lastEnd = 0
        for (match in findAll(text)) {
            builder.append(text, lastEnd, match.start)
            builder.append(expandReplacement(replacement, match))
            lastEnd = match.end
        }
        builder.append(text, lastEnd, text.length)
        return builder.toString()
    }

    public fun replaceAll(
        text: String,
        transform: (RegexMatch) -> String,
    ): String {
        val builder = StringBuilder()
        var lastEnd = 0
        for (match in findAll(text)) {
            builder.append(text, lastEnd, match.start)
            builder.append(transform(match))
            lastEnd = match.end
        }
        builder.append(text, lastEnd, text.length)
        return builder.toString()
    }

    private fun expandReplacement(
        replacement: String,
        match: RegexMatch,
    ): String {
        val builder = StringBuilder()
        var index = 0
        while (index < replacement.length) {
            val char = replacement[index]
            if (char == '$' && index + 1 < replacement.length) {
                val next = replacement[index + 1]
                when {
                    next == '$' -> {
                        builder.append('$')
                        index += 2
                    }
                    next == '&' -> {
                        builder.append(match.value)
                        index += 2
                    }
                    next.isDigit() -> {
                        builder.append(match.groups.getOrNull(next.digitToInt()) ?: "")
                        index += 2
                    }
                    else -> {
                        builder.append(char)
                        index++
                    }
                }
            } else {
                builder.append(char)
                index++
            }
        }
        return builder.toString()
    }

    /** Splits around matches, keeping empty edge pieces like most engines. */
    public fun split(
        text: String,
        limit: Int = 0,
    ): List<String> {
        require(limit >= 0) { "limit must be >= 0" }
        val pieces = mutableListOf<String>()
        var lastEnd = 0
        for (match in findAll(text)) {
            if (limit > 0 && pieces.size >= limit - 1) break
            pieces += text.substring(lastEnd, match.start)
            lastEnd = match.end
        }
        pieces += text.substring(lastEnd)
        return pieces
    }

    public companion object {
        /**
         * Compiles [pattern]. Flags: `i` ignore case, `m` multiline
         * anchors, `s` dot matches newline. Inline `(?i)` is not supported;
         * pass flags here.
         */
        public fun compile(
            pattern: String,
            flags: String = "",
        ): RotRegex {
            for (flag in flags) {
                require(flag in "ims") { "unknown regex flag '$flag' (supported: i, m, s)" }
            }
            val parser = RegexParser(pattern)
            val ast = parser.parse()
            val compiler = NfaCompiler(ignoreCase = 'i' in flags, dotAll = 's' in flags)
            compiler.compile(ast)
            return RotRegex(
                pattern = pattern,
                flags = flags,
                program = compiler.program.toList(),
                groupCount = parser.groupCount,
                groupNames = parser.groupNames.toMap(),
                multiline = 'm' in flags,
            )
        }

        /** Escapes a literal string so it matches itself as a pattern. */
        public fun escape(literal: String): String {
            val builder = StringBuilder()
            for (char in literal) {
                if (char in "\\.+*?()|[]{}^$") builder.append('\\')
                builder.append(char)
            }
            return builder.toString()
        }
    }
}
