package dev.ma3d.sample.puzzle

import dev.ma3d.math.Vec2
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The 2D flagship: twelve-level campaign, tilemap/sprite/lighting draw
 * list, HUD DSL + Rotlang menus, save v2 with migration, achievements,
 * level validation, replay/ghost determinism.
 */
public class PuzzleFlagshipTest {
    @Test
    public fun campaignCompletesDeterministically() {
        val first = runCampaign(seed = 42L)
        val second = runCampaign(seed = 42L)
        assertEquals(first.stateHash, second.stateHash)
        assertTrue(
            first.allCompleted,
            "incomplete: " +
                first.levels
                    .filter { !it.completed }
                    .map { "${it.levelName} ticks=${it.ticks} deaths=${it.deaths}" },
        )
        assertEquals(PuzzleCampaign.levelCount(), first.levels.size)
        assertTrue(first.totalStars > 0)
        assertEquals(PuzzleCampaign.totalStarsAvailable(), first.starsAvailable)
    }

    @Test
    public fun everyCampaignLevelValidates() {
        val reports = PuzzleLevelValidator.validateCampaign()
        for (report in reports) {
            assertTrue(report.isValid, report.summary())
        }
    }

    @Test
    public fun validatorCatchesSoftLocks() {
        val keyBehindDoor =
            LevelDef(
                name = "soft-lock",
                parTicks = 600,
                rows =
                    listOf(
                        "........D.....",
                        "........D.....",
                        "........D.....",
                        "..P.....D.K.G.",
                        "##############",
                    ),
            )
        val report = PuzzleLevelValidator.validate(keyBehindDoor)
        assertFalse(report.isValid, report.summary())

        val noGoal =
            LevelDef(
                name = "no-goal",
                parTicks = 600,
                rows =
                    listOf(
                        "..........",
                        "..P.......",
                        "##########",
                    ),
            )
        assertFalse(PuzzleLevelValidator.validate(noGoal).isValid)
    }

    @Test
    public fun rendererBuildsLayeredDrawList() {
        val campaignLevel = PuzzleCampaign.LEVELS[4] // First Dark (cavern)
        val level = PuzzleLevel(campaignLevel.definition, seed = 5L)
        repeat(90) { level.step(level.autopilotInput()) }
        val camera = Camera2d()
        camera.snapTo(level.playerPosition)
        camera.update(level.playerPosition, level.facingRight, level.width, level.height)
        val renderer = PuzzleRenderer2d(campaignLevel.theme)
        val frame = renderer.buildFrame(level, camera, tick = level.tick)

        assertTrue(frame.isNotEmpty())
        assertEquals(frame.sortedBy { it.layer }, frame)
        val sprites = frame.filterIsInstance<DrawCommand2d.Sprite>()
        assertTrue(sprites.any { it.name.startsWith("hero-") }, "hero sprite expected")
        assertTrue(sprites.any { it.name.startsWith("tile-") }, "tile sprites expected")
        assertTrue(sprites.any { it.name.startsWith("bg-") }, "parallax expected")
        // Cavern ambient is dark: darkness overlay rects must exist.
        val darkness =
            frame
                .filterIsInstance<DrawCommand2d.Rect>()
                .count { it.layer == TileLayer.FOREGROUND.drawLayer }
        assertTrue(darkness > 0, "expected darkness overlay in cavern")

        // Same state + tick renders identically.
        val again = renderer.buildFrame(level, camera, tick = level.tick)
        assertEquals(frame, again)
    }

    @Test
    public fun autotileAndAtlasAndCamera() {
        val definition = PuzzleCampaign.LEVELS[0].definition
        val tilemap = Tilemap2d(definition)
        // Ground row top tiles expose their top edge.
        var foundTop = false
        for (x in 0 until tilemap.width) {
            for (y in 0 until tilemap.height) {
                if (tilemap.spriteFor(x, y, doorsOpen = false, bridgeActive = false) ==
                    "tile-solid-top"
                ) {
                    foundTop = true
                }
            }
        }
        assertTrue(foundTop, "autotiler should produce top-edge variants")

        val atlas = SpriteAtlas.flagship()
        assertTrue(atlas.region("hero-run-0") != null)
        assertEquals("hero-run-0", atlas.frameAt("hero-run", 0L))
        assertEquals("hero-run-1", atlas.frameAt("hero-run", 7L))
        assertEquals("hero-run-0", atlas.frameAt("hero-run", 28L))

        val camera = Camera2d()
        camera.snapTo(Vec2(20f, 5f))
        val before = camera.center
        // Inside the deadzone the camera does not swim.
        camera.update(Vec2(20.5f, 5.2f), true, 40, 10)
        assertEquals(before.x, camera.center.x, 0.001f)
        // Far target pulls the camera but bounds clamp it.
        repeat(240) { camera.update(Vec2(39f, 5f), true, 40, 10) }
        assertTrue(camera.center.x <= 40f - camera.viewWidthTiles / 2f + 0.01f)
        val range = camera.visibleTileRange(40, 10)
        assertTrue(range.maxX <= 39 && range.minX >= 0)
    }

