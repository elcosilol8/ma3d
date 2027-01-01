@file:Suppress("TooManyFunctions") // one cohesive typed-result vocabulary file

package dev.ma3d.rotlang

/**
 * Typed errors as data — the Rotlang-wide error model (Emanuel, wave 5):
 * gameplay and host failures are values, never exceptions crossing the
 * script boundary. Kotlin subsystems return [RotResult] with a [RotError];
 * scripts receive the same shape encoded as a plain map:
 *
 * ```
 * { ok: true,  value: <anything>, error: null }
 * { ok: false, value: null, error: { code: "net.peer_unknown",
 *                                     message: "...", details: {...} } }
 * ```
 *
 * The [RotError.code] is a stable, dotted, machine-readable identifier a
 * script can `when` over; [RotError.message] is for humans and logs and
 * may change between versions; [RotError.details] carries structured
 * context (the offending id, the expected type, the limit hit, ...).
 * Codes are namespaced by subsystem: `net.*`, `anim.*`, `ui.*`,
 * `task.*`, `asset.*`, `validation.*`, `host.*`.
 */
public data class RotError(
    public val code: String,
    public val message: String,
    public val details: Map<String, RotValue> = emptyMap(),
) {
    init {
        require(code.isNotBlank()) { "RotError code must not be blank" }
    }

    /** The subsystem namespace of [code]: the part before the first dot. */
    public val namespace: String
        get() = code.substringBefore('.')

    /** Returns a copy with one extra structured detail attached. */
    public fun withDetail(
        key: String,
        value: RotValue,
    ): RotError = copy(details = details + (key to RotValues.deepCopy(value)))

    /** Returns a copy with several structured details attached. */
    public fun withDetails(extra: Map<String, RotValue>): RotError =
        copy(details = details + extra.mapValues { RotValues.deepCopy(it.value) })

    /** Encodes this error as the map scripts see inside a result map. */
    public fun toRotValue(): RotValue =
        RotValue.MapValue(
            linkedMapOf(
                "code" to RotValue.StringValue(code),
                "message" to RotValue.StringValue(message),
                "details" to RotValue.MapValue(details.mapValues { RotValues.deepCopy(it.value) }),
            ),
        )

    public companion object {
        /** Builds an error from a stable [code] and a human [message]. */
        public fun of(
            code: String,
            message: String,
        ): RotError = RotError(code, message)

        /** Decodes an error map produced by [toRotValue]; null when malformed. */
        public fun fromRotValue(value: RotValue): RotError? {
            val entries = (value as? RotValue.MapValue)?.entries ?: return null
            val code = (entries["code"] as? RotValue.StringValue)?.value ?: return null
            if (code.isBlank()) return null
            val message = (entries["message"] as? RotValue.StringValue)?.value ?: ""
            val details = (entries["details"] as? RotValue.MapValue)?.entries ?: emptyMap()
            return RotError(code, message, details.mapValues { RotValues.deepCopy(it.value) })
        }

        // -- Shared codes, so subsystems agree on the common failures. --

        public fun invalidArgument(
            what: String,
            why: String,
        ): RotError =
            RotError(
                "validation.invalid_argument",
                "$what: $why",
                mapOf("argument" to RotValue.StringValue(what)),
            )

        public fun notFound(
            kind: String,
            id: String,
        ): RotError =
            RotError(
                "validation.not_found",
                "$kind '$id' does not exist",
                mapOf(
                    "kind" to RotValue.StringValue(kind),
                    "id" to RotValue.StringValue(id),
                ),
            )

        public fun duplicate(
            kind: String,
            id: String,
        ): RotError =
            RotError(
                "validation.duplicate",
                "$kind '$id' already exists",
                mapOf(
                    "kind" to RotValue.StringValue(kind),
                    "id" to RotValue.StringValue(id),
                ),
            )

        public fun typeMismatch(
            expected: String,
            actual: String,
            where: String,
        ): RotError =
            RotError(
                "validation.type_mismatch",
                "$where expects $expected, got $actual",
                mapOf(
                    "expected" to RotValue.StringValue(expected),
                    "actual" to RotValue.StringValue(actual),
                    "where" to RotValue.StringValue(where),
                ),
            )

        public fun limitExceeded(
            what: String,
            limit: Long,
        ): RotError =
            RotError(
                "validation.limit_exceeded",
                "$what exceeds the limit of $limit",
                mapOf(
                    "what" to RotValue.StringValue(what),
                    "limit" to RotValue.IntValue(limit),
                ),
            )
    }
}

