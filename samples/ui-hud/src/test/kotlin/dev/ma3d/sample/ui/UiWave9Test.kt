package dev.ma3d.sample.ui

import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Wave-9 HUD screen: the Ashen Court edict picker in the D2
 * identity (white on black). Focus, announcements and the `edict`
 * event work like every other screen; all logic is in `ui/hud.rot`.
 */
public class UiWave9Test {
    private fun press(
        hud: UiRotHud,
        vararg keys: String,
    ) = hud.tick(keys.toSet()).also { hud.tick() }

    @Test
    public fun courtScreenDrawsEdictsInD2() {
        val hud = UiRotHud()
        hud.feedState(UiRotHud.Screen.COURT)
        hud.tick()
        val texts = hud.drawnTexts()
        assertTrue(texts.any { it.contains("ASHEN COURT") }, texts.toString())
        assertTrue(texts.any { it.contains("Edict of the Tithe") }, texts.toString())
        assertTrue(texts.any { it.contains("Edict of Dawn") }, texts.toString())
        assertTrue(texts.any { it.contains("Court Speaker") }, texts.toString())
        assertEquals(25L, hud.courtFavor())
        assertEquals(0L, hud.courtEdict())
    }

    @Test
    public fun issuingAnEdictCostsFavorAfterTheFirst() {
        val hud = UiRotHud()
        hud.feedState(UiRotHud.Screen.COURT)
        hud.tick()
        val first = press(hud, "enter")
        assertTrue(first.any { it.name == "edict" }, first.toString())
        assertEquals(1L, hud.courtEdict())
        assertEquals(25L, hud.courtFavor(), "first edict is free")
        assertTrue(hud.announcement().contains("Edict of the Tithe"), hud.announcement())
        press(hud, "down")
        assertEquals(1L, hud.courtCursor())
        val second = press(hud, "enter")
        assertTrue(second.any { it.name == "edict" }, second.toString())
        assertEquals(2L, hud.courtEdict())
        assertEquals(20L, hud.courtFavor(), "re-issuing costs favour")
        assertEquals(2L, hud.edictsIssued())
        assertTrue(hud.summary().contains("edict=2"), hud.summary())
    }

    @Test
    public fun courtRefusesWithoutFavorAndReturnsOnEscape() {
        val hud = UiRotHud()
        hud.feedState(UiRotHud.Screen.COURT)
        assertTrue(hud.setGlobal("courtFavor", RotValue.IntValue(0L)))
        assertTrue(hud.setGlobal("edictsIssued", RotValue.IntValue(1L)))
        hud.tick()
        val denied = press(hud, "enter")
        assertTrue(denied.any { it.name == "edict-denied" }, denied.toString())
        assertEquals(0L, hud.courtEdict())
        val back = press(hud, "escape")
        assertTrue(back.any { it.name == "back" }, back.toString())
    }

    @Test
    public fun titleOpensTheCourt() {
        val hud = UiRotHud()
        hud.feedState(UiRotHud.Screen.TITLE)
        hud.tick()
        val events = press(hud, "c")
        assertTrue(events.any { it.name == "court" }, events.toString())
    }
}
