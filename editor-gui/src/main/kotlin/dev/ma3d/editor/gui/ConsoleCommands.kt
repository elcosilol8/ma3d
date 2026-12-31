package dev.ma3d.editor.gui

/*
 * Console command language: tokenizer, registry, history and completion.
 *
 * Wave 3's console split on whitespace and hard-coded a `when`. This layer
 * gives the editor console a real command language:
 * - quoting/escapes (`select "Player Rig"`, `echo a\ b`),
 * - a registry with usage/help per command, so `help <cmd>` and completion
 *   stay in sync with what actually runs,
 * - history with up/down navigation and de-duplication,
 * - prefix completion for command names and argument providers
 *   (node names, panel names, preference keys…).
 *
 * Execution itself lives in EditorGuiState (it owns the session); this
 * file is the pure language layer and is unit-tested as such.
 */

/** One parsed command line: verb plus arguments. */
public data class ParsedCommand(
    public val verb: String,
    public val arguments: List<String>,
    public val raw: String,
) {
    /** First argument or empty string. */
    public val firstArgument: String
        get() = arguments.firstOrNull().orEmpty()

    /** Arguments from [index] joined with spaces (free-text tail). */
    public fun tail(fromIndex: Int = 0): String = arguments.drop(fromIndex).joinToString(" ")
}

/** Tokenizer/parser for console command lines. */
public object CommandLineParser {
    /**
     * Parses [raw] into verb + arguments. Double quotes group, backslash
     * escapes the next character inside and outside quotes. Returns null
     * for blank/comment lines (`#…`). Throws [IllegalArgumentException]
     * on an unterminated quote so the console can report it precisely.
     */
    public fun parse(raw: String): ParsedCommand? {
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) return null
        val tokens = tokenize(line)
        if (tokens.isEmpty()) return null
        return ParsedCommand(
            verb = tokens.first().lowercase(),
            arguments = tokens.drop(1),
            raw = raw,
        )
    }

    /** Splits [line] into tokens honouring quotes and escapes. */
    public fun tokenize(line: String): List<String> {
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var inQuotes = false
        var hasToken = false
        var index = 0
        while (index < line.length) {
            val char = line[index]
            when {
                char == '\\' && index + 1 < line.length -> {
                    current.append(line[index + 1])
                    hasToken = true
                    index += 2
                }
                char == '"' -> {
                    inQuotes = !inQuotes
                    hasToken = true
                    index++
                }
                char.isWhitespace() && !inQuotes -> {
                    if (hasToken) {
                        tokens += current.toString()
                        current.clear()
                        hasToken = false
                    }
                    index++
                }
                else -> {
                    current.append(char)
                    hasToken = true
                    index++
                }
            }
        }
        if (inQuotes) {
            throw IllegalArgumentException("unterminated quote in command: $line")
        }
        if (hasToken) tokens += current.toString()
        return tokens
    }

    /** Quotes [value] when it needs it (spaces/quotes), for echoing commands. */
    public fun quote(value: String): String =
        if (value.isEmpty() || value.any { it.isWhitespace() || it == '"' }) {
            "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        } else {
            value
        }
}

/** Metadata for one console command. */
public data class ConsoleCommandSpec(
    public val name: String,
    public val usage: String,
    public val description: String,
    public val aliases: List<String> = emptyList(),
) {
    init {
        require(name.isNotBlank() && name == name.lowercase()) {
            "command name must be lowercase: $name"
        }
    }

    /** `select <name> — Select a node by name` */
    public fun helpLine(): String = "$usage — $description"
}

/**
 * Registry of console commands with alias resolution and help text.
 * EditorGuiState registers its builtins here; plugins (later waves) can
 * add their own without touching the dispatch code.
 */
public class ConsoleCommandRegistry {
    private val specs: MutableMap<String, ConsoleCommandSpec> = linkedMapOf()
    private val aliasToName: MutableMap<String, String> = mutableMapOf()

