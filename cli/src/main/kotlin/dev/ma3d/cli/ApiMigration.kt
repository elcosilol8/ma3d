package dev.ma3d.cli

/**
 * Rotlang API migration for 0.x breaking releases (Emanuel's versioning
 * decision: break in 0.x, but ship the migration). A migration is a list of
 * token-aware rewrite rules — rename symbol, rename member, rename named
 * argument, replace a deprecated call shape, remove a redundant import —
 * applied to source text without touching strings or comments. Every change
 * is reported with its position so `ma3d migrate-api --dry-run` can show a
 * reviewable diff summary before writing.
 */
public sealed interface MigrationRule {
    public val description: String
    public val sinceVersion: String

    public data class RenameSymbol(
        public val oldName: String,
        public val newName: String,
        override val sinceVersion: String,
    ) : MigrationRule {
        override val description: String get() = "rename $oldName to $newName"
    }

    /** Renames `receiver.oldMember` to `receiver.newMember` for any receiver. */
    public data class RenameMember(
        public val oldName: String,
        public val newName: String,
        override val sinceVersion: String,
    ) : MigrationRule {
        override val description: String get() = "rename member .$oldName to .$newName"
    }

    /** Renames a named argument inside calls to [functionName]. */
    public data class RenameNamedArgument(
        public val functionName: String,
        public val oldName: String,
        public val newName: String,
        override val sinceVersion: String,
    ) : MigrationRule {
        override val description: String
            get() = "rename argument $oldName= to $newName= in $functionName(...)"
    }

    /** Replaces `oldName(` with `newName(` only at call sites. */
    public data class RenameFunction(
        public val oldName: String,
        public val newName: String,
        override val sinceVersion: String,
    ) : MigrationRule {
        override val description: String get() = "rename function $oldName() to $newName()"
    }

    /** Drops an import that the new version no longer needs. */
    public data class RemoveImport(
        public val path: String,
        override val sinceVersion: String,
    ) : MigrationRule {
        override val description: String get() = "remove import $path"
    }

    /** Adds an import when [whenSymbolUsed] appears and it is missing. */
    public data class AddImport(
        public val path: String,
        public val whenSymbolUsed: String,
        override val sinceVersion: String,
    ) : MigrationRule {
        override val description: String get() = "add import $path"
    }
}

public data class MigrationChange(
    public val rule: MigrationRule,
    public val line: Int,
    public val before: String,
    public val after: String,
)

public class MigrationResult(
    public val source: String,
    public val changes: List<MigrationChange>,
    public val warnings: List<String>,
) {
    public val changed: Boolean get() = changes.isNotEmpty()

    public fun summary(): String {
        if (changes.isEmpty()) return "no changes"
        val byRule = changes.groupingBy { it.rule.description }.eachCount()
        return byRule.entries.joinToString("\n") { (description, count) -> "$description ($count)" }
    }
}

public object ApiMigrator {
    /**
     * Applies [rules] whose sinceVersion is newer than [fromVersion] and not
     * newer than [toVersion] (simple dotted comparison; empty bounds mean
     * unbounded). Rules run in order; each sees the previous output.
     */
    public fun migrate(
        source: String,
        rules: List<MigrationRule>,
        fromVersion: String = "",
        toVersion: String = "",
    ): MigrationResult {
        var current = source
        val changes = mutableListOf<MigrationChange>()
        val warnings = mutableListOf<String>()
        for (rule in rules) {
            if (fromVersion.isNotEmpty() && compareVersions(rule.sinceVersion, fromVersion) <= 0) continue
            if (toVersion.isNotEmpty() && compareVersions(rule.sinceVersion, toVersion) > 0) continue
            val (next, ruleChanges) = applyRule(current, rule)
            current = next
            changes.addAll(ruleChanges)
        }
        // Leftover deprecated markers the rules could not rewrite safely.
        for (marker in listOf("TODO_MIGRATE", "@Deprecated")) {
            if (current.contains(marker)) {
                warnings.add("source still contains $marker; review manually")
            }
        }
        return MigrationResult(current, changes, warnings)
    }

    public fun compareVersions(
        a: String,
        b: String,
    ): Int {
        val aParts = a.split('.', '-').map { it.toIntOrNull() ?: 0 }
        val bParts = b.split('.', '-').map { it.toIntOrNull() ?: 0 }
        for (index in 0 until maxOf(aParts.size, bParts.size)) {
            val comparison = aParts.getOrElse(index) { 0 }.compareTo(bParts.getOrElse(index) { 0 })
            if (comparison != 0) return comparison
        }
        return 0
    }

    private fun applyRule(
        source: String,
        rule: MigrationRule,
    ): Pair<String, List<MigrationChange>> =
        when (rule) {
            is MigrationRule.RenameSymbol -> renameTokens(source, rule, rule.oldName, rule.newName) { _, _ -> true }
            is MigrationRule.RenameFunction ->
                renameTokens(source, rule, rule.oldName, rule.newName) { tokens, index ->
                    tokens.getOrNull(index + 1)?.text == "("
                }
            is MigrationRule.RenameMember ->
                renameTokens(source, rule, rule.oldName, rule.newName) { tokens, index ->
                    tokens.getOrNull(index - 1)?.text == "."
                }
            is MigrationRule.RenameNamedArgument -> renameNamedArgument(source, rule)
            is MigrationRule.RemoveImport -> removeImport(source, rule)
            is MigrationRule.AddImport -> addImport(source, rule)
        }

