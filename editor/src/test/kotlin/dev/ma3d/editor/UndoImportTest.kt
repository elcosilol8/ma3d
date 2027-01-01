package dev.ma3d.editor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class UndoImportTest {
    @Test
    public fun coalescingDragIsOneUndoStep() {
        var position = 0f
        val history = DeepUndoHistory(coalesceWindowMillis = 800)
        for (step in 1..10) {
            history.execute(
                ValueChangeCommand(
                    label = "move node",
                    coalesceKey = "move:player",
                    getter = { position },
                    setter = { position = it },
                    newValue = step.toFloat(),
                ),
                nowMillis = step * 50L,
            )
        }
        assertEquals(10f, position)
        assertEquals(1, history.undoDepth)
        assertEquals("move node", history.undo())
        assertEquals(0f, position)
        assertEquals("move node", history.redo())
        assertEquals(10f, position)
        // A later edit after the window is a new step.
        history.execute(
            ValueChangeCommand("move node", "move:player", { position }, { position = it }, 20f),
            nowMillis = 10_000,
        )
        assertEquals(2, history.undoDepth)
    }

    @Test
    public fun groupsTransactionsAndRollback() {
        val state = mutableListOf<String>()

        fun addCommand(item: String): EditorCommand =
            object : EditorCommand {
                override val label: String = "add $item"

                override fun execute() {
                    state.add(item)
                }

                override fun undo() {
                    state.remove(item)
                }
            }
        val history = DeepUndoHistory()
        history.transaction("import stuff", nowMillis = 0) {
            history.execute(addCommand("a"), 0)
            history.execute(addCommand("b"), 0)
        }
        assertEquals(listOf("a", "b"), state)
        assertEquals(1, history.undoDepth)
        history.undo()
        assertTrue(state.isEmpty())
        history.redo()
        assertEquals(listOf("a", "b"), state)

        assertFailsWith<IllegalStateException> {
            history.transaction("broken", nowMillis = 1) {
                history.execute(addCommand("c"), 1)
                throw IllegalStateException("boom")
            }
        }
        assertEquals(listOf("a", "b"), state, "failed transaction rolls back")
        assertEquals(1, history.undoDepth)
    }

    @Test
    public fun memoryBudgetCompactsToCheckpoint() {
        var value = 0
        val history = DeepUndoHistory(maxHistoryBytes = 2_000, maxEntries = 10)
        for (step in 1..40) {
            val captured = step
            history.execute(
                object : EditorCommand {
                    override val label: String = "set $captured"

                    override fun execute() {
                        value = captured
                    }

                    override fun undo() {
                        value = captured - 1
                    }
                },
                nowMillis = step.toLong(),
                estimatedBytes = 500,
            )
        }
        assertTrue(history.retainedBytes <= 2_500, "retained ${history.retainedBytes}")
        assertTrue(history.historyEntries().any { it.isCheckpoint })
        // Undo works until the checkpoint, then stops honestly.
        var undone = 0
        while (history.undo() != null) {
            undone++
        }
        assertTrue(undone in 1..10)
        assertNull(history.nextUndoLabel())
    }

    @Test
    public fun macroRecordingAndReplay() {
        val state = mutableListOf<String>()
        val recorder = MacroRecorder()
        recorder.startRecording("setup")
        recorder.record("add hero") {
            object : EditorCommand {
                override val label: String = "add hero"

                override fun execute() {
                    state.add("hero")
                }

                override fun undo() {
                    state.remove("hero")
                }
            }
        }
        assertEquals(listOf("add hero"), recorder.stopRecording())
        val history = DeepUndoHistory()
        assertEquals(1, recorder.replay(history, nowMillis = 0))
        assertEquals(listOf("hero"), state)
        history.undo()
        assertTrue(state.isEmpty(), "macro replays as one undoable group")
    }

    @Test
    public fun selectiveUndoRespectsDependencies() {
        val state = mutableMapOf<String, String>()

        fun setCommand(
            key: String,
            value: String,
        ): EditorCommand =
            object : EditorCommand {
                override val label: String = "set $key"
                private var previous: String? = null

                override fun execute() {
                    previous = state[key]
                    state[key] = value
                }

                override fun undo() {
                    val old = previous
                    if (old == null) state.remove(key) else state[key] = old
                }
            }
        val selective = SelectiveUndo(DeepUndoHistory())
        selective.execute(setCommand("a", "1"), setOf("node:a"), 0)
        selective.execute(setCommand("b", "2"), setOf("node:b"), 1)
        selective.execute(setCommand("a", "3"), setOf("node:a"), 2)
        assertTrue(selective.canSelectivelyUndo(1), "b is independent")
        assertTrue(!selective.canSelectivelyUndo(0), "a was touched later")
        assertEquals(listOf(2), selective.conflictingLaterIndices(0))
        assertEquals("set b", selective.selectivelyUndo(1))
        assertEquals(mapOf("a" to "3"), state)
    }

    @Test
    public fun importPlannerIncrementalAndOrdered() {
        val clean =
            SourceAsset(
                path = "textures/hero.png",
                kind = AssetKind.TEXTURE,
                contentHash = "h1",
                sizeBytes = 100,
            )
        val cleanImported = clean.copy(lastImportedFingerprint = clean.currentFingerprint())
        val dirtyMesh =
            SourceAsset(
                path = "meshes/hero.gltf",
                kind = AssetKind.MESH,
                contentHash = "h2",
                sizeBytes = 200,
                dependencies = listOf("textures/hero.png"),
            )
        val scene =
            SourceAsset(
                path = "scenes/arena.ma3dscene",
                kind = AssetKind.SCENE,
                contentHash = "h3",
                sizeBytes = 50,
                dependencies = listOf("meshes/hero.gltf"),
                lastImportedFingerprint = "old",
            )
        val plan = ImportPlanner.plan(listOf(scene, dirtyMesh, cleanImported))
        assertEquals(listOf("meshes/hero.gltf", "scenes/arena.ma3dscene"), plan.map { it.path })
        assertEquals(listOf("textures/hero.png"), ImportPlanner.upToDate(listOf(scene, dirtyMesh, cleanImported)))
        // Changing settings dirties the asset.
        val retuned = cleanImported.copy(settings = ImportPresets.preset("mobile"))
        assertTrue(retuned.isDirty)
        // Missing dependencies reported.
        val orphan = dirtyMesh.copy(dependencies = listOf("textures/missing.png"))
        assertEquals(
            listOf("meshes/hero.gltf" to "textures/missing.png"),
            ImportPlanner.missingDependencies(listOf(orphan)),
        )
        // Cycle rejected.
        val a = SourceAsset("a.png", AssetKind.TEXTURE, "h", 1, dependencies = listOf("b.png"))
        val b = SourceAsset("b.png", AssetKind.TEXTURE, "h", 1, dependencies = listOf("a.png"))
        assertFailsWith<IllegalArgumentException> { ImportPlanner.plan(listOf(a, b)) }
    }

    @Test
    public fun importValidationAndRunModel() {
        val normalMap =
            SourceAsset(
                path = "textures/rock_normal.png",
                kind = AssetKind.TEXTURE,
                contentHash = "h",
                sizeBytes = 10,
            )
        val issues = ImportValidation.validate(normalMap, textureWidth = 1000, textureHeight = 1000)
        assertTrue(issues.any { it.problem.contains("normal map") })
        assertTrue(issues.any { it.problem.contains("non-power-of-two") })
        val fixed = normalMap.copy(settings = ImportPresets.forNormalMap(normalMap.settings))
        assertTrue(ImportValidation.validate(fixed).none { it.problem.contains("normal map") })

        val steps =
            listOf(
                ImportStep("a.png", "dirty", 10),
                ImportStep("b.gltf", "dirty", 10),
                ImportStep("c.ma3dscene", "dirty", 10),
            )
        val run = ImportRunModel(steps)
        run.startJob("a.png")
        run.reportProgress("a.png", 0.5f)
        assertTrue(run.overallProgress in 0.1f..0.3f)
        run.failJob("a.png", "corrupt PNG")
        val assets =
            listOf(
                SourceAsset("a.png", AssetKind.TEXTURE, "h", 1),
                SourceAsset("b.gltf", AssetKind.MESH, "h", 1, dependencies = listOf("a.png")),
                SourceAsset("c.ma3dscene", AssetKind.SCENE, "h", 1, dependencies = listOf("b.gltf")),
            )
        val skipped = run.skipDependentsOf("a.png", assets)
        assertEquals(setOf("b.gltf", "c.ma3dscene"), skipped.toSet())
        assertTrue(run.isFinished)
        assertTrue(run.hasFailures)
        assertTrue(run.summary().contains("failed 1"))
    }

    @Test
    public fun importPresetsAndEstimates() {
        assertEquals(AssetKind.TEXTURE, AssetKind.fromExtension("a/b.PNG"))
        assertEquals(AssetKind.MESH, AssetKind.fromExtension("hero.glb"))
        assertEquals(AssetKind.UNKNOWN, AssetKind.fromExtension("notes.xyz"))
        val mobile = ImportPresets.preset("mobile")
        assertEquals(TextureCompression.ASTC, mobile.texture.compression)
        assertTrue(mobile.fingerprint() != ImportPresets.preset("default").fingerprint())
        val estimate = mobile.texture.estimatedCookedBytes(4096, 4096)
        assertTrue(estimate < 4096L * 4096L, "compressed+capped estimate $estimate")
        assertTrue(ImportPresets.preset("default").audio.shouldStream(120.0))
        assertEquals("ui", ImportPresets.suggestFor("ui/icons/play.png"))
    }
}
