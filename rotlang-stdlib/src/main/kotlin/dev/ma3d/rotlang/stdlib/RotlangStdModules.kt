package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostFunctionDoc
import dev.ma3d.rotlang.vm.InMemoryModuleSource
import dev.ma3d.rotlang.vm.ModuleSource

/**
 * Source-level standard library: Rotlang modules a game imports with
 * `import { ok, err } from "std/result"`, complementing the host
 * functions of [RotlangStdlib]. These live in Rotlang itself on
 * purpose: combinators that take closures (result chaining, sequence
 * folds, suspend helpers over channels) cannot be host functions,
 * because a host function cannot invoke a script closure. Writing
 * them in the language also exercises the one-path rule: the same
 * code runs on the VM in development and AOT-compiles for export
 * through `RotlangAot.generateLinked`.
 *
 * Errors are typed data everywhere: results are the same
 * `{ok, value, error}` maps the coroutine intrinsics produce, so
 * `awaitResult` output feeds straight into `std/result` combinators.
 *
 * Wire it into compilation with [moduleSource] (optionally chained
 * over the game's own module source), or read [sources] directly.
 */
public object RotlangStdModules {
    /** Module name -> Rotlang source, in documentation order. */
    public val sources: Map<String, String> by lazy {
        linkedMapOf(
            "std/result" to RESULT_SOURCE,
            "std/seq" to SEQ_SOURCE,
            "std/async" to ASYNC_SOURCE,
        )
    }

    /** Importable module names, sorted. */
    public val names: List<String> = listOf("std/async", "std/result", "std/seq")

    /**
     * Module source serving the std modules, falling through to
     * [fallback] (the game's files) for everything else. Std names
     * win, so a game cannot shadow `std/result` by accident.
     */
    public fun moduleSource(fallback: ModuleSource? = null): ModuleSource {
        val std = InMemoryModuleSource(sources)
        return ModuleSource { name -> std.load(name) ?: fallback?.load(name) }
    }

