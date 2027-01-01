package dev.ma3d.gradle

import org.gradle.api.Action
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import javax.inject.Inject

/**
 * `ma3d { ... }` extension of the `dev.ma3d` Gradle plugin: how a
 * Ma3d game project is built from Gradle, for terminals and IDEs
 * (JetBrains) that drive Gradle instead of Ma3d Studio.
 *
 * Defaults come from the project's `ma3d.rot` when present (name,
 * entry, build output, profiles); anything set here wins. The tasks
 * shell out to the Ma3d Toolchain binary — the same commands Studio
 * drives — so Gradle, Studio and CI can never drift apart:
 *
 * ```kotlin
 * plugins { id("dev.ma3d") }
 *
 * ma3d {
 *     // toolchainCommand.set(listOf("ma3d")) // default: $MA3D_TOOLCHAIN or `ma3d` on PATH
 *     strict.set(true)
 *     run { frames.set(600) }
 *     export {
 *         target.set("windows")
 *         profile.set("release")
 *     }
 * }
 * ```
 */
public abstract class Ma3dExtension
    @Inject
    constructor(
        objects: ObjectFactory,
    ) {
        /** Project name; default from `ma3d.rot`, else the Gradle project name. */
        public abstract val projectName: Property<String>

        /** Directory holding `ma3d.rot`/`ma3d.project`; default the project dir. */
        public abstract val projectDirectory: DirectoryProperty

        /** Entry script relative to [projectDirectory]; default from ma3d.rot. */
        public abstract val entry: Property<String>

        /**
         * Toolchain invocation prefix: the `ma3d` binary, optionally with
         * leading arguments (e.g. `listOf("java", "-jar", "ma3d.jar")`).
         * Default: `$MA3D_TOOLCHAIN` when set, else `ma3d` from PATH.
         */
        public abstract val toolchainCommand: ListProperty<String>

        /** Treat toolchain warnings as errors in check/build. */
        public abstract val strict: Property<Boolean>

        /** Pass `--json` to the toolchain and log the machine-readable line. */
        public abstract val jsonOutput: Property<Boolean>

        /** Build output directory; default from ma3d.rot `build.output`. */
        public abstract val outputDirectory: DirectoryProperty

        /** Parsed `ma3d.rot` the defaults came from, when the file exists. */
        public var rotFile: Ma3dRotFile? = null
            internal set

        public val run: Ma3dRunExtension = objects.newInstance(Ma3dRunExtension::class.java)
        public val fmt: Ma3dFormatExtension = objects.newInstance(Ma3dFormatExtension::class.java)
        public val export: Ma3dExportExtension = objects.newInstance(Ma3dExportExtension::class.java)

        public fun run(action: Action<in Ma3dRunExtension>) {
            action.execute(run)
        }

        public fun export(action: Action<in Ma3dExportExtension>) {
            action.execute(export)
        }
    }

/** `ma3d { run { ... } }`: headless deterministic play (`ma3dRun`). */
public abstract class Ma3dRunExtension {
    /** Fixed `update(dt)` frames to step after `main()`; unset = main only. */
    public abstract val frames: Property<Int>

    /** Fixed timestep in seconds for [frames]; default 1/60 in the toolchain. */
    public abstract val dt: Property<Double>
}

/** `ma3d { export { ... } }`: AOT export (`ma3dExport`, ADR-0013). */
public abstract class Ma3dExportExtension {
    /** host | linux | windows | macos (default host). */
    public abstract val target: Property<String>

    /** debug | release | a ma3d.rot profile name (default release). */
    public abstract val profile: Property<String>

    /** library (cdylib + C ABI) | main (binary) | initializer. */
    public abstract val entry: Property<String>

    /** Rust crate / artifact base name; default from the project name. */
    public abstract val crateName: Property<String>

    /** rustc executable; default `$RUSTC`, PATH, `~/.cargo/bin`. */
    public abstract val rustc: Property<String>

    /** Generate the Rust crate only; do not invoke rustc. */
    public abstract val emitOnly: Property<Boolean>

    /** Export output directory; default `<output>/export/<target>`. */
    public abstract val outputDirectory: DirectoryProperty
}

/** `ma3d { fmt { ... } }`: Rotlang formatting (`ma3dFmt`). */
public abstract class Ma3dFormatExtension {
    /**
     * Rewrite scripts in place. Default false: `ma3dFmt` is a format
     * check that fails listing unformatted files, CI-friendly.
     */
    public abstract val write: Property<Boolean>
}
