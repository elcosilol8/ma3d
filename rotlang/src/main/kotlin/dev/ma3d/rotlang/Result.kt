package dev.ma3d.rotlang

/** A value that may be absent, without using Kotlin nulls in public APIs. */
public sealed interface RotOption<out T> {
    public data class Some<T>(
        public val value: T,
    ) : RotOption<T>

    public data object None : RotOption<Nothing>

    public val isSome: Boolean
        get() = this is Some

    public fun orNull(): T? = (this as? Some)?.value

    public fun <R> map(transform: (T) -> R): RotOption<R> =
        when (this) {
            is Some -> Some(transform(value))
            None -> None
        }

    public fun <R> flatMap(transform: (T) -> RotOption<R>): RotOption<R> =
        when (this) {
            is Some -> transform(value)
            None -> None
        }

    public fun filter(predicate: (T) -> Boolean): RotOption<T> =
        when (this) {
            is Some -> if (predicate(value)) this else None
            None -> None
        }

    public fun <R> fold(
        onNone: () -> R,
        onSome: (T) -> R,
    ): R =
        when (this) {
            is Some -> onSome(value)
            None -> onNone()
        }

    public companion object {
        public fun <T> of(value: T?): RotOption<T> = if (value == null) None else Some(value)

        public fun <T> some(value: T): RotOption<T> = Some(value)

        public fun <T> none(): RotOption<T> = None
    }
}

/** Success or a structured error value; the Rotlang-wide error-as-data shape. */
public sealed interface RotResult<out T, out E> {
    public data class Ok<T>(
        public val value: T,
    ) : RotResult<T, Nothing>

    public data class Err<E>(
        public val error: E,
    ) : RotResult<Nothing, E>

    public val isOk: Boolean
        get() = this is Ok

    public fun valueOrNull(): T? = (this as? Ok)?.value

    public fun errorOrNull(): E? = (this as? Err)?.error

    public fun <R> map(transform: (T) -> R): RotResult<R, E> =
        when (this) {
            is Ok -> Ok(transform(value))
            is Err -> Err(error)
        }

    public fun <F> mapError(transform: (E) -> F): RotResult<T, F> =
        when (this) {
            is Ok -> Ok(value)
            is Err -> Err(transform(error))
        }

    public fun <R> flatMap(transform: (T) -> RotResult<R, @UnsafeVariance E>): RotResult<R, E> =
        when (this) {
            is Ok -> transform(value)
            is Err -> Err(error)
        }

    public fun <R> fold(
        onErr: (E) -> R,
        onOk: (T) -> R,
    ): R =
        when (this) {
            is Ok -> onOk(value)
            is Err -> onErr(error)
        }

    public companion object {
        public fun <T> ok(value: T): RotResult<T, Nothing> = Ok(value)

        public fun <E> err(error: E): RotResult<Nothing, E> = Err(error)

        /** Runs [block], converting a thrown exception into [RotResult.Err]. */
        public fun <T> catching(block: () -> T): RotResult<T, String> =
            try {
                Ok(block())
            } catch (e: Exception) {
                Err(e.message ?: e::class.simpleName ?: "error")
            }
    }
}

/** Value or [fallback] when absent. Extension so `None` needs no bridge cast. */
public fun <T> RotOption<T>.orElse(fallback: () -> T): T =
    when (this) {
        is RotOption.Some -> value
        RotOption.None -> fallback()
    }

/** Value or [fallback] applied to the error. */
public fun <T, E> RotResult<T, E>.orElse(fallback: (E) -> T): T =
    when (this) {
        is RotResult.Ok -> value
        is RotResult.Err -> fallback(error)
    }