    /**
     * Documentation catalog for every exported std function, in the
     * same shape as the host catalog ([RotlangStdlib.catalog]) so
     * Studio, the LSP and docs tooling list source-level std next to
     * host functions. Category is the module name.
     */
    @Suppress("LongMethod") // documentation data table
    public fun catalog(): List<HostFunctionDoc> =
        listOf(
            doc("std/result", "ok", "Wraps a value in a success result", "ok(value) -> Result"),
            doc("std/result", "err", "Wraps an error in a failure result", "err(error) -> Result"),
            doc("std/result", "isOk", "True when the result succeeded", "isOk(result) -> Bool"),
            doc("std/result", "isErr", "True when the result failed", "isErr(result) -> Bool"),
            doc(
                "std/result",
                "valueOr",
                "Result value, or the fallback on failure",
                "valueOr(result, fallback)",
            ),
            doc(
                "std/result",
                "errorOr",
                "Result error, or the fallback on success",
                "errorOr(result, fallback)",
            ),
            doc(
                "std/result",
                "mapResult",
                "Transforms the value of an ok result",
                "mapResult(result) { transform }",
            ),
            doc(
                "std/result",
                "mapError",
                "Transforms the error of a failed result",
                "mapError(result) { transform }",
            ),
            doc(
                "std/result",
                "andThen",
                "Chains a result-returning step",
                "andThen(result) { step }",
            ),
            doc(
                "std/result",
                "orElse",
                "Recovers from an error with a result-returning step",
                "orElse(result) { recover }",
            ),
            doc(
                "std/result",
                "catching",
                "Runs a block, capturing a throw as a typed error",
                "catching { block } -> Result",
            ),
            doc(
                "std/result",
                "firstOk",
                "First ok result, or the last error",
                "firstOk(results) -> Result",
            ),
            doc(
                "std/result",
                "collectResults",
                "All values as one ok, or the first error",
                "collectResults(results) -> Result",
            ),
            doc(
                "std/result",
                "partitionResults",
                "Splits results into values and errors",
                "partitionResults(results) -> {values, errors}",
            ),
            doc("std/seq", "fold", "Folds a list with an accumulator", "fold(list, initial) { acc, item -> }"),
            doc("std/seq", "scan", "Fold keeping every intermediate", "scan(list, initial) { acc, item -> }"),
            doc("std/seq", "countWhere", "Counts items matching a predicate", "countWhere(list) { predicate }"),
            doc(
                "std/seq",
                "firstWhere",
                "First matching item or the fallback",
                "firstWhere(list, predicate, fallback)",
            ),
            doc(
                "std/seq",
                "lastWhere",
                "Last matching item or the fallback",
                "lastWhere(list, predicate, fallback)",
            ),
            doc("std/seq", "sumBy", "Sums a numeric selector over a list", "sumBy(list) { selector }"),
            doc(
                "std/seq",
                "maxByOr",
                "Item with the greatest key, or the fallback",
                "maxByOr(list, selector, fallback)",
            ),
            doc(
                "std/seq",
                "minByOr",
                "Item with the smallest key, or the fallback",
                "minByOr(list, selector, fallback)",
            ),
            doc("std/seq", "zipWith", "Pairs two lists element-wise", "zipWith(left, right) { a, b -> }"),
            doc("std/seq", "windows", "Overlapping windows of a size", "windows(list, size)"),
            doc("std/seq", "chunked", "Consecutive chunks of a size", "chunked(list, size)"),
            doc(
                "std/seq",
                "distinctBy",
                "First occurrence of each key wins",
                "distinctBy(list) { selector }",
            ),
            doc(
                "std/seq",
                "groupBy",
                "Groups items by string-rendered key",
                "groupBy(list) { selector } -> Map",
            ),
            doc(
                "std/seq",
                "partition",
                "Splits by predicate into matching and rest",
                "partition(list) { predicate }",
            ),
            doc("std/seq", "flatMap", "Maps then flattens one level", "flatMap(list) { transform }"),
            doc(
                "std/async",
                "afterTicks",
                "Waits ticks, then runs a suspend block",
                "suspend afterTicks(ticks, block)",
            ),
            doc(
                "std/async",
                "retryTimes",
                "Retries a suspend block with tick backoff",
                "suspend retryTimes(times, backoffTicks, block) -> Result",
            ),
            doc(
                "std/async",
                "timeoutResult",
                "withTimeout as a typed result",
                "suspend timeoutResult(ticks, block) -> Result",
            ),
            doc(
                "std/async",
                "awaitAllResults",
                "Awaits tasks as results, in order",
                "suspend awaitAllResults(tasks)",
            ),
            doc(
                "std/async",
                "sendAll",
                "Sends every value, then closes the channel",
                "suspend sendAll(channel, values)",
            ),
            doc(
                "std/async",
                "receiveAll",
                "Receives until the channel closes",
                "suspend receiveAll(channel)",
            ),
            doc(
                "std/async",
                "repeatEvery",
                "Runs a suspend block every period until false",
                "suspend repeatEvery(periodTicks, block)",
            ),
            doc(
                "std/async",
                "race",
                "First of two suspend blocks wins; loser cancelled",
                "suspend race(left, right) -> Result",
            ),
        )

    private fun doc(
        module: String,
        name: String,
        summary: String,
        signature: String,
    ): HostFunctionDoc = HostFunctionDoc(name, module, summary, signature)

    private val RESULT_SOURCE: String =
        """
        // std/result: typed results as data, never exceptions.
        // A result is {ok: Bool, value: Any, error: Any}; the same
        // shape awaitResult and the host result* helpers produce.

        export fun ok(value) {
            return {ok: true, value: value, error: null}
        }

        export fun err(error) {
            return {ok: false, value: null, error: error}
        }

        export fun isOk(result) {
            return result.ok == true
        }

        export fun isErr(result) {
            return result.ok != true
        }

        export fun valueOr(result, fallback) {
            if (result.ok == true) { return result.value }
            return fallback
        }

        export fun errorOr(result, fallback) {
            if (result.ok == true) { return fallback }
            return result.error
        }

        // Transforms the value of an ok result; errors pass through.
        export fun mapResult(result, transform) {
            if (result.ok == true) { return ok(transform(result.value)) }
            return result
        }

        // Transforms the error of a failed result; ok passes through.
        export fun mapError(result, transform) {
            if (result.ok == true) { return result }
            return err(transform(result.error))
        }

        // Chains a result-returning step: the flatMap of results.
        export fun andThen(result, step) {
            if (result.ok == true) { return step(result.value) }
            return result
        }

        // Recovers from an error with a result-returning step.
        export fun orElse(result, recover) {
            if (result.ok == true) { return result }
            return recover(result.error)
        }

        // Runs block, capturing a throw as a typed error result.
        export fun catching(block) {
            try {
                return ok(block())
            } catch (thrown) {
                return err(thrown)
            }
        }

        // First ok wins; when all fail, the last error is returned.
        export fun firstOk(results) {
            var last = err({kind: "Empty", message: "firstOk of no results"})
            for (result in results) {
                if (result.ok == true) { return result }
                last = result
            }
            return last
        }

        // All-or-nothing: ok of every value, or the first error.
        export fun collectResults(results) {
            var values = []
            for (result in results) {
                if (result.ok != true) { return result }
                values = values + [result.value]
            }
            return ok(values)
        }

        // Splits results into {values: [...], errors: [...]}.
        export fun partitionResults(results) {
            var values = []
            var errors = []
            for (result in results) {
                if (result.ok == true) {
                    values = values + [result.value]
                } else {
                    errors = errors + [result.error]
                }
            }
            return {values: values, errors: errors}
        }
        """.trimIndent()

