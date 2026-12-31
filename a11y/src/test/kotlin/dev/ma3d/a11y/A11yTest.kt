package dev.ma3d.a11y

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class A11yTest {
    private fun tree(): A11yNode =
        A11yNode(
            id = "root",
            label = "Editor",
            role = "window",
            focusable = false,
            children =
                listOf(
                    A11yNode("play", "Play", "button", focusable = true),
                    A11yNode("bad", "", "button", focusable = true),
                    A11yNode("play", "Duplicate", "button", focusable = true),
                ),
        )

    @Test
    public fun auditFindsLabelAndDuplicateIssues() {
        val issues = A11yAudit.audit(tree())
        assertEquals(2, issues.size)
    }

    @Test
    public fun focusOrderIsDepthFirst() {
        assertEquals(listOf("play", "bad", "play"), A11yAudit.focusOrder(tree()))
    }

    @Test
    public fun contrastBlackOnWhitePasses() {
        assertTrue(Contrast.ratio(0x000000, 0xFFFFFF) > 20.0)
        assertTrue(Contrast.passesAa(0x000000, 0xFFFFFF))
        assertFalse(Contrast.passesAa(0x777777, 0x888888))
    }
}
