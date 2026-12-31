package dev.ma3d.core

import kotlin.test.Test
import kotlin.test.assertEquals

public class JobsTest {
    @Test
    public fun parallelMapPreservesInputOrder() {
        val items = (0 until 200).toList()
        val expected = items.map { it * it }
        repeat(5) {
            assertEquals(expected, Jobs.parallelMap(items, parallelism = 4) { it * it })
        }
        assertEquals(expected, Jobs.parallelMap(items, parallelism = 1) { it * it })
    }

    @Test
    public fun parallelAllMergesInTaskOrder() {
        val results = Jobs.parallelAll(parallelism = 3, tasks = listOf({ "a" }, { "b" }, { "c" }))
        assertEquals(listOf("a", "b", "c"), results)
    }
}
