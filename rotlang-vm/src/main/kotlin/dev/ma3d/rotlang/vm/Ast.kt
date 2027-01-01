package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.RotValue

/** Binary operators of Rotlang, in the AST (before bytecode lowering). */
public enum class BinaryOp {
    ADD,
    SUB,
    MUL,
    DIV,
    MOD,
    POW,
    EQ,
    NE,
    LT,
    LE,
    GT,
    GE,
    AND,
    OR,
    BIT_AND,
    BIT_OR,
    BIT_XOR,
    SHL,
    SHR,
    IN,
}

/** Unary operators of Rotlang. */
public enum class UnaryOp { NEG, NOT, BIT_NOT }

/** Expression AST node. Every node carries the span it came from. */
public sealed interface Expr {
    public val span: SourceSpan

    public data class Literal(
        public val value: RotValue,
        override val span: SourceSpan,
    ) : Expr

    public data class Variable(
        public val name: String,
        override val span: SourceSpan,
    ) : Expr

    public data class ListLiteral(
        public val elements: List<Expr>,
        override val span: SourceSpan,
    ) : Expr

    /** Spread element `...expr` inside a list or map literal. */
    public data class Spread(
        public val expr: Expr,
        override val span: SourceSpan,
    ) : Expr

    /** One map-literal entry; exactly one of [key]/[keyExpr] is set, or [value] is a [Spread]. */
    public data class MapEntry(
        public val key: String?,
        public val keyExpr: Expr?,
        public val value: Expr,
        public val span: SourceSpan,
    )

    public data class MapLiteral(
        public val entries: List<MapEntry>,
        override val span: SourceSpan,
    ) : Expr

    /** Integer range `start..end` (inclusive) or `start..<end`; evaluates to a List of Int. */
    public data class Range(
        public val start: Expr,
        public val end: Expr,
        public val inclusive: Boolean = true,
        override val span: SourceSpan,
    ) : Expr

    public data class Unary(
        public val op: UnaryOp,
        public val operand: Expr,
        override val span: SourceSpan,
    ) : Expr

    public data class Binary(
        public val op: BinaryOp,
        public val left: Expr,
        public val right: Expr,
        override val span: SourceSpan,
    ) : Expr

    /**
     * Call of a named function: user function, host function, builtin, or a
     * variable holding a function value. [argumentNames] parallels [arguments]
     * for named arguments (null = positional); empty means all positional.
     */
    public data class Call(
        public val name: String,
        public val arguments: List<Expr>,
        override val span: SourceSpan,
        public val argumentNames: List<String?> = emptyList(),
    ) : Expr

    /** Call of an arbitrary function-valued expression: `(fn(x) => x)(1)`, `handlers[0](ev)`. */
    public data class CallValue(
        public val callee: Expr,
        public val arguments: List<Expr>,
        override val span: SourceSpan,
        /** Parallel named-argument names (null = positional); used by copy/method dispatch. */
        public val argumentNames: List<String?> = emptyList(),
    ) : Expr

    public data class Index(
        public val target: Expr,
        public val index: Expr,
        override val span: SourceSpan,
    ) : Expr

    public data class Field(
        public val target: Expr,
        public val name: String,
        override val span: SourceSpan,
    ) : Expr

    /** `target?.name`: null when the target is null. */
    public data class SafeField(
        public val target: Expr,
        public val name: String,
        override val span: SourceSpan,
    ) : Expr

    /** `target?.[index]`: null when the target is null. */
    public data class SafeIndex(
        public val target: Expr,
        public val index: Expr,
        override val span: SourceSpan,
    ) : Expr

    /** `condition ? thenExpr : elseExpr`. */
    public data class Ternary(
        public val condition: Expr,
        public val thenExpr: Expr,
        public val elseExpr: Expr,
        override val span: SourceSpan,
    ) : Expr

    /** `left ?: right`: right when left is null (left evaluated once). */
    public data class Elvis(
        public val left: Expr,
        public val right: Expr,
        override val span: SourceSpan,
    ) : Expr

    /** `expr is Type`: runtime type test; narrows the variable type in branches. */
    public data class IsType(
        public val target: Expr,
        public val type: TypeExpr,
        override val span: SourceSpan,
    ) : Expr

