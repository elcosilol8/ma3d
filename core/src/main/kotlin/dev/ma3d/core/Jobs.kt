package dev.ma3d.core

import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Deterministic job execution: work may run in parallel, but results are
 * merged strictly in input order, so output never depends on thread timing.
 */
public object Jobs {
    /**
     * Maps [items] with up to [parallelism] threads. The returned list is in
     * input order regardless of completion order. Exceptions propagate from
     * the earliest failing item in input order.
     */
    public fun <T, R> parallelMap(
        items: List<T>,
        parallelism: Int,
        transform: (T) -> R,
    ): List<R> {
        require(parallelism >= 1) { "parallelism must be >= 1" }
        if (parallelism == 1 || items.size <= 1) return items.map(transform)
        val pool = Executors.newFixedThreadPool(parallelism)
        try {
            val futures: List<Future<R>> =
                items.map { item ->
                    pool.submit<R> { transform(item) }
                }
            return futures.map { it.get() }
        } finally {
            pool.shutdown()
        }
    }

    /**
     * Runs [tasks] in parallel and returns results in task order. This is the
     * deterministic merge point systems use at frame boundaries.
     */
    public fun <R> parallelAll(
        parallelism: Int,
        tasks: List<() -> R>,
    ): List<R> = parallelMap(tasks, parallelism) { it() }
}