    private val SEQ_SOURCE: String =
        """
        // std/seq: sequence combinators over lists with closures.
        // Every function is pure: inputs are never mutated, results
        // are fresh lists, matching Rotlang value semantics.

        export fun fold(list, initial, combine) {
            var acc = initial
            for (item in list) {
                acc = combine(acc, item)
            }
            return acc
        }

        // Like fold, keeping every intermediate accumulator.
        export fun scan(list, initial, combine) {
            var acc = initial
            var out = [acc]
            for (item in list) {
                acc = combine(acc, item)
                out = out + [acc]
            }
            return out
        }

        export fun countWhere(list, predicate) {
            var count = 0
            for (item in list) {
                if (predicate(item)) { count += 1 }
            }
            return count
        }

        export fun firstWhere(list, predicate, fallback) {
            for (item in list) {
                if (predicate(item)) { return item }
            }
            return fallback
        }

        export fun lastWhere(list, predicate, fallback) {
            var found = fallback
            for (item in list) {
                if (predicate(item)) { found = item }
            }
            return found
        }

        export fun sumBy(list, selector) {
            var total = 0
            for (item in list) {
                total += selector(item)
            }
            return total
        }

        export fun maxByOr(list, selector, fallback) {
            var best = fallback
            var bestKey = null
            for (item in list) {
                val key = selector(item)
                if (bestKey == null || key > bestKey) {
                    best = item
                    bestKey = key
                }
            }
            return best
        }

        export fun minByOr(list, selector, fallback) {
            var best = fallback
            var bestKey = null
            for (item in list) {
                val key = selector(item)
                if (bestKey == null || key < bestKey) {
                    best = item
                    bestKey = key
                }
            }
            return best
        }

        // Pairs two lists element-wise until the shorter one ends.
        export fun zipWith(left, right, combine) {
            var out = []
            var index = 0
            while (index < len(left) && index < len(right)) {
                out = out + [combine(left[index], right[index])]
                index += 1
            }
            return out
        }

        // Overlapping windows of the given size, in order.
        export fun windows(list, size) {
            var out = []
            if (size <= 0) { return out }
            var start = 0
            while (start + size <= len(list)) {
                var window = []
                var offset = 0
                while (offset < size) {
                    window = window + [list[start + offset]]
                    offset += 1
                }
                out = out + [window]
                start += 1
            }
            return out
        }

        // Consecutive chunks of the given size; the last may be short.
        export fun chunked(list, size) {
            var out = []
            if (size <= 0) { return out }
            var start = 0
            while (start < len(list)) {
                var chunk = []
                var offset = 0
                while (offset < size && start + offset < len(list)) {
                    chunk = chunk + [list[start + offset]]
                    offset += 1
                }
                out = out + [chunk]
                start += size
            }
            return out
        }

        // First occurrence of each key wins, order preserved.
        export fun distinctBy(list, selector) {
            var seen = []
            var out = []
            for (item in list) {
                val key = selector(item)
                var known = false
                for (previous in seen) {
                    if (previous == key) { known = true }
                }
                if (!known) {
                    seen = seen + [key]
                    out = out + [item]
                }
            }
            return out
        }

        // Groups items by key into a map of lists, order preserved
        // inside each group. Map keys are strings, so the selector
        // result is rendered with str() (groupBy(xs) { len(it) }
        // groups under "3", "4", ...).
        export fun groupBy(list, selector) {
            var groups = {}
            for (item in list) {
                val key = str(selector(item))
                if (hasKey(groups, key)) {
                    groups[key] = groups[key] + [item]
                } else {
                    groups[key] = [item]
                }
            }
            return groups
        }

        // Splits into {matching: [...], rest: [...]} by predicate.
        export fun partition(list, predicate) {
            var matching = []
            var rest = []
            for (item in list) {
                if (predicate(item)) {
                    matching = matching + [item]
                } else {
                    rest = rest + [item]
                }
            }
            return {matching: matching, rest: rest}
        }

        // Maps then flattens one level: each item becomes a list.
        export fun flatMap(list, transform) {
            var out = []
            for (item in list) {
                for (inner in transform(item)) {
                    out = out + [inner]
                }
            }
            return out
        }
        """.trimIndent()