/** Shorthand for the result type every fallible host subsystem returns. */
public typealias RotOutcome<T> = RotResult<T, RotError>

/** Builds a successful [RotOutcome]. */
public fun <T> rotOk(value: T): RotOutcome<T> = RotResult.Ok(value)

/** Builds a failed [RotOutcome] from a [RotError]. */
public fun <T> rotErr(error: RotError): RotOutcome<T> = RotResult.Err(error)

/** Builds a failed [RotOutcome] from a stable code and message. */
public fun <T> rotErr(
    code: String,
    message: String,
): RotOutcome<T> = RotResult.Err(RotError(code, message))

/**
 * Encodes an outcome of script values as the result map scripts receive.
 * This is the one canonical encoding; every wave-5 host function that can
 * fail returns it, so Rotlang code handles errors uniformly:
 *
 * ```
 * val joined = netJoin("lobby", "ana")
 * if (!joined.ok) { showError(joined.error.code); return }
 * val peer = joined.value
 * ```
 */
public fun RotOutcome<RotValue>.toRotValue(): RotValue =
    when (this) {
        is RotResult.Ok ->
            RotValue.MapValue(
                linkedMapOf(
                    "ok" to RotValue.BoolValue(true),
                    "value" to RotValues.deepCopy(value),
                    "error" to RotValue.NullValue,
                ),
            )
        is RotResult.Err ->
            RotValue.MapValue(
                linkedMapOf(
                    "ok" to RotValue.BoolValue(false),
                    "value" to RotValue.NullValue,
                    "error" to error.toRotValue(),
                ),
            )
    }

/** Decodes a result map produced by [toRotValue]; null when malformed. */
public fun rotOutcomeFromRotValue(value: RotValue): RotOutcome<RotValue>? {
    val entries = (value as? RotValue.MapValue)?.entries ?: return null
    val ok = (entries["ok"] as? RotValue.BoolValue)?.value ?: return null
    return if (ok) {
        RotResult.Ok(entries["value"]?.let { RotValues.deepCopy(it) } ?: RotValue.NullValue)
    } else {
        val error = entries["error"]?.let { RotError.fromRotValue(it) } ?: return null
        RotResult.Err(error)
    }
}

/** True when [value] is a result map in the canonical encoding. */
public fun isRotOutcome(value: RotValue): Boolean = rotOutcomeFromRotValue(value) != null

/** Runs [block] when ok, for side effects; returns the outcome unchanged. */
public fun <T> RotOutcome<T>.tap(block: (T) -> Unit): RotOutcome<T> {
    if (this is RotResult.Ok) block(value)
    return this
}

/** Runs [block] when failed, for logging/metrics; returns the outcome. */
public fun <T> RotOutcome<T>.tapError(block: (RotError) -> Unit): RotOutcome<T> {
    if (this is RotResult.Err) block(error)
    return this
}

/** Recovers from a failure by computing a replacement outcome. */
public fun <T> RotOutcome<T>.recover(block: (RotError) -> RotOutcome<T>): RotOutcome<T> =
    when (this) {
        is RotResult.Ok -> this
        is RotResult.Err -> block(error)
    }

/** Fails with [error] when ok but [predicate] rejects the value. */
public fun <T> RotOutcome<T>.ensure(
    error: RotError,
    predicate: (T) -> Boolean,
): RotOutcome<T> =
    when (this) {
        is RotResult.Err -> this
        is RotResult.Ok -> if (predicate(value)) this else RotResult.Err(error)
    }

/** Attaches context to a failure: prefixes the message, keeps the code. */
public fun <T> RotOutcome<T>.context(what: String): RotOutcome<T> =
    when (this) {
        is RotResult.Ok -> this
        is RotResult.Err -> RotResult.Err(error.copy(message = "$what: ${error.message}"))
    }

