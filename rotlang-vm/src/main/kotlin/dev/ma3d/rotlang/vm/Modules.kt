package dev.ma3d.rotlang.vm

import java.nio.file.Files
import java.nio.file.Path

/** Source of Rotlang modules for `import`. Returns null for unknown modules. */
public fun interface ModuleSource {
    public fun load(moduleName: String): String?
}

/** In-memory module source, for tests, REPLs and embedded scripts. */
public class InMemoryModuleSource(
    private val modules: Map<String, String>,
) : ModuleSource {
    override fun load(moduleName: String): String? = modules[moduleName] ?: modules["$moduleName.rot"]

    public fun names(): List<String> = modules.keys.sorted()
}

/**
 * File-backed module source rooted at [root]. Module `a/b` resolves to
 * `a/b.rot` then `a/b` under the root; paths escaping the root are refused.
 */
public class FileModuleSource(
    private val root: Path,
) : ModuleSource {
    override fun load(moduleName: String): String? {
        val normalizedRoot = root.toAbsolutePath().normalize()
        for (candidate in listOf("$moduleName.rot", moduleName)) {
            val path = normalizedRoot.resolve(candidate).normalize()
            if (!path.startsWith(normalizedRoot)) return null
            if (Files.isRegularFile(path)) return Files.readString(path)
        }
        return null
    }
}

/** One module in a linked graph, for tooling and diagnostics. */
public data class LinkedModuleInfo(
    public val name: String,
    public val exports: List<String>,
    public val imports: List<String>,
)

/** Outcome of linking a program with its imports. */
public sealed interface LinkResult {
    public data class Ok(
        public val program: Program,
        public val modules: List<LinkedModuleInfo>,
    ) : LinkResult

    public data class Failed(
        public val errors: List<ScriptError>,
    ) : LinkResult
}

/**
 * Module linker: resolves `import` declarations recursively, detects cycles,
 * and merges every module into one [Program] with mangled top-level names
 * (`module::name`), so the existing checker/compiler/VM run it unchanged.
 *
 * Export rules: when a module marks anything `export`, only exported
 * top-level functions/globals are importable; otherwise everything not
 * starting with `_` is exported. Import forms:
 * - `import { a, b } from "mod"` brings `a`/`b` into scope unqualified.
 * - `import "mod"` brings all exports in unqualified.
 * - `import "mod" as m` binds `m.name` for exported names.
 *
 * Module initializers run in dependency order (dependencies first), each
 * module once. Name rewriting respects local shadowing.
 */
public object ModuleLinker {
    public fun link(
        entry: Program,
        source: ModuleSource,
    ): LinkResult {
        val linker = Linker(source)
        return linker.link(entry)
    }

    /** Convenience: parse [entrySource] then link. Parse errors are returned as-is. */
    public fun linkSource(
        entrySource: String,
        source: ModuleSource,
    ): LinkResult {
        val lexed = Lexer(entrySource).tokenize()
        if (lexed.errors.isNotEmpty()) return LinkResult.Failed(lexed.errors)
        return when (val parsed = Parser(lexed.tokens).parseProgram()) {
            is ParseResult.Ok -> link(parsed.program, source)
            is ParseResult.Failed -> LinkResult.Failed(listOf(parsed.error))
        }
    }

    private class LoadedModule(
        val name: String,
        val program: Program,
        val exports: Set<String>,
        val topLevelNames: Set<String>,
    )

