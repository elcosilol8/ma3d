package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostResult
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.vm.LoadResult
import dev.ma3d.rotlang.vm.ScriptModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Persistent collections: structural sharing must never mutate an older
 * version (snapshots/rollback), across trie and HAMT growth boundaries.
 */
public class PersistentCollectionsTest {
    @Test
    public fun vectorPushPopAssocAcrossBoundaries() {
        var vector = PersistentVector.empty<Int>()
        val snapshots = mutableMapOf<Int, PersistentVector<Int>>()
        for (value in 0 until 5000) {
            vector = vector.push(value)
            if (value + 1 in setOf(1, 31, 32, 33, 63, 64, 65, 1024, 1025, 5000)) {
                snapshots[value + 1] = vector
            }
        }
        assertEquals(5000, vector.size)
        assertEquals((0 until 5000).toList(), vector.toList())
        for ((size, snapshot) in snapshots) {
            assertEquals(size, snapshot.size)
            assertEquals((0 until size).toList(), snapshot.toList())
        }
        // Assoc does not touch the previous version.
        val changed = vector.assoc(2500, -1)
        assertEquals(2500, vector[2500])
        assertEquals(-1, changed[2500])
        assertEquals(vector.toList().toMutableList().also { it[2500] = -1 }, changed.toList())
        // Pop all the way down, checking every boundary size.
        var shrinking = vector
        for (size in 5000 downTo 1) {
            assertEquals(size, shrinking.size)
            assertEquals(size - 1, shrinking.lastOrNull())
            shrinking = shrinking.pop()
        }
        assertTrue(shrinking.isEmpty)
        assertEquals(5000, vector.size)
    }

    @Test
    public fun vectorNullElementsAndDerivedOps() {
        val vector = PersistentVector.of<String?>(listOf("a", null, "c"))
        assertEquals(listOf("a", null, "c"), vector.toList())
        assertNull(vector[1])
        val big = PersistentVector.of((0 until 100).map { if (it % 3 == 0) null else it })
        var popped = big
        repeat(99) { popped = popped.pop() }
        assertEquals(listOf(null), popped.toList())
        assertEquals(100, big.size)

        val numbers = PersistentVector.of(1, 2, 3, 4)
        assertEquals(listOf(2, 4, 6, 8), numbers.map { it * 2 }.toList())
        assertEquals(listOf(2, 4), numbers.filter { it % 2 == 0 }.toList())
        assertEquals(10, numbers.fold(0) { acc, value -> acc + value })
        assertEquals(listOf(1, 9, 2, 3, 4), numbers.insert(1, 9).toList())
        assertEquals(listOf(1, 3, 4), numbers.removeAt(1).toList())
        assertEquals(listOf(2, 3), numbers.slice(1, 3).toList())
        assertEquals(2, numbers.indexOf(3))
        assertTrue(3 in numbers)
        assertFalse(9 in numbers)
        assertEquals(numbers, PersistentVector.of(listOf(1, 2, 3, 4)))
        assertEquals(numbers.hashCode(), PersistentVector.of(listOf(1, 2, 3, 4)).hashCode())
    }

    @Test
    public fun mapPutRemoveMergeAndPersistence() {
        var map = PersistentMap.empty<String, Int>()
        val versions = mutableListOf<PersistentMap<String, Int>>()
        for (index in 0 until 2000) {
            map = map.put("key$index", index)
            if (index % 500 == 0) versions += map
        }
        assertEquals(2000, map.size)
        for (index in 0 until 2000) {
            assertEquals(index, map["key$index"])
            assertTrue("key$index" in map)
        }
        assertNull(map["missing"])
        assertEquals(-1, map.getOrDefault("missing", -1))
        // Older versions are untouched.
        assertEquals(1, versions[0].size)
        assertEquals(501, versions[1].size)
        assertNull(versions[0]["key1999"])
        // Overwrite + remove produce new versions only.
        val overwritten = map.put("key7", -7)
        assertEquals(7, map["key7"])
        assertEquals(-7, overwritten["key7"])
        assertEquals(2000, overwritten.size)
        val removed = overwritten.remove("key7").remove("missing")
        assertEquals(1999, removed.size)
        assertNull(removed["key7"])
        assertEquals(-7, overwritten["key7"])
        // Merge: other wins.
        val merged = map.merge(PersistentMap.of(listOf("key1" to -1, "extra" to 99)))
        assertEquals(-1, merged["key1"])
        assertEquals(99, merged["extra"])
        assertEquals(2001, merged.size)
        assertEquals(merged.toMap()["extra"], 99)
        assertEquals(
            listOf("a" to 1, "b" to 2),
            PersistentMap.of(listOf("b" to 2, "a" to 1)).entriesSorted(),
        )
    }

