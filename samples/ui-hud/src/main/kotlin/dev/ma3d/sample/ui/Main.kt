package dev.ma3d.sample.ui

import dev.ma3d.a11y.A11yAudit
import dev.ma3d.a11y.A11yNode
import dev.ma3d.gameplay.HudModel
import dev.ma3d.i18n.Ma3dLocale
import dev.ma3d.i18n.StringTable
import dev.ma3d.platformandroid.TouchAction
import dev.ma3d.platformandroid.TouchEvent
import dev.ma3d.platformandroid.TouchTracker
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.vm.LoadResult
import dev.ma3d.rotlang.vm.ScriptModule
import dev.ma3d.rotlang.vm.VmResult

/**
 * 2D/UI-heavy sample (Phase 5): a touch-driven HUD whose scoring rules live
 * in Rotlang, labels come from the i18n table (EN/ES), and the widget tree
 * passes the accessibility audit. Headless model; no window is opened.
 */
public data class UiReport(
    public val score: Long,
    public val scoreLineEs: String,
    public val a11yIssues: Int,
    public val focusOrder: List<String>,
    public val joystick: Pair<Float, Float>,
)

public fun runUiSample(): UiReport {
    val script = ScriptModule(HostRegistry())
    val source =
        """
        let pointsPerTap = 10
        var taps = 0
        var score = 0
        fn tap() -> Int {
            taps += 1
            score += pointsPerTap
            if (taps % 5 == 0) { score += 50 }
            return score
        }
        """.trimIndent()
    check(script.load(source) is LoadResult.Ok) { "ui script failed to load" }

    val hud = HudModel()
    val touch = TouchTracker()
    touch.onEvent(TouchEvent(pointerId = 0, action = TouchAction.DOWN, x = 100f, y = 100f))
    touch.onEvent(TouchEvent(pointerId = 0, action = TouchAction.MOVE, x = 140f, y = 90f))
    val joystick = touch.joystick(originX = 100f, originY = 100f, radiusPixels = 50f)

    var score = 0L
    repeat(12) {
        val result = script.call("tap")
        check(result is VmResult.Ok) { "tap failed" }
        score = (result.value as RotValue.IntValue).value
    }
    hud.addScore(score.toInt())
    hud.showMessage("Bonus!", 2f)
    hud.update(0.5f)

    val strings = StringTable.builtIn()
    val tree =
        A11yNode(
            id = "hud",
            label = "HUD",
            role = "container",
            focusable = false,
            children =
                listOf(
                    A11yNode("score", hud.scoreLine(), "text", focusable = false),
                    A11yNode("play", strings.get(Ma3dLocale.ES, "editor.play"), "button", focusable = true),
                    A11yNode("save", strings.get(Ma3dLocale.ES, "editor.save"), "button", focusable = true),
                ),
        )
    return UiReport(
        score = score,
        scoreLineEs = strings.get(Ma3dLocale.ES, "cli.cooked", mapOf("count" to score.toString())),
        a11yIssues = A11yAudit.audit(tree).size,
        focusOrder = A11yAudit.focusOrder(tree),
        joystick = joystick,
    )
}

public fun main() {
    val report = runUiSample()
    println("ma3d ui-hud sample (headless model)")
    println("score=${report.score} line=${report.scoreLineEs}")
    println("a11yIssues=${report.a11yIssues} focusOrder=${report.focusOrder}")
    println("joystick=${report.joystick}")
}
