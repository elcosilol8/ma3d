package dev.ma3d.sample.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The Rotlang HUD/menus (`ui/hud.rot`): focus navigation, every screen,
 * EN/ES localization, accessibility settings that change the draw list,
 * inventory potion use, announcements and hot reload.
 */
public class UiRotHudTest {
    private fun press(
        hud: UiRotHud,
        vararg keys: String,
    ) = hud.tick(keys.toSet()).also { hud.tick() }

    @Test
    public fun titleFocusNavigationAndPlayEvent() {
        val hud = UiRotHud()
        hud.feedState(UiRotHud.Screen.TITLE, UiHudState(score = 250))
        hud.tick()
        assertTrue(
            hud.drawnTexts().any { it.contains("MA3D HUD") },
            hud.drawnTexts().toString(),
        )
        assertEquals(0L, hud.focusIndex())
        press(hud, "down")
        assertEquals(1L, hud.focusIndex())
        press(hud, "up")
        assertEquals(0L, hud.focusIndex())
        val events = press(hud, "enter")
        assertTrue(events.any { it.name == "play" }, events.toString())
    }

    @Test
    public fun everyScreenDraws() {
        val hud = UiRotHud()
        val expectations =
            listOf(
                UiRotHud.Screen.HUD to "SCORE",
                UiRotHud.Screen.PAUSE to "PAUSED",
                UiRotHud.Screen.SETTINGS to "SETTINGS",
                UiRotHud.Screen.INVENTORY to "INVENTORY",
                UiRotHud.Screen.QUESTS to "QUEST LOG",
            )
        for ((screen, text) in expectations) {
            hud.feedState(screen, UiHudState(score = 99, combo = 4))
            hud.tick()
            assertTrue(
                hud.drawnTexts().any { it.contains(text) },
                "$screen should draw $text: ${hud.drawnTexts()}",
            )
            assertTrue(hud.drawCommands().isNotEmpty())
        }
    }

    @Test
    public fun languageSwitchLocalizesMenus() {
        val hud = UiRotHud()
        hud.feedState(UiRotHud.Screen.TITLE)
        press(hud, "l")
        assertEquals(1L, hud.language())
        assertTrue(
            hud.drawnTexts().any { it.contains("Jugar") },
            hud.drawnTexts().toString(),
        )
        assertTrue(hud.announcement().contains("Espanol"), hud.announcement())
    }

    @Test
    public fun accessibilitySettingsChangeDrawList() {
        val hud = UiRotHud()
        hud.feedState(UiRotHud.Screen.SETTINGS)
        hud.tick()
        // Cursor to high contrast (row 3) and toggle it on.
        press(hud, "down")
        press(hud, "down")
        press(hud, "down")
        val events = press(hud, "right")
        assertTrue(hud.highContrast())
        assertTrue(events.any { it.name == "high-contrast" }, events.toString())
        // Reduced motion (row 4), then text scale (row 5).
        press(hud, "down")
        press(hud, "right")
        assertTrue(hud.reducedMotion())
        press(hud, "down")
        press(hud, "right")
        assertTrue(hud.textScale() > 1.0, "text scale ${hud.textScale()}")
        assertTrue(hud.summary().contains("contrast=1"), hud.summary())
    }

    @Test
    public fun inventoryPotionUseEmitsEvent() {
        val hud = UiRotHud()
        hud.feedState(UiRotHud.Screen.INVENTORY, UiHudState(potions = 3))
        hud.tick()
        val events = press(hud, "enter")
        assertTrue(events.any { it.name == "use-potion" }, events.toString())
        assertEquals(2L, hud.potions())
    }

    @Test
    public fun demoWalkVisitsScreens() {
        val report = runUiRotHudDemo()
        assertEquals(
            listOf(
                "title",
                "settings",
                "inventory",
                "shop",
                "achievements",
                "dialogue",
                "hud",
            ),
            report.screensVisited,
        )
        assertTrue(report.drawCommandCount > 0)
        assertTrue(report.finalSummary.contains("screen=1"), report.finalSummary)
    }

    @Test
    public fun hotReloadPreservesFocusAndSettings() {
        val hud = UiRotHud()
        hud.feedState(UiRotHud.Screen.TITLE)
        press(hud, "down")
        press(hud, "l")
        val tuned =
            UiRotHud
                .loadScriptResource()
                .replace("val focusRingWidth = 3.0", "val focusRingWidth = 5.0")
        assertTrue(hud.hotReload(tuned), hud.lastError ?: "reload failed")
        assertEquals(1, hud.reloadCount)
        assertEquals(1L, hud.focusIndex())
        assertEquals(1L, hud.language())
        assertFalse(hud.hotReload("fun broken( {"))
    }
}