    private fun renameTokens(
        source: String,
        rule: MigrationRule,
        oldName: String,
        newName: String,
        predicate: (List<LexedToken>, Int) -> Boolean,
    ): Pair<String, List<MigrationChange>> {
        val tokens = RotlangLexer.lex(source)
        val edits = mutableListOf<TextEdit>()
        val changes = mutableListOf<MigrationChange>()
        for ((index, token) in tokens.withIndex()) {
            if (token.text != oldName) continue
            if (token.kind in setOf(RotlangTokenKind.STRING, RotlangTokenKind.COMMENT, RotlangTokenKind.KEYWORD)) continue
            if (!predicate(tokens, index)) continue
            edits.add(TextEdit(token.range, newName))
            changes.add(MigrationChange(rule, token.line + 1, oldName, newName))
        }
        return TextEdits.apply(source, edits) to changes
    }

    private fun renameNamedArgument(
        source: String,
        rule: MigrationRule.RenameNamedArgument,
    ): Pair<String, List<MigrationChange>> {
        val tokens = RotlangLexer.lex(source)
        val edits = mutableListOf<TextEdit>()
        val changes = mutableListOf<MigrationChange>()
        var callDepth = -1
        var depth = 0
        for ((index, token) in tokens.withIndex()) {
            when (token.text) {
                "(" -> {
                    depth++
                    val previous = tokens.getOrNull(index - 1)
                    if (previous?.text == rule.functionName) {
                        callDepth = depth
                    }
                }
                ")" -> {
                    if (depth == callDepth) callDepth = -1
                    depth--
                }
                rule.oldName -> {
                    if (callDepth == depth && tokens.getOrNull(index + 1)?.text == "=") {
                        edits.add(TextEdit(token.range, rule.newName))
                        changes.add(
                            MigrationChange(rule, token.line + 1, "${rule.oldName} =", "${rule.newName} ="),
                        )
                    }
                }
            }
        }
        return TextEdits.apply(source, edits) to changes
    }

    private fun removeImport(
        source: String,
        rule: MigrationRule.RemoveImport,
    ): Pair<String, List<MigrationChange>> {
        val lines = source.split('\n')
        val kept = mutableListOf<String>()
        val changes = mutableListOf<MigrationChange>()
        for ((index, line) in lines.withIndex()) {
            if (line.trim() == "import ${rule.path}") {
                changes.add(MigrationChange(rule, index + 1, line.trim(), ""))
            } else {
                kept.add(line)
            }
        }
        return kept.joinToString("\n") to changes
    }

    private fun addImport(
        source: String,
        rule: MigrationRule.AddImport,
    ): Pair<String, List<MigrationChange>> {
        val tokens = RotlangLexer.lex(source)
        val used = tokens.any { it.text == rule.whenSymbolUsed && it.kind != RotlangTokenKind.COMMENT }
        if (!used) return source to emptyList()
        if (source.lines().any { it.trim() == "import ${rule.path}" }) return source to emptyList()
        val lines = source.split('\n').toMutableList()
        val lastImport = lines.indexOfLast { it.trimStart().startsWith("import ") }
        val packageLine = lines.indexOfFirst { it.trimStart().startsWith("package ") }
        val insertAt =
            when {
                lastImport >= 0 -> lastImport + 1
                packageLine >= 0 -> packageLine + 1
                else -> 0
            }
        lines.add(insertAt, "import ${rule.path}")
        return lines.joinToString("\n") to
            listOf(MigrationChange(rule, insertAt + 1, "", "import ${rule.path}"))
    }
}

/**
 * The built-in migration catalogue. Each entry is a real 0.x rename from
 * the stdlib's evolution; new breaking releases append rules here and the
 * toolchain offers them through `ma3d migrate-api`.
 */
public object BuiltinMigrations {
    public val ALL: List<MigrationRule> =
        listOf(
            MigrationRule.RenameFunction("spawnEntity", "spawn", "0.2.0"),
            MigrationRule.RenameMember("position", "translation", "0.2.0"),
            MigrationRule.RenameNamedArgument("window", "widthPx", "width", "0.2.0"),
            MigrationRule.RenameNamedArgument("window", "heightPx", "height", "0.2.0"),
            MigrationRule.RenameSymbol("Vec3f", "Vec3", "0.3.0"),
            MigrationRule.RenameSymbol("Vec2f", "Vec2", "0.3.0"),
            MigrationRule.RenameSymbol("Quatf", "Quat", "0.3.0"),
            MigrationRule.RenameFunction("loadTexture", "texture", "0.3.0"),
            MigrationRule.RenameFunction("loadSound", "sound", "0.3.0"),
            MigrationRule.RemoveImport("ma3d.legacy", "0.3.0"),
            MigrationRule.RenameMember("deltaTime", "dt", "0.4.0"),
            MigrationRule.RenameNamedArgument("physicsBody", "massKg", "mass", "0.4.0"),
            MigrationRule.AddImport("ma3d.math.Vec3", "Vec3", "0.4.0"),
            MigrationRule.RenameFunction("drawSprite", "sprite", "0.5.0"),
            MigrationRule.RenameFunction("playSound", "play", "0.5.0"),
            MigrationRule.RenameMember("isVisible", "visible", "0.5.0"),
        )

    public fun rulesBetween(
        fromVersion: String,
        toVersion: String,
    ): List<MigrationRule> =
        ALL.filter { rule ->
            ApiMigrator.compareVersions(rule.sinceVersion, fromVersion) > 0 &&
                ApiMigrator.compareVersions(rule.sinceVersion, toVersion) <= 0
        }
}