/** Combines two outcomes; the first failure wins, left to right. */
public fun <A, B, R> zipOutcomes(
    first: RotOutcome<A>,
    second: RotOutcome<B>,
    combine: (A, B) -> R,
): RotOutcome<R> =
    when {
        first is RotResult.Err -> RotResult.Err(first.error)
        second is RotResult.Err -> RotResult.Err(second.error)
        else -> RotResult.Ok(combine((first as RotResult.Ok).value, (second as RotResult.Ok).value))
    }

/**
 * Runs [transform] over every element, collecting successes. The first
 * failure stops the traversal (fail-fast, like a `for` with early return).
 */
public fun <T, R> Iterable<T>.traverseOutcome(transform: (T) -> RotOutcome<R>): RotOutcome<List<R>> {
    val out = mutableListOf<R>()
    for (element in this) {
        when (val result = transform(element)) {
            is RotResult.Ok -> out += result.value
            is RotResult.Err -> return RotResult.Err(result.error)
        }
    }
    return RotResult.Ok(out)
}

/** Collapses a list of outcomes into an outcome of a list (fail-fast). */
public fun <T> List<RotOutcome<T>>.sequenceOutcome(): RotOutcome<List<T>> = traverseOutcome { it }

/**
 * Accumulating validation: unlike fail-fast traversal, a [RotValidator]
 * collects *every* problem so a script (or Studio) can show them all at
 * once — e.g. declaring a replication schema with three bad fields
 * reports all three, not just the first.
 */
public class RotValidator {
    private val errors: MutableList<RotError> = mutableListOf()

    public val isValid: Boolean
        get() = errors.isEmpty()

    public val errorCount: Int
        get() = errors.size

    /** Records [error] when [condition] is false; returns the condition. */
    public fun check(
        condition: Boolean,
        error: RotError,
    ): Boolean {
        if (!condition) errors += error
        return condition
    }

    /** Records an invalid-argument error when [condition] is false. */
    public fun checkArgument(
        condition: Boolean,
        what: String,
        why: String,
    ): Boolean = check(condition, RotError.invalidArgument(what, why))

    /** Folds another outcome in: returns its value, or records its error. */
    public fun <T> absorb(outcome: RotOutcome<T>): T? =
        when (outcome) {
            is RotResult.Ok -> outcome.value
            is RotResult.Err -> {
                errors += outcome.error
                null
            }
        }

    /** All recorded errors, in recording order. */
    public fun errors(): List<RotError> = errors.toList()

    /**
     * Finishes validation: [value] when nothing failed, otherwise one
     * aggregate error whose details list every collected code/message.
     */
    public fun <T> finish(value: T): RotOutcome<T> {
        if (errors.isEmpty()) return RotResult.Ok(value)
        val first = errors.first()
        if (errors.size == 1) return RotResult.Err(first)
        return RotResult.Err(
            RotError(
                "validation.multiple",
                "${errors.size} validation errors; first: ${first.message}",
                mapOf(
                    "count" to RotValue.IntValue(errors.size.toLong()),
                    "errors" to RotValue.ListValue(errors.map { it.toRotValue() }),
                ),
            ),
        )
    }

    /** Finishes with [Unit] as the success value. */
    public fun finish(): RotOutcome<Unit> = finish(Unit)
}

/**
 * Validates that a script value has the declared type name, returning the
 * value or a typed mismatch. `Float` accepts `Int` (the host boundary
 * coercion rule); `Any` accepts everything including null.
 */
public fun checkRotType(
    value: RotValue,
    expected: String,
    where: String,
): RotOutcome<RotValue> {
    val matches =
        expected == "Any" ||
            expected == value.typeName ||
            (expected == "Float" && value is RotValue.IntValue)
    return if (matches) {
        RotResult.Ok(value)
    } else {
        RotResult.Err(RotError.typeMismatch(expected, value.typeName, where))
    }
}

/** Validates a whole argument list against declared type names. */
public fun checkRotTypes(
    values: List<RotValue>,
    expected: List<String>,
    where: String,
): RotOutcome<List<RotValue>> {
    if (values.size != expected.size) {
        return rotErr(
            "validation.arity",
            "$where expects ${expected.size} argument(s), got ${values.size}",
        )
    }
    val validator = RotValidator()
    val checked =
        values.mapIndexed { index, value ->
            validator.absorb(checkRotType(value, expected[index], "$where argument ${index + 1}"))
        }
    return validator.finish(checked.filterNotNull())
}