    private class Linker(
        private val source: ModuleSource,
    ) {
        private val loaded: MutableMap<String, LoadedModule> = mutableMapOf()
        private val order: MutableList<String> = mutableListOf()
        private val errors: MutableList<ScriptError> = mutableListOf()

        fun link(entry: Program): LinkResult {
            // Load the transitive closure first (also detects cycles).
            val visiting = mutableListOf<String>()
            for (import in entry.imports) {
                loadModule(import.module, visiting, import.span)
            }
            if (errors.isNotEmpty()) return LinkResult.Failed(errors)

            val functions = mutableListOf<FunctionDecl>()
            val body = mutableListOf<Stmt>()
            val types = mutableListOf<TypeDecl>()
            val infos = mutableListOf<LinkedModuleInfo>()

            // Dependencies first, in load-completion order.
            for (moduleName in order) {
                val module = loaded.getValue(moduleName)
                val renames = renamesFor(module.program, moduleName, entry = false)
                val renamed = renameProgram(module.program, renames, moduleName)
                functions += renamed.functions
                body += renamed.body
                types += renamed.types
                infos +=
                    LinkedModuleInfo(
                        name = moduleName,
                        exports = module.exports.sorted(),
                        imports = module.program.imports.map { it.module },
                    )
            }
            val entryRenames = renamesFor(entry, moduleName = null, entry = true)
            if (errors.isNotEmpty()) return LinkResult.Failed(errors)
            val renamedEntry = renameProgram(entry, entryRenames, moduleName = null)
            functions += renamedEntry.functions
            body += renamedEntry.body
            types += renamedEntry.types
            return LinkResult.Ok(
                Program(functions, body, imports = emptyList(), types = types),
                infos,
            )
        }

        private fun loadModule(
            name: String,
            visiting: MutableList<String>,
            span: SourceSpan,
        ) {
            if (name in loaded) return
            if (name in visiting) {
                val chain = (visiting.dropWhile { it != name } + name).joinToString(" -> ")
                errors +=
                    ScriptError(
                        ErrorKind.CHECK,
                        "Import cycle detected: $chain",
                        span,
                    )
                return
            }
            val text = source.load(name)
            if (text == null) {
                errors +=
                    ScriptError(
                        ErrorKind.CHECK,
                        "Module '$name' not found",
                        span,
                    )
                return
            }
            val lexed = Lexer(text).tokenize()
            if (lexed.errors.isNotEmpty()) {
                errors +=
                    lexed.errors.map {
                        it.copy(message = "In module '$name': ${it.message}")
                    }
                return
            }
            val program =
                when (val parsed = Parser(lexed.tokens).parseProgram()) {
                    is ParseResult.Ok -> parsed.program
                    is ParseResult.Failed -> {
                        errors +=
                            parsed.error.copy(
                                message = "In module '$name': ${parsed.error.message}",
                            )
                        return
                    }
                }
            visiting += name
            for (import in program.imports) {
                loadModule(import.module, visiting, import.span)
            }
            visiting.removeAt(visiting.size - 1)
            val topLevel = mutableSetOf<String>()
            val exported = mutableSetOf<String>()
            var anyExport = false
            for (function in program.functions) {
                topLevel += function.name
                if (function.exported) {
                    anyExport = true
                    exported += function.name
                }
            }
            for (statement in program.body) {
                if (statement is Stmt.Declare) {
                    topLevel += statement.name
                    if (statement.exported) {
                        anyExport = true
                        exported += statement.name
                    }
                }
            }
            val exports =
                if (anyExport) {
                    exported
                } else {
                    topLevel.filter { !it.startsWith("_") }.toSet()
                }
            loaded[name] = LoadedModule(name, program, exports, topLevel)
            order += name
        }

        private fun mangle(
            moduleName: String,
            name: String,
        ): String {
            val prefix = moduleName.replace(Regex("[^A-Za-z0-9_]"), "_")
            return "$prefix::$name"
        }

        /**
         * Rename map for one program: its own top-level names (mangled when
         * it is an imported module) plus the names its imports bring in.
         * Alias imports are recorded separately with a `$alias:` prefix key.
         */
        private fun renamesFor(
            program: Program,
            moduleName: String?,
            entry: Boolean,
        ): Map<String, String> {
            val renames = mutableMapOf<String, String>()
            if (!entry && moduleName != null) {
                val module = loaded.getValue(moduleName)
                for (name in module.topLevelNames) {
                    renames[name] = mangle(moduleName, name)
                }
            }
            for (import in program.imports) {
                val dependency = loaded[import.module] ?: continue
                when {
                    import.alias != null -> {
                        for (export in dependency.exports) {
                            renames["\$alias:${import.alias}.$export"] =
                                mangle(import.module, export)
                        }
                    }
                    import.names != null -> {
                        for (name in import.names) {
                            when {
                                name !in dependency.topLevelNames ->
                                    errors +=
                                        ScriptError(
                                            ErrorKind.CHECK,
                                            "Module '${import.module}' has no top-level '$name' to import",
                                            import.span,
                                        )
                                name !in dependency.exports ->
                                    errors +=
                                        ScriptError(
                                            ErrorKind.CHECK,
                                            "'$name' is not exported by module '${import.module}'",
                                            import.span,
                                        )
                                name in renames && renames[name] != mangle(import.module, name) ->
                                    errors +=
                                        ScriptError(
                                            ErrorKind.CHECK,
                                            "Imported name '$name' conflicts with another import",
                                            import.span,
                                        )
                                else -> renames[name] = mangle(import.module, name)
                            }
                        }
                    }
                    else -> {
                        for (export in dependency.exports) {
                            if (export in renames &&
                                renames[export] != mangle(import.module, export)
                            ) {
                                errors +=
                                    ScriptError(
                                        ErrorKind.CHECK,
                                        "Imported name '$export' from '${import.module}' " +
                                            "conflicts with another import",
                                        import.span,
                                    )
                            } else {
                                renames[export] = mangle(import.module, export)
                            }
                        }
                    }
                }
            }
            return renames
        }

        /**
         * Rewrites references using [renames], respecting shadowing: a name
         * bound by a parameter/local/loop/catch/match binding is never
         * renamed inside its scope.
         */
        private fun renameProgram(
            program: Program,
            renames: Map<String, String>,
            moduleName: String?,
        ): Program {
            val ownTopLevel =
                if (moduleName != null) {
                    loaded.getValue(moduleName).topLevelNames
                } else {
                    emptySet()
                }

            fun renameOwn(name: String): String = if (moduleName != null && name in ownTopLevel) mangle(moduleName, name) else name

            val functions =
                program.functions.map { function ->
                    val bound = function.parameters.map { it.name }.toMutableSet()
                    function.copy(
                        name = renameOwn(function.name),
                        body = renameStatements(function.body, renames, bound),
                    )
                }
            val body =
                program.body.map { statement ->
                    if (statement is Stmt.Declare &&
                        moduleName != null &&
                        statement.name in ownTopLevel
                    ) {
                        val renamedInitializer =
                            renameExpr(statement.initializer, renames, mutableSetOf())
                        statement.copy(
                            name = mangle(moduleName, statement.name),
                            initializer = renamedInitializer,
                        )
                    } else {
                        renameStatement(statement, renames, mutableSetOf())
                    }
                }
            return Program(functions, body, imports = emptyList(), types = program.types)
        }

        private fun renameStatements(
            statements: List<Stmt>,
            renames: Map<String, String>,
            bound: MutableSet<String>,
        ): List<Stmt> {
            val localBound = bound.toMutableSet()
            return statements.map { statement ->
                val renamed = renameStatement(statement, renames, localBound)
                if (statement is Stmt.Declare) localBound += statement.name
                renamed
            }
        }

        private fun resolve(
            name: String,
            renames: Map<String, String>,
            bound: Set<String>,
        ): String = if (name in bound) name else renames[name] ?: name

        private fun renameStatement(
            statement: Stmt,
            renames: Map<String, String>,
            bound: MutableSet<String>,
        ): Stmt {
            fun e(expr: Expr): Expr = renameExpr(expr, renames, bound)

            fun block(
                statements: List<Stmt>,
                extraBound: Set<String> = emptySet(),
            ): List<Stmt> = renameStatements(statements, renames, (bound + extraBound).toMutableSet())
            return when (statement) {
                is Stmt.Declare -> statement.copy(initializer = e(statement.initializer))
                is Stmt.Assign ->
                    statement.copy(
                        name = resolve(statement.name, renames, bound),
                        value = e(statement.value),
                    )
                is Stmt.AssignIndex ->
                    statement.copy(
                        name = resolve(statement.name, renames, bound),
                        index = e(statement.index),
                        value = e(statement.value),
                    )
                is Stmt.AssignField ->
                    statement.copy(
                        name = resolve(statement.name, renames, bound),
                        value = e(statement.value),
                    )
                is Stmt.Expression -> statement.copy(expr = e(statement.expr))
                is Stmt.If ->
                    statement.copy(
                        condition = e(statement.condition),
                        thenBody = block(statement.thenBody),
                        elseBody = block(statement.elseBody),
                    )
                is Stmt.While ->
                    statement.copy(
                        condition = e(statement.condition),
                        body = block(statement.body),
                    )
                is Stmt.DoWhile ->
                    statement.copy(
                        body = block(statement.body),
                        condition = e(statement.condition),
                    )
                is Stmt.For ->
                    statement.copy(
                        iterable = e(statement.iterable),
                        body = block(statement.body, setOf(statement.name)),
                    )
                is Stmt.Return -> statement.copy(value = statement.value?.let { e(it) })
                is Stmt.Break, is Stmt.Continue -> statement
                is Stmt.Block -> statement.copy(body = block(statement.body))
                is Stmt.TryCatch ->
                    statement.copy(
                        body = block(statement.body),
                        catchBody =
                            block(
                                statement.catchBody,
                                listOfNotNull(statement.catchName).toSet(),
                            ),
                    )
                is Stmt.Throw -> statement.copy(value = e(statement.value))
                is Stmt.Yield -> statement.copy(value = e(statement.value))
                is Stmt.Match ->
                    statement.copy(
                        subject = e(statement.subject),
                        branches =
                            statement.branches.map { branch ->
                                val branchBound =
                                    listOfNotNull(
                                        (branch.pattern as? Pattern.Binding)?.name,
                                    ).toSet()
                                branch.copy(
                                    guard =
                                        branch.guard?.let {
                                            renameExpr(it, renames, bound + branchBound)
                                        },
                                    body = block(branch.body, branchBound),
                                    value =
                                        branch.value?.let {
                                            renameExpr(it, renames, bound + branchBound)
                                        },
                                )
                            },
                    )
            }
        }

        private fun renameExpr(
            expr: Expr,
            renames: Map<String, String>,
            bound: Set<String>,
        ): Expr {
            fun e(child: Expr): Expr = renameExpr(child, renames, bound)
            return when (expr) {
                is Expr.Literal -> expr
                is Expr.Variable -> expr.copy(name = resolve(expr.name, renames, bound))
                is Expr.ListLiteral -> expr.copy(elements = expr.elements.map { e(it) })
                is Expr.Spread -> expr.copy(expr = e(expr.expr))
                is Expr.MapLiteral ->
                    expr.copy(
                        entries =
                            expr.entries.map { entry ->
                                entry.copy(
                                    keyExpr = entry.keyExpr?.let { e(it) },
                                    value = e(entry.value),
                                )
                            },
                    )
                is Expr.Range -> expr.copy(start = e(expr.start), end = e(expr.end))
                is Expr.Unary -> expr.copy(operand = e(expr.operand))
                is Expr.Binary -> expr.copy(left = e(expr.left), right = e(expr.right))
                is Expr.Call ->
                    expr.copy(
                        name = resolve(expr.name, renames, bound),
                        arguments = expr.arguments.map { e(it) },
                    )
                is Expr.CallValue -> {
                    // alias.fn(args) -> mangled call
                    val field = expr.callee as? Expr.Field
                    val aliasVariable = field?.target as? Expr.Variable
                    val mangled =
                        if (field != null &&
                            aliasVariable != null &&
                            aliasVariable.name !in bound
                        ) {
                            renames["\$alias:${aliasVariable.name}.${field.name}"]
                        } else {
                            null
                        }
                    if (mangled != null) {
                        Expr.Call(mangled, expr.arguments.map { e(it) }, expr.span)
                    } else {
                        expr.copy(
                            callee = e(expr.callee),
                            arguments = expr.arguments.map { e(it) },
                        )
                    }
                }
                is Expr.Index -> expr.copy(target = e(expr.target), index = e(expr.index))
                is Expr.SafeIndex -> expr.copy(target = e(expr.target), index = e(expr.index))
                is Expr.Field -> {
                    val aliasVariable = expr.target as? Expr.Variable
                    val mangled =
                        if (aliasVariable != null && aliasVariable.name !in bound) {
                            renames["\$alias:${aliasVariable.name}.${expr.name}"]
                        } else {
                            null
                        }
                    if (mangled != null) {
                        Expr.Variable(mangled, expr.span)
                    } else {
                        expr.copy(target = e(expr.target))
                    }
                }
                is Expr.SafeField -> expr.copy(target = e(expr.target))
                is Expr.Ternary ->
                    expr.copy(
                        condition = e(expr.condition),
                        thenExpr = e(expr.thenExpr),
                        elseExpr = e(expr.elseExpr),
                    )
                is Expr.Elvis -> expr.copy(left = e(expr.left), right = e(expr.right))
                is Expr.IsType -> expr.copy(target = e(expr.target))
                is Expr.Lambda ->
                    expr.copy(
                        body =
                            renameStatements(
                                expr.body,
                                renames,
                                (bound + expr.parameters.map { it.name }).toMutableSet(),
                            ),
                    )
                is Expr.Match ->
                    expr.copy(
                        subject = e(expr.subject),
                        branches =
                            expr.branches.map { branch ->
                                val branchBound =
                                    bound +
                                        listOfNotNull(
                                            (branch.pattern as? Pattern.Binding)?.name,
                                        )
                                branch.copy(
                                    guard = branch.guard?.let { renameExpr(it, renames, branchBound) },
                                    body =
                                        renameStatements(
                                            branch.body,
                                            renames,
                                            branchBound.toMutableSet(),
                                        ),
                                    value = branch.value?.let { renameExpr(it, renames, branchBound) },
                                )
                            },
                    )
            }
        }
    }
}
