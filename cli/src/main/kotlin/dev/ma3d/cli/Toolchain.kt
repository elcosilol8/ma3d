package dev.ma3d.cli

/**
 * Identity of the Ma3d Toolchain: the command line Ma3d Studio drives and
 * that ships standalone for terminals and CI (ADR-0009, product vision:
 * compete with Godot; Studio is the editor, Toolchain is its CLI).
 */
public object Toolchain {
    public const val NAME: String = "Ma3d Toolchain"
    public const val STUDIO_NAME: String = "Ma3d Studio"
    public const val BINARY_NAME: String = "ma3d"
    public const val VERSION: String = "0.1.0"
    public const val PROJECT_FORMAT_VERSION: Int = 1
    public const val COOK_FORMAT_VERSION: Int = 1

    /** One-line banner used by `ma3d version` and the top of `ma3d help`. */
    public fun banner(): String = "$NAME $VERSION — the $STUDIO_NAME command line"

    public fun versionLines(): List<String> =
        listOf(
            banner(),
            "binary: $BINARY_NAME",
            "project format: $PROJECT_FORMAT_VERSION",
            "cook format: $COOK_FORMAT_VERSION",
            "java: ${System.getProperty("java.version") ?: "unknown"}",
            "os: ${System.getProperty("os.name") ?: "unknown"} " +
                "${System.getProperty("os.arch") ?: ""}".trim(),
        )

    public fun versionJson(): JsonValue =
        jsonObj(
            "name" to JsonValue.Str(NAME),
            "studio" to JsonValue.Str(STUDIO_NAME),
            "binary" to JsonValue.Str(BINARY_NAME),
            "version" to JsonValue.Str(VERSION),
            "projectFormat" to JsonValue.Num(PROJECT_FORMAT_VERSION.toLong()),
            "cookFormat" to JsonValue.Num(COOK_FORMAT_VERSION.toLong()),
            "java" to JsonValue.Str(System.getProperty("java.version") ?: "unknown"),
            "os" to JsonValue.Str(System.getProperty("os.name") ?: "unknown"),
            "arch" to JsonValue.Str(System.getProperty("os.arch") ?: "unknown"),
        )
}

/**
 * Process exit codes for every toolchain command. Stable contract for
 * scripts and CI: 0 success, 1 the command ran and found a problem
 * (check errors, failing doctor, script error), 2 usage error (unknown
 * command/flag, missing argument). Nothing else is ever returned.
 */
public object ExitCodes {
    public const val OK: Int = 0
    public const val FAILURE: Int = 1
    public const val USAGE: Int = 2
}