    /**
     * Anonymous function: Kotlin-style `{ x: Int -> x * 2 }` (implicit `it`
     * and receiver alias `this` when no parameters are declared), or the
     * legacy `fn(x) => x` form. Captures enclosing locals/globals by value.
     * A [suspend] lambda (`suspend { ... }`, or a plain brace lambda passed
     * to `launch`/`async`/`withTimeout`/`coroutineScope`) may call suspend
     * functions and suspension intrinsics; it can only run as a coroutine.
     */
    public data class Lambda(
        public val parameters: List<Parameter>,
        public val returnTypeAnnotation: RotType?,
        public val body: List<Stmt>,
        override val span: SourceSpan,
        public val richReturnType: TypeExpr? = null,
        public val suspend: Boolean = false,
    ) : Expr

    /** One `match` branch: pattern, optional guard, and the branch body. */
    public data class MatchBranch(
        public val pattern: Pattern,
        public val guard: Expr?,
        public val body: List<Stmt>,
        public val value: Expr?,
        public val span: SourceSpan,
    )

    /**
     * `match subject { pattern -> expr, ... }` as an expression. Statement
     * form uses [Stmt.Match]. A non-exhaustive match throws at runtime.
     */
    public data class Match(
        public val subject: Expr,
        public val branches: List<MatchBranch>,
        override val span: SourceSpan,
    ) : Expr
}

/** Patterns usable in `match` branches. */
public sealed interface Pattern {
    public val span: SourceSpan

    public data class Literal(
        public val value: RotValue,
        override val span: SourceSpan,
    ) : Pattern

    public data class Range(
        public val start: Long,
        public val end: Long,
        public val inclusive: Boolean,
        override val span: SourceSpan,
    ) : Pattern

    public data class Wildcard(
        override val span: SourceSpan,
    ) : Pattern

    /** Binds the subject (or the narrowed subject when [type] is set) to [name]. */
    public data class Binding(
        public val name: String,
        public val type: TypeExpr?,
        override val span: SourceSpan,
    ) : Pattern

    /** Matches when the subject `is` [type], without binding. */
    public data class TypePattern(
        public val type: TypeExpr,
        override val span: SourceSpan,
    ) : Pattern

    /** Matches when any alternative matches (literals/ranges only, no bindings). */
    public data class Or(
        public val alternatives: List<Pattern>,
        override val span: SourceSpan,
    ) : Pattern
}

/** Statement AST node. */
public sealed interface Stmt {
    public val span: SourceSpan

    /** `let`/`val` (mutable=false) or `var` (mutable=true) declaration with initializer. */
    public data class Declare(
        public val name: String,
        public val mutable: Boolean,
        public val typeAnnotation: RotType?,
        public val initializer: Expr,
        override val span: SourceSpan,
        public val richType: TypeExpr? = null,
        public val exported: Boolean = false,
    ) : Stmt

    /** Assignment to a variable. Compound assignments are desugared by the parser. */
    public data class Assign(
        public val name: String,
        public val value: Expr,
        override val span: SourceSpan,
    ) : Stmt

    /** `name[index] = value` on a list or map variable; produces a new container value. */
    public data class AssignIndex(
        public val name: String,
        public val index: Expr,
        public val value: Expr,
        override val span: SourceSpan,
    ) : Stmt

    /** `name.field = value` on a map variable. */
    public data class AssignField(
        public val name: String,
        public val field: String,
        public val value: Expr,
        override val span: SourceSpan,
    ) : Stmt

    public data class Expression(
        public val expr: Expr,
        override val span: SourceSpan,
    ) : Stmt

    public data class If(
        public val condition: Expr,
        public val thenBody: List<Stmt>,
        public val elseBody: List<Stmt>,
        override val span: SourceSpan,
    ) : Stmt

    public data class While(
        public val condition: Expr,
        public val body: List<Stmt>,
        override val span: SourceSpan,
    ) : Stmt

    public data class DoWhile(
        public val body: List<Stmt>,
        public val condition: Expr,
        override val span: SourceSpan,
    ) : Stmt

    /** `for (name in iterable)` where iterable is a List, Map (keys), String (chars) or range. */
    public data class For(
        public val name: String,
        public val iterable: Expr,
        public val body: List<Stmt>,
        override val span: SourceSpan,
    ) : Stmt

    public data class Return(
        public val value: Expr?,
        override val span: SourceSpan,
    ) : Stmt

    public data class Break(
        override val span: SourceSpan,
    ) : Stmt

    public data class Continue(
        override val span: SourceSpan,
    ) : Stmt

    public data class Block(
        public val body: List<Stmt>,
        override val span: SourceSpan,
        public val transparent: Boolean = false,
    ) : Stmt

    /** `try { ... } catch (name) { ... }`; runtime errors are catchable as maps. */
    public data class TryCatch(
        public val body: List<Stmt>,
        public val catchName: String?,
        public val catchBody: List<Stmt>,
        override val span: SourceSpan,
    ) : Stmt

