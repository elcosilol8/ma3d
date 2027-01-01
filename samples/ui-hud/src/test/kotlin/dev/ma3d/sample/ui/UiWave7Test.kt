package dev.ma3d.sample.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Wave 7 HUD screens: shop with a real gold economy, the achievements
 * board fed by shell state, and dialogue choices emitted for the quest
 * system. All logic lives in `ui/hud.rot`; Kotlin only feeds state.
 */
public class UiWave7Test {
    private fun press(
        hud: UiRotHud,
        vararg keys: String,
    ) = hud.tick(keys.toSet()).also { hud.tick() }

    @Test
    public fun shopBuysPotionAndSpendsGold() {
        val hud = UiRotHud()
        hud.feedState(
            UiRotHud.Screen.SHOP,
            UiHudState(gold = 100, potions = 1),
        )
        hud.tick()
        assertTrue(
            hud.drawnTexts().any { it.contains("SHOP") },
            hud.drawnTexts().toString(),
        )
        val events = press(hud, "enter")
        assertTrue(events.any { it.name == "buy" }, events.toString())
        assertEquals(75L, hud.gold())
        assertEquals(2L, hud.potions())
        assertEquals(1L, hud.purchasesMade())
        assertTrue(hud.summary().contains("purchases=1"), hud.summary())
    }

    @Test
    public fun shopRefusesWhatGoldCannotCover() {
        val hud = UiRotHud()
        hud.feedState(UiRotHud.Screen.SHOP, UiHudState(gold = 10))
        hud.tick()
        val events = press(hud, "enter")
        assertTrue(events.any { it.name == "buy-denied" }, events.toString())
        assertEquals(10L, hud.gold())
        assertEquals(0L, hud.purchasesMade())
    }

    @Test
    public fun shopCursorAnnouncesPrices() {
        val hud = UiRotHud()
        hud.feedState(UiRotHud.Screen.SHOP, UiHudState(gold = 500))
        hud.tick()
        press(hud, "down")
        assertEquals(1L, hud.shopCursor())
        assertTrue(
            hud.announcement().contains("Mana draught"),
            hud.announcement(),
        )
    }

    @Test
    public fun achievementsBoardReflectsShellState() {
        val hud = UiRotHud()
        hud.feedState(
            UiRotHud.Screen.ACHIEVEMENTS,
            UiHudState(achievementsUnlocked = 3),
        )
        hud.tick()
        val texts = hud.drawnTexts()
        assertTrue(texts.any { it.contains("ACHIEVEMENTS") }, texts.toString())
        assertTrue(texts.any { it.contains("3 / 12") }, texts.toString())
        assertTrue(texts.any { it.contains("[x] First Steps") }, texts.toString())
        assertTrue(texts.any { it.contains("[ ] Dawn Bringer") }, texts.toString())
        assertTrue(hud.summary().contains("achievements=3"), hud.summary())
    }

    @Test
    public fun dialogueChoiceIsEmitted() {
        val hud = UiRotHud()
        hud.feedState(UiRotHud.Screen.DIALOGUE)
        hud.tick()
        assertTrue(
            hud.drawnTexts().any { it.contains("Elder Maren") },
            hud.drawnTexts().toString(),
        )
        press(hud, "down")
        assertEquals(1L, hud.dialogueCursor())
        val nodeEvents = press(hud, "enter")
        assertTrue(
            nodeEvents.any { it.name == "dialogue-node" },
            nodeEvents.toString(),
        )
        val events = press(hud, "enter")
        assertTrue(
            events.any { it.name == "dialogue-choice" },
            events.toString(),
        )
    }

    @Test
    public fun accessibilityProfilesCycleFromTitle() {
        val hud = UiRotHud()
        hud.feedState(UiRotHud.Screen.TITLE)
        hud.tick()
        val events = press(hud, "p")
        assertTrue(events.any { it.name == "profile" }, events.toString())
        assertTrue(hud.highContrast())
        assertTrue(hud.textScale() > 1.4, "text scale ${hud.textScale()}")
        assertTrue(hud.summary().contains("profile=1"), hud.summary())
        press(hud, "p")
        assertTrue(hud.reducedMotion())
        assertTrue(hud.summary().contains("profile=2"), hud.summary())
    }

    @Test
    public fun titleAndHudRouteToWave7Screens() {
        val hud = UiRotHud()
        hud.feedState(UiRotHud.Screen.TITLE)
        hud.tick()
        assertTrue(press(hud, "b").any { it.name == "shop" })
        assertTrue(press(hud, "a").any { it.name == "achievements" })
        assertTrue(press(hud, "d").any { it.name == "dialogue" })
        hud.feedState(UiRotHud.Screen.HUD)
        hud.tick()
        assertTrue(press(hud, "b").any { it.name == "shop" })
    }
}
