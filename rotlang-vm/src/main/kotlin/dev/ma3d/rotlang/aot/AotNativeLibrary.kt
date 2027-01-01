package dev.ma3d.rotlang.aot

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostSignature
import java.io.File

/**
 * Kotlin side of the Rotlang AOT pipeline: loads the native library that
 * `ma3d export` produced from a `.rot` program and calls into it.
 *
 * The full path, end to end:
 *
 * 1. `game.rot` is compiled by the AOT backend to `generated.rs`
 *    (Rotlang runtime + program + C ABI shim + JNI shim, one file).
 * 2. `rustc --crate-type cdylib` (or `cargo build --release`) turns it
 *    into `lib<crate>.so` / `<crate>.dll` / `lib<crate>.dylib`.
 * 3. This loader `System.load`s that file; the JVM binds the
 *    `external fun`s below to the `Java_dev_ma3d_rotlang_aot_...`
 *    exports the generated Rust shim provides (raw JNI ABI, no `jni`
 *    crate, no JNA, no Panama preview API — the same `.so` shape works
 *    on desktop JVM and on Android/ART).
 * 4. [init] runs the Rotlang initializer (`ma3d_rot_init`), [callMain]
 *    calls Rotlang `main()` (`ma3d_rot_call_main`) and returns its
 *    rendered result, or the script error as a typed failure.
 *
 * The native library is single-threaded (globals are `thread_local!`
 * in the generated Rust): call from one thread, or load once per
 * thread that needs its own globals. Loading the same path twice is a
 * no-op in the JVM; loading two different AOT libraries with the same
 * export names in one process is not supported (first binding wins),
 * which matches how game exports ship one game library per process.
 */
public class AotNativeLibrary private constructor(
    /** Absolute path of the loaded native library. */
    public val libraryPath: String,
    /** ABI version reported by the native shim. */
    public val abiVersion: Int,
) {
    /** Runs the Rotlang initializer. Re-runnable; globals are overwritten. */
    public fun init(): AotCallResult =
        when (val status = nativeInit()) {
            STATUS_OK -> AotCallResult.Ok("")
            else -> AotCallResult.Failed(status, nativeLastError())
        }

    /**
     * Calls Rotlang `main()` and returns its rendered result
     * (the same rendering the VM prints), or a typed failure carrying
     * the script error text. Status 2 means the program has no `main`.
     */
    public fun callMain(): AotCallResult {
        val encoded = nativeCallMain()
        val separator = encoded.indexOf(':')
        if (separator < 0) return AotCallResult.Failed(-1, "malformed native reply: $encoded")
        val status = encoded.substring(0, separator).toIntOrNull() ?: -1
        val payload = encoded.substring(separator + 1)
        return if (status == STATUS_OK) {
            AotCallResult.Ok(payload)
        } else {
            AotCallResult.Failed(status, payload.ifEmpty { nativeLastError() })
        }
    }

    /** Last script error text reported by the native library. */
    public fun lastError(): String = nativeLastError()

    private var hostRegistry: HostRegistry? = null
    private var hostSignatures: List<HostSignature> = emptyList()

    /**
     * Registers the engine host functions with the native library:
     * native `rot_host_call(id, args)` now reaches [registry] through
     * the JNI trampoline, with [signatures] as the export-time host
     * table (sorted by name; normally `registry.signatures()`, the
     * same table passed to `AotOptions.hostFunctions` at export).
     * Call before [init] when the initializer calls host functions.
     * Returns false when the native registration failed.
     */
    public fun registerHost(
        registry: HostRegistry,
        signatures: List<HostSignature> = registry.signatures(),
    ): Boolean {
        hostRegistry = registry
        hostSignatures = signatures.sortedBy { it.name }
        return nativeRegisterHost() == 0
    }

    /**
     * Bridge entry called from native code via JNI (do not call
     * directly): dispatches one host call into the registered
     * registry and returns the reply envelope JSON. See
     * [AotHostBridge] for the protocol.
     */
    public fun hostDispatch(
        id: Int,
        argsJson: String,
    ): String {
        val registry =
            hostRegistry
                ?: return "{\"error\":\"no host registry registered in Kotlin loader\"}"
        return AotHostBridge.dispatch(registry, hostSignatures, id, argsJson)
    }

    private external fun nativeInit(): Int

    private external fun nativeCallMain(): String

    private external fun nativeLastError(): String

    private external fun nativeRegisterHost(): Int

    public companion object {
        /** Status code: success. */
        public const val STATUS_OK: Int = 0

        /** Status code: script threw / runtime error. */
        public const val STATUS_SCRIPT_ERROR: Int = 1

        /** Status code: program has no `main()`. */
        public const val STATUS_NO_MAIN: Int = 2

        /**
         * Loads the AOT native library at [path] (`.so`/`.dll`/`.dylib`
         * from `ma3d export`) and verifies its ABI version against
         * [AotFfi.abiVersion]. Typed result: load and ABI problems are
         * values, never exceptions crossing the API.
         */
        public fun load(path: String): AotLoadResult {
            val file = File(path)
            if (!file.isFile) {
                return AotLoadResult.Failed("native library not found: ${file.absolutePath}")
            }
            return try {
                System.load(file.absolutePath)
                val version = nativeAbiVersion()
                if (version != AotFfi.abiVersion) {
                    AotLoadResult.Failed(
                        "AOT ABI mismatch: library reports $version, loader expects ${AotFfi.abiVersion}; re-export the game",
                    )
                } else {
                    AotLoadResult.Ok(AotNativeLibrary(file.absolutePath, version))
                }
            } catch (error: UnsatisfiedLinkError) {
                AotLoadResult.Failed("could not load ${file.absolutePath}: ${error.message}")
            }
        }

        /**
         * Loads by library name from `java.library.path` / the app's
         * native library directory (Android `jniLibs`, desktop bundle):
         * `loadLibrary("ma3d_rot_aot")` finds `libma3d_rot_aot.so`,
         * `ma3d_rot_aot.dll` or `libma3d_rot_aot.dylib` per platform.
         */
        public fun loadLibrary(name: String): AotLoadResult =
            try {
                System.loadLibrary(name)
                val version = nativeAbiVersion()
                if (version != AotFfi.abiVersion) {
                    AotLoadResult.Failed(
                        "AOT ABI mismatch: library reports $version, loader expects ${AotFfi.abiVersion}; re-export the game",
                    )
                } else {
                    AotLoadResult.Ok(AotNativeLibrary(name, version))
                }
            } catch (error: UnsatisfiedLinkError) {
                AotLoadResult.Failed("could not load library '$name': ${error.message}")
            }

        @JvmStatic
        private external fun nativeAbiVersion(): Int
    }
}

/** Result of loading an AOT native library: typed, no exceptions. */
public sealed class AotLoadResult {
    /** Library loaded and ABI-verified. */
    public data class Ok(
        public val library: AotNativeLibrary,
    ) : AotLoadResult()

    /** Load or ABI problem, with a human-readable reason. */
    public data class Failed(
        public val reason: String,
    ) : AotLoadResult()
}

/** Result of calling into AOT native code: typed, no exceptions. */
public sealed class AotCallResult {
    /** Call succeeded; [rendered] is the rendered Rotlang result. */
    public data class Ok(
        public val rendered: String,
    ) : AotCallResult()

    /** Script error (status 1), no main (status 2) or loader problem. */
    public data class Failed(
        public val status: Int,
        public val error: String,
    ) : AotCallResult()
}