    @Test
    public fun lightingOccludesBehindWalls() {
        val definition =
            LevelDef(
                name = "light-test",
                parTicks = 600,
                rows =
                    listOf(
                        "....................",
                        "..P....#......G.....",
                        "####################",
                    ),
            )
        val tilemap = Tilemap2d(definition)
        val grid = LightGrid2d(tilemap, ambient = 0.1f)
        grid.compute(listOf(Light2d(Vec2(3.5f, 1.5f), radiusTiles = 9f)))
        val openSide = grid.lightAt(5, 1)
        val behindWall = grid.lightAt(10, 1)
        assertTrue(openSide > 0.5f, "open side lit: $openSide")
        assertTrue(behindWall < openSide, "wall should occlude: $behindWall vs $openSide")
        assertTrue(grid.averageLight() in 0.1f..1f)
        assertTrue(grid.sample(Vec2(3.5f, 1.5f)) > 0.8f)
    }

    @Test
    public fun hudScreensContainExpectedText() {
        val progress = PuzzleProgress(PuzzleCampaign.levelCount())
        progress.recordResult(
            LevelResult(0, "First Steps", true, 900, 0, 2, 3, true),
        )

        fun texts(commands: List<DrawCommand2d>): List<String> = commands.filterIsInstance<DrawCommand2d.Text>().map { it.text }

        assertTrue(texts(PuzzleScreens.title(progress)).any { it.contains("PUZZLE") })
        val select = texts(PuzzleScreens.levelSelect(progress, selectedIndex = 0))
        assertTrue(select.any { it.contains("First Steps") }, select.toString())
        assertTrue(select.any { it.contains("LOCKED") }, select.toString())

        val campaignLevel = PuzzleCampaign.LEVELS[0]
        val level = PuzzleLevel(campaignLevel.definition, seed = 1L)
        repeat(60) { level.step(level.autopilotInput()) }
        val hudTexts = texts(PuzzleScreens.levelHud(level, campaignLevel))
        assertTrue(hudTexts.any { it.contains("First Steps") }, hudTexts.toString())
        assertTrue(hudTexts.any { it.contains("TIME") }, hudTexts.toString())
        assertTrue(
            texts(PuzzleScreens.pause(level, campaignLevel)).any { it == "PAUSED" },
        )
        val result = LevelResult(0, "First Steps", true, 900, 1, 3, 3, true)
        assertTrue(
            texts(PuzzleScreens.results(result, progress))
                .any { it.contains("LEVEL COMPLETE") },
        )
        assertTrue(
            texts(PuzzleScreens.settings(PuzzleSettings()))
                .any { it.contains("SETTINGS") },
        )
        assertEquals("1:30.0", formatTicks(90L * 60L))
    }

    @Test
    public fun saveV2RoundTripsAndMigratesV1() {
        val meta = PuzzleMeta.fresh()
        meta.settings =
            meta.settings.copy(highContrast = true, masterVolume = 0.5f)
        val unlocked =
            meta.recordResult(LevelResult(0, "First Steps", true, 800, 0, 3, 3, true))
        assertTrue(unlocked.any { it.id == "first-steps" }, unlocked.toString())
        assertTrue(unlocked.any { it.id == "flawless" })
        val text = meta.serialize()
        val restored = PuzzleMeta.fromSaveText(text)
        assertEquals(meta.progress.totalStars(), restored.progress.totalStars())
        assertEquals(true, restored.settings.highContrast)
        assertEquals(0.5f, restored.settings.masterVolume, 0.001f)
        assertEquals(meta.stats.levelsCompleted, restored.stats.levelsCompleted)
        assertEquals(meta.unlockedAchievements(), restored.unlockedAchievements())
        assertEquals(text, restored.serialize())

        // v1 migration: progression exact, achievements derived.
        val v1Progress = PuzzleProgress(PuzzleCampaign.levelCount())
        v1Progress.recordResult(LevelResult(0, "a", true, 700, 2, 3, 3, false))
        v1Progress.recordResult(LevelResult(1, "b", true, 900, 0, 2, 2, false))
        val migrated = PuzzleMeta.fromSaveText(v1Progress.serialize())
        assertEquals(v1Progress.totalStars(), migrated.progress.totalStars())
        assertEquals(v1Progress.unlockedLevels, migrated.progress.unlockedLevels)
        assertEquals(2, migrated.stats.levelsCompleted)
        assertTrue(migrated.isUnlocked("first-steps"))
    }