    /** `throw expr`: throws any value; uncaught it becomes a structured VM error. */
    public data class Throw(
        public val value: Expr,
        override val span: SourceSpan,
    ) : Stmt

    /**
     * `yield expr` inside a function makes it a generator: calling it runs the
     * body eagerly and returns the list of yielded values.
     */
    public data class Yield(
        public val value: Expr,
        override val span: SourceSpan,
    ) : Stmt

    /** Statement form of `match`; branch bodies are statement lists. */
    public data class Match(
        public val subject: Expr,
        public val branches: List<Expr.MatchBranch>,
        override val span: SourceSpan,
    ) : Stmt
}

/** One declared function parameter; a missing annotation means [RotType.ANY]. */
public data class Parameter(
    public val name: String,
    public val typeAnnotation: RotType?,
    public val span: SourceSpan,
    public val richType: TypeExpr? = null,
    public val defaultValue: Expr? = null,
)

/**
 * Top-level `fun` declaration (legacy `fn` accepted). Functions are hoisted:
 * callable before their textual position. Extension functions carry their
 * [receiverType] and take the receiver as an implicit first parameter named
 * `this`; [infix]/[operator] record the Kotlin-style modifiers. A [suspend]
 * function (`suspend fun`) may suspend at `delayTicks`/`await`/channel
 * points and may only be called from another suspend context or launched as
 * a coroutine through the deterministic scheduler.
 */
public data class FunctionDecl(
    public val name: String,
    public val parameters: List<Parameter>,
    public val returnTypeAnnotation: RotType?,
    public val body: List<Stmt>,
    public val span: SourceSpan,
    public val typeParameters: List<String> = emptyList(),
    public val richReturnType: TypeExpr? = null,
    public val exported: Boolean = false,
    public val receiverType: String? = null,
    public val infix: Boolean = false,
    public val operator: Boolean = false,
    public val suspend: Boolean = false,
)

/** Kind of a Kotlin-style type declaration. */
public enum class TypeDeclKind { DATA_CLASS, SEALED_CLASS, SEALED_INTERFACE, ENUM_CLASS, OBJECT, SCENE, ARCHETYPE }

/** One field of a data class / enum constructor property. */
public data class TypeField(
    public val name: String,
    public val mutable: Boolean,
    public val richType: TypeExpr?,
    public val span: SourceSpan,
    /** Default value (data/enum) or initializer (object/archetype), when present. */
    public val defaultValue: Expr? = null,
    /** False for body properties of a data class (not constructor parameters). */
    public val constructorField: Boolean = true,
)

/**
 * Metadata for a `data class` / `sealed class` / `enum class` / `object`
 * declaration. Values are tagged maps at runtime (`{type: "Player", ...}`);
 * this metadata lets the checker know the type names, sealed variants (for
 * exhaustive `when`) and enum entries, and lets tooling render declarations.
 */
public data class TypeDecl(
    public val name: String,
    public val kind: TypeDeclKind,
    public val fields: List<TypeField> = emptyList(),
    /** Sealed parent name for variants, when declared with `: Parent`. */
    public val supertype: String? = null,
    /** Variant type names for sealed declarations. */
    public val variants: List<String> = emptyList(),
    /** Entry names for enum declarations, in declaration order. */
    public val enumEntries: List<String> = emptyList(),
    public val typeParameters: List<String> = emptyList(),
    public val span: SourceSpan,
    /** Member functions declared in the body (methods / scene sections). */
    public val methods: List<FunctionDecl> = emptyList(),
    /** Companion-object functions, when a companion was declared. */
    public val companionMethods: List<FunctionDecl> = emptyList(),
    /** Literal constructor arguments per enum entry, parallel to [enumEntries]. */
    public val enumEntryValues: List<Map<String, RotValue>> = emptyList(),
)

/**
 * `import "module"`, `import { a, b } from "module"` or
 * `import "module" as alias`. Resolved by the module linker before checking;
 * a bare compile without a module source reports imports as an error.
 */
public data class ImportDecl(
    public val module: String,
    public val names: List<String>?,
    public val alias: String?,
    public val span: SourceSpan,
)

/**
 * Parsed program: imports, hoisted function declarations plus top-level
 * statements. Top-level `let`/`var` declarations become module globals; the
 * remaining top-level statements form the module initializer, run once on load.
 */
public data class Program(
    public val functions: List<FunctionDecl>,
    public val body: List<Stmt>,
    public val imports: List<ImportDecl> = emptyList(),
    /** Kotlin-style type declarations (data/sealed/enum/object) in the program. */
    public val types: List<TypeDecl> = emptyList(),
)