    /** Registers [spec]; duplicate names/aliases are rejected. */
    public fun register(spec: ConsoleCommandSpec): ConsoleCommandSpec {
        require(spec.name !in specs) { "duplicate console command: ${spec.name}" }
        specs[spec.name] = spec
        for (alias in spec.aliases) {
            require(alias !in specs && alias !in aliasToName) {
                "duplicate console alias: $alias"
            }
            aliasToName[alias] = spec.name
        }
        return spec
    }

    /** Spec for [verb] (aliases resolved), or null when unknown. */
    public fun find(verb: String): ConsoleCommandSpec? {
        val key = verb.lowercase()
        return specs[key] ?: aliasToName[key]?.let { specs[it] }
    }

    /** Canonical name for [verb], or null when unknown. */
    public fun canonicalName(verb: String): String? = find(verb)?.name

    /** All specs sorted by name. */
    public fun all(): List<ConsoleCommandSpec> = specs.values.sortedBy { it.name }

    public val size: Int
        get() = specs.size

    /** Help lines for every command, sorted. */
    public fun helpLines(): List<String> = all().map { it.helpLine() }

    /** Help for one command, or a "did you mean" suggestion line. */
    public fun helpFor(verb: String): String {
        val spec = find(verb)
        if (spec != null) {
            val aliases =
                if (spec.aliases.isEmpty()) "" else " (aliases: ${spec.aliases.joinToString(", ")})"
            return spec.helpLine() + aliases
        }
        val suggestion = suggest(verb)
        return if (suggestion != null) {
            "Unknown command '$verb'. Did you mean '$suggestion'?"
        } else {
            "Unknown command '$verb' (try 'help')"
        }
    }

    /**
     * Closest command name to [verb] by edit distance (<= 2), for typo
     * suggestions. Null when nothing is close.
     */
    public fun suggest(verb: String): String? {
        val key = verb.lowercase()
        var best: String? = null
        var bestDistance = 3
        for (name in specs.keys + aliasToName.keys) {
            val distance = editDistance(key, name)
            if (distance < bestDistance) {
                bestDistance = distance
                best = name
            }
        }
        return best
    }

    /** Command names (and aliases) starting with [prefix], sorted. */
    public fun completeVerb(prefix: String): List<String> {
        val key = prefix.lowercase()
        return (specs.keys + aliasToName.keys)
            .filter { it.startsWith(key) }
            .sorted()
    }

    public companion object {
        /** Levenshtein edit distance, capped early for long strings. */
        public fun editDistance(
            a: String,
            b: String,
        ): Int {
            if (a == b) return 0
            if (a.isEmpty()) return b.length
            if (b.isEmpty()) return a.length
            var previous = IntArray(b.length + 1) { it }
            var current = IntArray(b.length + 1)
            for (i in 1..a.length) {
                current[0] = i
                for (j in 1..b.length) {
                    val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                    current[j] =
                        minOf(
                            previous[j] + 1,
                            current[j - 1] + 1,
                            previous[j - 1] + cost,
                        )
                }
                val swap = previous
                previous = current
                current = swap
            }
            return previous[b.length]
        }
    }
}

/**
 * Console input history: bounded, consecutive duplicates collapsed,
 * up/down navigation that preserves the in-progress draft.
 */
