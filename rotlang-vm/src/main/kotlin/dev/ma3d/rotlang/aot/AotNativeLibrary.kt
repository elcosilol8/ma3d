package dev.ma3d.rotlang.aot

import dev.ma3d.rotlang.HostError
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostResult
import dev.ma3d.rotlang.HostSignature
import dev.ma3d.rotlang.RotValue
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

    /**
     * Registers a Kotlin callback and returns the function value to
     * hand to the script (from a host function result or embedded in
     * a list/map). Script code calls it like any closure.
     */
    public fun registerCallback(callback: (List<RotValue>) -> RotValue): RotValue = callbacks.registerValue(callback)

    /**
     * Calls a script closure that crossed the bridge as [function]
     * (a `FunctionValue("@aot:<handle>")` received by a host function)
     * with typed arguments and a typed result. Script throws and
     * unknown handles come back as [HostResult.Err], never exceptions.
     * Safe to call re-entrantly from inside a host function or
     * callback while native code is on the stack.
     */
    public fun callFunction(
        function: RotValue,
        arguments: List<RotValue>,
    ): HostResult {
        val handle =
            AotHostBridge.functionHandle(function)
                ?: return HostResult.Err(
                    HostError.HostThrew("aot", "value is not an AOT function handle"),
                )
        if (handle < 0) {
            return callbacks.call(-handle, arguments)
                ?: HostResult.Err(
                    HostError.HostThrew("aot", "unknown Kotlin callback handle ${-handle}"),
                )
        }
        return callFunction(handle, arguments)
    }

    /** [callFunction] by positive native handle. */
    public fun callFunction(
        handle: Long,
        arguments: List<RotValue>,
    ): HostResult {
        val argsJson =
            AotHostBridge.encodeArguments(arguments)
                ?: return HostResult.Err(
                    HostError.HostThrew(
                        "aot",
                        "an argument cannot cross the AOT bridge",
                    ),
                )
        val reply =
            try {
                nativeCallFunction(handle, argsJson)
            } catch (error: UnsatisfiedLinkError) {
                return HostResult.Err(
                    HostError.HostThrew(
                        "aot",
                        "native library was exported without function-handle support",
                    ),
                )
            }
        val separator = reply.indexOf(':')
        if (separator < 0) {
            return HostResult.Err(
                HostError.HostThrew("aot", "malformed native callFunction reply"),
            )
        }
        return AotHostBridge.decodeReply(reply.substring(separator + 1))
    }

    /** Last script error text reported by the native library. */
    public fun lastError(): String = nativeLastError()

    /**
     * Advances the native coroutine scheduler by [ticks] ticks and runs
     * ready tasks (call once per game tick, like
     * `ScriptModule.advanceCoroutines` on the VM). Returns the number
     * of active tasks, or -1 when the library was exported without
     * coroutine support or the native call failed (see [lastError]).
     */
    public fun advanceCoroutines(ticks: Long = 1): Int =
        try {
            nativeAdvance(ticks)
        } catch (error: UnsatisfiedLinkError) {
            -1
        }

    /**
     * Advances the scheduler until no task is active or [maxTicks]
     * elapse. Returns active tasks, or -1 without coroutine support.
     */
    public fun runCoroutinesUntilIdle(maxTicks: Long = 100_000): Int =
        try {
            nativeRunUntilIdle(maxTicks)
        } catch (error: UnsatisfiedLinkError) {
            -1
        }

    /** Active coroutine tasks in the native scheduler (-1 if unsupported). */
    public fun activeCoroutineTasks(): Int =
        try {
            nativeActiveTasks()
        } catch (error: UnsatisfiedLinkError) {
            -1
        }

    /** Current native scheduler tick (-1 if unsupported). */
    public fun coroutineTick(): Long =
        try {
            nativeTick()
        } catch (error: UnsatisfiedLinkError) {
            -1
        }

    private var hostRegistry: HostRegistry? = null
    private var hostSignatures: List<HostSignature> = emptyList()

    /**
     * Kotlin callbacks callable from native script code as function
     * values; register before [init] when the initializer needs them.
     */
    public val callbacks: AotCallbackRegistry = AotCallbackRegistry()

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
        return AotHostBridge.dispatch(registry, hostSignatures, id, argsJson, callbacks)
    }

    private external fun nativeInit(): Int

    private external fun nativeCallMain(): String

    private external fun nativeLastError(): String

    private external fun nativeRegisterHost(): Int

    private external fun nativeAdvance(ticks: Long): Int

    private external fun nativeRunUntilIdle(maxTicks: Long): Int

    private external fun nativeActiveTasks(): Int

    private external fun nativeTick(): Long

    private external fun nativeCallFunction(
        handle: Long,
        argsJson: String,
    ): String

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
