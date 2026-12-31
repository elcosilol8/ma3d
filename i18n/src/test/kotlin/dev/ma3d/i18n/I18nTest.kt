package dev.ma3d.i18n

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class I18nTest {
    @Test
    public fun spanishStringsResolveWithArgs() {
        val table = StringTable.builtIn()
        assertEquals("Jugar", table.get(Ma3dLocale.ES, "editor.play"))
        assertEquals("Proyecto demo creado", table.get(Ma3dLocale.ES, "cli.created", mapOf("name" to "demo")))
    }

    @Test
    public fun builtInLocalesAreComplete() {
        val table = StringTable.builtIn()
        assertEquals(emptyList(), table.missingKeys(Ma3dLocale.ES))
        assertEquals(emptyList(), table.missingKeys(Ma3dLocale.EN))
    }

    @Test
    public fun pseudoLocaleExpands() {
        val pseudo = PseudoLocale.transform("Save game")
        assertTrue(pseudo.length > "Save game".length)
        assertTrue(pseudo.startsWith("[!!"))
    }
}