public class ConsoleHistory(
    public val capacity: Int = 200,
) {
    private val entries: MutableList<String> = mutableListOf()
    private var cursor: Int = -1
    private var draft: String = ""

    init {
        require(capacity >= 1) { "history capacity must be >= 1" }
    }

    public val size: Int
        get() = entries.size

    /** All entries, oldest first. */
    public fun entries(): List<String> = entries.toList()

    /** Records an executed line and resets navigation. */
    public fun record(line: String) {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return
        if (entries.lastOrNull() != trimmed) {
            entries.add(trimmed)
            while (entries.size > capacity) entries.removeAt(0)
        }
        cursor = -1
        draft = ""
    }

    /**
     * Moves to the previous (older) entry. [currentDraft] is the text in
     * the input box, restored when navigating back past the newest entry.
     * Returns the text to show, or null when there is no older entry.
     */
    public fun previous(currentDraft: String): String? {
        if (entries.isEmpty()) return null
        if (cursor == -1) {
            draft = currentDraft
            cursor = entries.lastIndex
        } else if (cursor > 0) {
            cursor--
        } else {
            return null
        }
        return entries[cursor]
    }

    /** Moves to the next (newer) entry, or back to the draft. */
    public fun next(): String? {
        if (cursor == -1) return null
        if (cursor < entries.lastIndex) {
            cursor++
            return entries[cursor]
        }
        cursor = -1
        return draft
    }

    /** True while navigating history (not on the draft). */
    public val isNavigating: Boolean
        get() = cursor >= 0

    /** Entries containing [query] (case-insensitive), newest first. */
    public fun search(query: String): List<String> {
        val needle = query.lowercase()
        if (needle.isEmpty()) return entries.reversed()
        return entries.filter { it.lowercase().contains(needle) }.reversed()
    }

    /** Drops all history. */
    public fun clear() {
        entries.clear()
        cursor = -1
        draft = ""
    }
}

/**
 * Tab-completion for the console input: completes the verb from the
 * registry and arguments from caller-provided candidates per command.
 */
public class ConsoleCompleter(
    private val registry: ConsoleCommandRegistry,
    private val argumentProvider: (verb: String) -> List<String> = { emptyList() },
) {
    /** Completion result: replacement text for the whole line + candidates. */
    public data class Completion(
        public val completedLine: String,
        public val candidates: List<String>,
    )

    /**
     * Completes [line] (cursor assumed at end). With one candidate the
     * line is completed (plus a trailing space after a verb); with many,
     * the longest common prefix is applied and candidates are returned
     * for display.
     */
    public fun complete(line: String): Completion {
        val endsWithSpace = line.isNotEmpty() && line.last().isWhitespace()
        val tokens =
            try {
                CommandLineParser.tokenize(line)
            } catch (e: IllegalArgumentException) {
                return Completion(line, emptyList())
            }
        if (tokens.isEmpty() || (tokens.size == 1 && !endsWithSpace)) {
            val prefix = tokens.firstOrNull().orEmpty()
            val candidates = registry.completeVerb(prefix)
            return applyCompletion(line, prefix, candidates, appendSpace = true)
        }
        val verb = registry.canonicalName(tokens.first()) ?: tokens.first().lowercase()
        val prefix = if (endsWithSpace) "" else tokens.last()
        val candidates =
            argumentProvider(verb)
                .filter { it.lowercase().startsWith(prefix.lowercase()) }
                .sorted()
        return applyCompletion(line, prefix, candidates, appendSpace = false)
    }

    private fun applyCompletion(
        line: String,
        prefix: String,
        candidates: List<String>,
        appendSpace: Boolean,
    ): Completion {
        if (candidates.isEmpty()) return Completion(line, emptyList())
        val replacement =
            if (candidates.size == 1) {
                candidates.single() + if (appendSpace) " " else ""
            } else {
                longestCommonPrefix(candidates)
            }
        if (replacement.length <= prefix.length && candidates.size > 1) {
            return Completion(line, candidates)
        }
        val completed = line.dropLast(prefix.length) + replacement
        return Completion(completed, candidates)
    }

    public companion object {
        /** Longest common prefix of [values] (case-sensitive). */
        public fun longestCommonPrefix(values: List<String>): String {
            if (values.isEmpty()) return ""
            var prefix = values.first()
            for (value in values.drop(1)) {
                var length = 0
                while (length < prefix.length &&
                    length < value.length &&
                    prefix[length] == value[length]
                ) {
                    length++
                }
                prefix = prefix.substring(0, length)
                if (prefix.isEmpty()) break
            }
            return prefix
        }
    }
}