    @Test
    public fun mapHashCollisions() {
        // Keys with identical hashCode force collision leaves.
        data class Colliding(
            val id: Int,
        ) {
            override fun hashCode(): Int = 42
        }
        var map = PersistentMap.empty<Colliding, String>()
        for (index in 0 until 50) map = map.put(Colliding(index), "v$index")
        assertEquals(50, map.size)
        for (index in 0 until 50) assertEquals("v$index", map[Colliding(index)])
        val removed = map.remove(Colliding(25))
        assertEquals(49, removed.size)
        assertNull(removed[Colliding(25)])
        assertEquals("v25", map[Colliding(25)])
    }

    @Test
    public fun setAlgebra() {
        val a = PersistentSet.of(listOf(1, 2, 3, 4))
        val b = PersistentSet.of(listOf(3, 4, 5))
        assertEquals(setOf(1, 2, 3, 4, 5), a.union(b).toList().toSet())
        assertEquals(setOf(3, 4), a.intersect(b).toList().toSet())
        assertEquals(setOf(1, 2), a.difference(b).toList().toSet())
        assertEquals(4, a.size)
        assertTrue(2 in a)
        assertEquals(setOf(1, 3, 4), a.remove(2).toList().toSet())
        assertEquals(setOf(1, 2, 3, 4), a.toList().toSet())
        assertEquals(a, PersistentSet.of(listOf(4, 3, 2, 1)))
    }

    @Test
    public fun scriptHandlesKeepSnapshots() {
        val registry = HostRegistry().also { RotlangStdlib.registerAll(it) }

        fun call(
            name: String,
            vararg args: RotValue,
        ): RotValue {
            val result = registry.call(name, args.toList())
            assertTrue(result is HostResult.Ok, "$name failed: $result")
            return (result as HostResult.Ok).value
        }
        val empty = call("pvecNew")
        val one = call("pvecPush", empty, RotValue.IntValue(10))
        val two = call("pvecPush", one, RotValue.IntValue(20))
        assertEquals(RotValue.IntValue(0), call("pvecSize", empty))
        assertEquals(RotValue.IntValue(1), call("pvecSize", one))
        assertEquals(
            RotValue.ListValue(listOf(RotValue.IntValue(10), RotValue.IntValue(20))),
            call("pvecToList", two),
        )
        assertEquals(RotValue.IntValue(10), call("pvecGet", two, RotValue.IntValue(0)))

        val map0 = call("pmapNew")
        val map1 = call("pmapPut", map0, RotValue.StringValue("hp"), RotValue.IntValue(30))
        val map2 = call("pmapPut", map1, RotValue.StringValue("hp"), RotValue.IntValue(12))
        assertEquals(RotValue.IntValue(30), call("pmapGet", map1, RotValue.StringValue("hp")))
        assertEquals(RotValue.IntValue(12), call("pmapGet", map2, RotValue.StringValue("hp")))
        assertEquals(RotValue.BoolValue(false), call("pmapHas", map0, RotValue.StringValue("hp")))
        assertEquals(RotValue.IntValue(1), call("pmapSize", map2))
    }

    @Test
    public fun rotExamplePatrolWithSnapshotRollback() {
        // End-to-end .rot example: structured concurrency for a patrol
        // behaviour plus persistent snapshots for rollback.
        val registry = HostRegistry().also { RotlangStdlib.registerAll(it) }
        val module = ScriptModule(registry)
        val source =
            """
            var log: List<String> = []
            var history = pvecNew()
            suspend fun patrol() {
                log = log + ["start"]
                history = pvecPush(history, "start")
                delayTicks(2)
                log = log + ["waypoint"]
                history = pvecPush(history, "waypoint")
                delayTicks(2)
                log = log + ["done"]
            }
            fun main() {
                launch { patrol() }
            }
            """.trimIndent()
        val load = module.load(source)
        assertTrue(load is LoadResult.Ok, "load failed: $load")
        module.call("main")
        val scheduler = module.coroutines!!
        scheduler.advance(0)
        val snapshotAfterStart = module.global("history")
        scheduler.runUntilIdle()
        val log =
            (module.global("log") as RotValue.ListValue)
                .values
                .map { (it as RotValue.StringValue).value }
        assertEquals(listOf("start", "waypoint", "done"), log)
        // The snapshot taken after "start" still holds one entry even
        // though history advanced: rollback is just keeping the handle.
        val snapshotSize = registry.call("pvecSize", listOf(snapshotAfterStart!!))
        assertEquals(
            RotValue.IntValue(1),
            (snapshotSize as HostResult.Ok).value,
        )
        val historySize = registry.call("pvecSize", listOf(module.global("history")!!))
        assertEquals(RotValue.IntValue(2), (historySize as HostResult.Ok).value)
    }
}