    @Test
    public fun settingsRemapAndInput() {
        val settings = PuzzleSettings()
        val remapped = settings.remap("jump", "w")
        assertTrue(remapped != null)
        assertEquals("w", remapped!!.bindings["jump"])
        // Conflict: "right" is already bound to the right action.
        assertEquals(null, settings.remap("jump", "right"))
        val input = settings.inputFor(setOf("right", "space"))
        assertEquals(1f, input.moveX, 0.001f)
        assertTrue(input.jumpHeld)
        assertEquals(0.25f, settings.copy(reducedShake = true).shakeScale, 0.001f)
    }

    @Test
    public fun replayAndGhostVerify() {
        val definition = PuzzleCampaign.LEVELS[0].definition
        val recorder = PuzzleRecorder(definition, seed = 99L)
        val ticks = recorder.runAutopilot()
        assertTrue(recorder.level.completed, "autopilot should finish level 1")
        assertTrue(ticks > 0)

        val replay = recorder.toReplay()
        assertTrue(replay.verify(definition))
        val parsed = PuzzleReplay.parse(replay.serialize())
        assertEquals(replay.finalHash, parsed.finalHash)
        assertEquals(replay.inputs.size, parsed.inputs.size)
        assertTrue(parsed.verify(definition))

        val ghost = recorder.toGhost()
        assertTrue(ghost.completed)
        assertTrue(ghost.isBetterThan(null))
        assertEquals(ghost.positions.first(), ghost.positionAt(0L))
        assertEquals(ghost.positions.last(), ghost.positionAt(999_999L))
        val parsedGhost = GhostRun.parse(ghost.serialize())
        assertEquals(ghost.ticks, parsedGhost.ticks)
        assertEquals(ghost.positions.size, parsedGhost.positions.size)
    }

    @Test
    public fun starGatesBlockEntry() {
        val progress = PuzzleProgress(PuzzleCampaign.levelCount())
        // Unlock everything by progression but hold no stars.
        for (index in 0 until PuzzleCampaign.levelCount()) {
            progress.recordResult(
                LevelResult(index, "x", true, 1000, 0, 0, 3, false),
            )
        }
        assertTrue(PuzzleCampaign.isEnterable(3, progress))
        assertFalse(
            PuzzleCampaign.isEnterable(11, progress),
            "Dawn Gate needs 10 stars",
        )
    }

    @Test
    public fun rotlangMenusDriveAndHotReload() {
        val ui = PuzzleRotHost()
        val progress = PuzzleProgress(PuzzleCampaign.levelCount())
        ui.feedState(PuzzleRotHost.Screen.TITLE, progress = progress)
        ui.tick()
        assertTrue(
            ui.drawnTexts().any { it.contains("PUZZLE PLATFORMS") },
            ui.drawnTexts().toString(),
        )

        // Level select: move down twice, confirm a locked level, then
        // select level 1 and start it. Key presses need release ticks
        // because keyPressed is edge-triggered.
        ui.feedState(PuzzleRotHost.Screen.LEVEL_SELECT, progress = progress)
        ui.tick(setOf("down"))
        ui.tick()
        ui.tick(setOf("down"))
        ui.tick()
        assertEquals(2L, ui.selected())
        val lockedEvents = ui.tick(setOf("enter"))
        assertTrue(
            lockedEvents.any { it.name == "locked-level" },
            lockedEvents.toString(),
        )
        ui.tick()
        ui.setSelected(0)
        val startEvents = ui.tick(setOf("enter"))
        assertTrue(
            startEvents.any { it.name == "start-level" },
            startEvents.toString(),
        )

        // HUD screen reflects fed state.
        val campaignLevel = PuzzleCampaign.LEVELS[0]
        val level = PuzzleLevel(campaignLevel.definition, seed = 2L)
        repeat(45) { level.step(level.autopilotInput()) }
        ui.feedState(
            PuzzleRotHost.Screen.LEVEL_HUD,
            level = level,
            campaignLevel = campaignLevel,
            progress = progress,
        )
        ui.tick()
        assertTrue(
            ui.drawnTexts().any { it.contains("First Steps") },
            ui.drawnTexts().toString(),
        )
        assertTrue(ui.summary().contains("screen=1"), ui.summary())

        // Hot reload preserves the cursor; broken edits are rejected.
        ui.setSelected(3)
        val restyled =
            PuzzleRotHost
                .loadScriptResource()
                .replace("val viewWidth = 1280.0", "val viewWidth = 1280.0")
        assertTrue(ui.hotReload(restyled + "\n// restyle\n"))
        assertEquals(3L, ui.selected())
        assertFalse(ui.hotReload("fun broken( {"))
        assertTrue(ui.lastError != null)
    }
}
