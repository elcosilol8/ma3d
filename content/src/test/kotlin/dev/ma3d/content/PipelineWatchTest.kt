package dev.ma3d.content

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class PipelineWatchTest {
    private fun entry(
        path: String,
        size: Long,
        modified: Long,
        hash: Long = 0L,
    ): FileSnapshotEntry = FileSnapshotEntry(path, size, modified, hash)

    @Test
    public fun snapshotDiffDetectsAddModifyRemove() {
        val before =
            listOf(
                entry("a.png", 100, 1000),
                entry("b.png", 200, 1000),
                entry("c.png", 300, 1000),
            )
        val after =
            listOf(
                entry("a.png", 100, 2000), // touched only: same size+mtime? mtime moved
                entry("b.png", 250, 2000), // modified
                entry("d.png", 400, 2000), // added
            )
        val changes = SnapshotDiffer.diff(before, after, ignorePatterns = emptyList())
        val byPath = changes.associateBy { it.path }
        // a.png: size same but mtime moved and no hash -> modified.
        assertEquals(FileChangeKind.MODIFIED, byPath["a.png"]?.kind)
        assertEquals(FileChangeKind.MODIFIED, byPath["b.png"]?.kind)
        assertEquals(FileChangeKind.REMOVED, byPath["c.png"]?.kind)
        assertEquals(FileChangeKind.ADDED, byPath["d.png"]?.kind)
    }

    @Test
    public fun hashEqualitySuppressesTouch() {
        val before = listOf(entry("a.png", 100, 1000, hash = 42L))
        val after = listOf(entry("a.png", 100, 9999, hash = 42L))
        assertTrue(SnapshotDiffer.diff(before, after, emptyList()).isEmpty())
        val changedHash = listOf(entry("a.png", 100, 9999, hash = 43L))
        assertEquals(1, SnapshotDiffer.diff(before, changedHash, emptyList()).size)
    }

    @Test
    public fun ignoresBuildOutputs() {
        val before = emptyList<FileSnapshotEntry>()
        val after =
            listOf(
                entry("build/output.cooked", 10, 1),
                entry("assets/ground.png", 10, 1),
                entry("assets/.DS_Store", 10, 1),
                entry("src/temp.tmp", 10, 1),
            )
        val changes = SnapshotDiffer.diff(before, after)
        assertEquals(listOf("assets/ground.png"), changes.map { it.path })
    }

    @Test
    public fun globMatching() {
        assertTrue(GlobMatcher.matches("**/*.png", "a/b/c.png"))
        assertTrue(GlobMatcher.matches("assets/*.png", "assets/ground.png"))
        assertFalse(GlobMatcher.matches("assets/*.png", "assets/sub/ground.png"))
        assertTrue(GlobMatcher.matches("build/**", "build/a/b/c.txt"))
        assertTrue(GlobMatcher.matches("*.tmp", "deep/nested/file.tmp"))
        assertTrue(GlobMatcher.matches("a?c.txt", "abc.txt"))
        assertFalse(GlobMatcher.matches("a?c.txt", "a/c.txt"))
        assertFalse(GlobMatcher.matches("**/*.png", "a/b/c.jpg"))
    }

    @Test
    public fun eventCoalescerMergesBursts() {
        val coalescer = EventCoalescer(quietMillis = 250)
        coalescer.offer(WatchEvent("a.png", FileChangeKind.ADDED, 0))
        coalescer.offer(WatchEvent("a.png", FileChangeKind.MODIFIED, 50))
        coalescer.offer(WatchEvent("b.png", FileChangeKind.ADDED, 60))
        coalescer.offer(WatchEvent("b.png", FileChangeKind.REMOVED, 70))
        coalescer.offer(WatchEvent("c.png", FileChangeKind.REMOVED, 80))
        coalescer.offer(WatchEvent("c.png", FileChangeKind.ADDED, 90))
        // Not settled yet.
        assertTrue(coalescer.drainReady(nowMillis = 200).isEmpty())
        val changes = coalescer.drainReady(nowMillis = 400)
        assertEquals(2, changes.size)
        assertEquals(FileChangeKind.ADDED, changes.first { it.path == "a.png" }.kind)
        assertEquals(FileChangeKind.MODIFIED, changes.first { it.path == "c.png" }.kind)
        assertEquals(0, coalescer.pendingCount)
    }

    @Test
    public fun rebuildQueueFromChanges() {
        fun node(
            id: String,
            kind: CookAssetKind,
            dependencies: List<String> = emptyList(),
        ): CookAssetNode = CookAssetNode(id, kind, "x".encodeToByteArray(), dependencies, outputPath = "$id.cooked")
        val graph =
            CookGraph(
                listOf(
                    node("textures/ground.png", CookAssetKind.TEXTURE),
                    node(
                        "materials/ground.ma3dmat",
                        CookAssetKind.MATERIAL,
                        listOf("textures/ground.png"),
                    ),
                    node(
                        "levels/demo.ma3dscene",
                        CookAssetKind.LEVEL,
                        listOf("materials/ground.ma3dmat"),
                    ),
                ),
            )
        val queue = RebuildQueue(graph)
        val (tasks, unmapped) =
            queue.fromChanges(
                listOf(
                    FileChange("textures/ground.png", FileChangeKind.MODIFIED),
                    FileChange("README.md", FileChangeKind.MODIFIED),
                ),
            )
        assertEquals(listOf("README.md"), unmapped)
        assertEquals(3, tasks.size)
        // Level has highest priority, texture the root cause.
        assertEquals("levels/demo.ma3dscene", tasks.first().nodeId)
        assertEquals(
            "source changed",
            tasks.first { it.nodeId == "textures/ground.png" }.reason,
        )
        // Removed texture queues dependents, not itself.
        val (removedTasks, _) =
            queue.fromChanges(
                listOf(FileChange("textures/ground.png", FileChangeKind.REMOVED)),
            )
        assertEquals(
            setOf("materials/ground.ma3dmat", "levels/demo.ma3dscene"),
            removedTasks.map { it.nodeId }.toSet(),
        )
        assertTrue(removedTasks.all { it.reason == "dependency removed" })
    }
}
