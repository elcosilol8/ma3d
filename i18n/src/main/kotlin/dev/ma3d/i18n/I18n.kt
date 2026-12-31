package dev.ma3d.i18n

/** Supported UI locales. Spanish is a ship locale alongside English. */
public enum class Ma3dLocale(
    public val tag: String,
) {
    EN("en"),
    ES("es"),
}

/** Tiny deterministic string table with {name} substitution and English fallback. */
public class StringTable(
    private val tables: Map<Ma3dLocale, Map<String, String>>,
) {
    public fun get(
        locale: Ma3dLocale,
        key: String,
        args: Map<String, String> = emptyMap(),
    ): String {
        val template = tables[locale]?.get(key) ?: tables[Ma3dLocale.EN]?.get(key) ?: key
        var result = template
        for ((name, value) in args) {
            result = result.replace("{$name}", value)
        }
        return result
    }

    public fun missingKeys(locale: Ma3dLocale): List<String> {
        val reference = tables[Ma3dLocale.EN]?.keys ?: emptySet()
        val present = tables[locale]?.keys ?: emptySet()
        return (reference - present).sorted()
    }

    public companion object {
        /** Editor/CLI strings shipped with the engine. */
        public fun builtIn(): StringTable =
            StringTable(
                mapOf(
                    Ma3dLocale.EN to
                        mapOf(
                            "editor.play" to "Play",
                            "editor.stop" to "Stop",
                            "editor.save" to "Save",
                            "cli.created" to "Created project {name}",
                            "cli.cooked" to "Cooked {count} assets",
                        ),
                    Ma3dLocale.ES to
                        mapOf(
                            "editor.play" to "Jugar",
                            "editor.stop" to "Detener",
                            "editor.save" to "Guardar",
                            "cli.created" to "Proyecto {name} creado",
                            "cli.cooked" to "{count} recursos cocinados",
                        ),
                ),
            )
    }
}

/** Pseudo-localization for layout testing: expands and brackets every string. */
public object PseudoLocale {
    public fun transform(text: String): String {
        val expanded = text.replace("a", "á").replace("e", "é").replace("o", "ó")
        return "[!! $expanded ${"~".repeat((text.length / 3).coerceAtLeast(1))} !!]"
    }
}
