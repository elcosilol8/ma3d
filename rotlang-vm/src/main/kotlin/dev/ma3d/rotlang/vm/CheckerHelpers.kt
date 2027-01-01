package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.RotValue

/*
 * Pure checker helpers split out of Checker.kt: constant-expression and
 * pattern predicates, literal/host type mapping, and did-you-mean
 * suggestions. None of them touch checker state.
 */

internal fun isConstantExpr(expr: Expr): Boolean =
    when (expr) {
        is Expr.Literal -> true
        is Expr.ListLiteral -> expr.elements.all { isConstantExpr(it) }
        is Expr.MapLiteral ->
            expr.entries.all {
                (it.keyExpr == null || isConstantExpr(it.keyExpr)) && isConstantExpr(it.value)
            }
        is Expr.Unary -> isConstantExpr(expr.operand)
        is Expr.Binary ->
            expr.op != BinaryOp.AND &&
                expr.op != BinaryOp.OR &&
                isConstantExpr(expr.left) &&
                isConstantExpr(expr.right)
        is Expr.Range -> isConstantExpr(expr.start) && isConstantExpr(expr.end)
        else -> false
    }

/** Closest candidate to [name] by edit distance, for diagnostics. */
internal fun suggestion(
    name: String,
    candidates: Collection<String>,
): String? {
    var best: String? = null
    var bestDistance = Int.MAX_VALUE
    for (candidate in candidates) {
        if (candidate == name || candidate.startsWith("$")) continue
        val distance = editDistance(name.lowercase(), candidate.lowercase())
        val prefixBonus =
            if (candidate.lowercase().startsWith(name.lowercase()) ||
                name.lowercase().startsWith(candidate.lowercase())
            ) {
                1
            } else {
                0
            }
        val score = distance - prefixBonus
        if (score < bestDistance) {
            bestDistance = score
            best = candidate
        }
    }
    val threshold = if (name.length <= 4) 1 else 2
    return if (best != null && bestDistance <= threshold) best else null
}

internal fun editDistance(
    a: String,
    b: String,
): Int {
    // Adjacent transposition ("hael" for "heal") is one typo, not two.
    if (a.length == b.length) {
        val diffs = a.indices.filter { a[it] != b[it] }
        if (diffs.size == 2 &&
            diffs[1] == diffs[0] + 1 &&
            a[diffs[0]] == b[diffs[1]] &&
            a[diffs[1]] == b[diffs[0]]
        ) {
            return 1
        }
    }
    if (a == b) return 0
    if (a.isEmpty()) return b.length
    if (b.isEmpty()) return a.length
    var previous = IntArray(b.length + 1) { it }
    var current = IntArray(b.length + 1)
    for (i in 1..a.length) {
        current[0] = i
        for (j in 1..b.length) {
            val substitution =
                previous[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1
            current[j] =
                minOf(previous[j] + 1, current[j - 1] + 1, substitution)
        }
        val swap = previous
        previous = current
        current = swap
    }
    return previous[b.length]
}

internal fun didYouMean(
    name: String,
    candidates: Collection<String>,
): String = suggestion(name, candidates)?.let { " (did you mean '$it'?)" } ?: ""

internal fun patternBinding(
    pattern: Pattern,
    subjectType: TypeExpr,
    span: SourceSpan,
): Pair<String, TypeExpr>? =
    when (pattern) {
        is Pattern.Binding -> pattern.name to (pattern.type ?: subjectType)
        else -> null
    }

internal fun isCatchAll(pattern: Pattern): Boolean = pattern is Pattern.Wildcard || (pattern is Pattern.Binding && pattern.type == null)

internal fun literalType(value: RotValue): TypeExpr =
    when (value) {
        is RotValue.IntValue -> TypeExpr.INT
        is RotValue.FloatValue -> TypeExpr.FLOAT
        is RotValue.BoolValue -> TypeExpr.BOOL
        is RotValue.StringValue -> TypeExpr.STRING
        is RotValue.ListValue -> TypeExpr.listOf(TypeExpr.ANY)
        is RotValue.MapValue -> TypeExpr.mapOf(TypeExpr.ANY)
        RotValue.NullValue -> TypeExpr.NULL
        RotValue.UnitValue -> TypeExpr.UNIT
        is RotValue.FunctionValue -> TypeExpr.Named("Function")
    }

internal fun hostType(typeName: String): TypeExpr = TypeExpr.parse(typeName) ?: TypeExpr.ANY

internal fun isNumeric(type: TypeExpr): Boolean = type == TypeExpr.INT || type == TypeExpr.FLOAT