    private val ASYNC_SOURCE: String =
        """
        // std/async: suspend helpers over the deterministic scheduler.
        // Time is ticks, never wall clock, so games and replays stay
        // deterministic. Errors are typed result maps.

        import { ok, err } from "std/result"

        // Waits ticks, then runs the suspend block, returning its value.
        export suspend fun afterTicks(ticks, block) {
            delayTicks(ticks)
            return block()
        }

        // Runs block, retrying failures with a fixed tick backoff.
        // Returns the result map of the final attempt.
        export suspend fun retryTimes(times, backoffTicks, block) {
            var attempt = 0
            var lastError: Any = {kind: "Retry", message: "no attempts"}
            while (attempt < times) {
                try {
                    return ok(block())
                } catch (thrown) {
                    lastError = thrown
                    attempt += 1
                    if (attempt < times) { delayTicks(backoffTicks) }
                }
            }
            return err(lastError)
        }

        // withTimeout as a result: timeout is data, not a null.
        export suspend fun timeoutResult(ticks, block) {
            val value = withTimeout(ticks) { block() }
            if (value == null) {
                return err({kind: "Timeout", message: "timed out after " + str(ticks) + " ticks"})
            }
            return ok(value)
        }

        // Awaits every task as a result, preserving input order.
        export suspend fun awaitAllResults(tasks) {
            var results = []
            for (task in tasks) {
                results = results + [awaitResult(task)]
            }
            return results
        }

        // Sends every value, then closes the channel.
        export suspend fun sendAll(channelId, values) {
            for (value in values) {
                send(channelId, value)
            }
            closeChannel(channelId)
        }

        // Receives until the channel closes; returns every value.
        export suspend fun receiveAll(channelId) {
            var values = []
            var open = true
            while (open) {
                try {
                    values = values + [receive(channelId)]
                } catch (thrown) {
                    if (thrown.kind == "ChannelClosed") {
                        open = false
                    } else {
                        throw thrown
                    }
                }
            }
            return values
        }

        // Runs block every periodTicks until it returns false.
        // Returns how many times it ran.
        export suspend fun repeatEvery(periodTicks, block) {
            var runs = 0
            var keepGoing = true
            while (keepGoing) {
                delayTicks(periodTicks)
                runs += 1
                keepGoing = block() == true
            }
            return runs
        }

        // Races two suspend blocks: first to finish wins as a result,
        // the loser is cancelled. Ties go to the left block.
        export suspend fun race(left, right) {
            val leftTask = async { left() }
            val rightTask = async { right() }
            var winner = -1
            while (winner == -1) {
                if (taskState(leftTask) == "completed" || taskState(leftTask) == "failed" || taskState(leftTask) == "cancelled") {
                    winner = leftTask
                } else if (taskState(rightTask) == "completed" || taskState(rightTask) == "failed" || taskState(rightTask) == "cancelled") {
                    winner = rightTask
                } else {
                    // Poll once per tick: yieldNow would spin at the
                    // same tick and starve the racers' timers.
                    delayTicks(1)
                }
            }
            if (winner == leftTask) {
                cancelTask(rightTask)
            } else {
                cancelTask(leftTask)
            }
            return awaitResult(winner)
        }
        """.trimIndent()
}
