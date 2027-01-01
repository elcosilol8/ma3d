package dev.ma3d.platformandroid

/**
 * Android side of the Rotlang AOT pipeline.
 *
 * The generated Rust for a game exports, next to the C ABI
 * (`ma3d_rot_init` / `ma3d_rot_call_main` / ...), a raw-JNI shim for
 * this class (`Java_dev_ma3d_platformandroid_AotNativeLibrary_*`), so
 * the exact same generated source cross-compiles for Android with
 * `cargo build --target aarch64-linux-android` (or cargo-ndk), the
 * resulting `lib<crate>.so` ships in the APK under `jniLibs/<abi>/`,
 * and [loadLibrary] binds it through ART's JNI — no `jni` crate, no
 * JNA, no Panama (Android has no FFM). Desktop JVM uses the twin
 * loader in `dev.ma3d.rotlang.aot.AotNativeLibrary`; both speak the
 * same status protocol (0 ok, 1 script error, 2 no main) and the
 * same rendered-result text.
 *
 * Single-threaded like the C ABI: globals are `thread_local!` in the
 * generated Rust, so call from the game thread.
 */
public class AotNativeLibrary private constructor(
    /** Library name as passed to [loadLibrary]. */
    public val libraryName: String,
    /** ABI version reported by the native shim. */
    public val abiVersion: Int,
) {
    /** Runs the Rotlang initializer; returns the native status code. */
    public fun init(): Int = nativeInit()

    /**
     * Calls Rotlang `main()`; returns `"<status>:<rendered-or-error>"`
     * exactly as the desktop loader receives it (status 0 = ok with the
     * rendered result after the colon, 1 = script error text, 2 = the
     * program has no `main()`).
     */
    public fun callMainEncoded(): String = nativeCallMain()

    /** Last script error text reported by the native library. */
    public fun lastError(): String = nativeLastError()

    private var hostDispatchFn: ((Int, String) -> String)? = null

    /**
     * Registers the host bridge: native `rot_host_call(id, args)`
     * reaches [dispatch] through the JNI trampoline. The engine
     * wires this to `AotHostBridge.dispatch(registry, signatures,
     * id, argsJson)` from rotlang-vm, so Android and desktop share
     * the exact marshaling and registry checks. Call before [init]
     * when the initializer calls host functions.
     */
    public fun registerHost(dispatch: (Int, String) -> String): Boolean {
        hostDispatchFn = dispatch
        return nativeRegisterHost() == 0
    }

    /** Bridge entry called from native code via JNI; do not call directly. */
    public fun hostDispatch(
        id: Int,
        argsJson: String,
    ): String =
        hostDispatchFn?.invoke(id, argsJson)
            ?: "{\"error\":\"no host dispatch registered in Kotlin loader\"}"

    private external fun nativeInit(): Int

    private external fun nativeCallMain(): String

    private external fun nativeLastError(): String

    private external fun nativeRegisterHost(): Int

    public companion object {
        /** ABI version this loader expects (matches the generated shim). */
        public const val EXPECTED_ABI_VERSION: Int = 1

        /**
         * Loads `lib<name>.so` from the APK's native library directory
         * and verifies the ABI version. Returns null on any load or ABI
         * problem (the reason is in [lastLoadError] for diagnostics).
         */
        public fun loadLibrary(name: String): AotNativeLibrary? =
            try {
                System.loadLibrary(name)
                val version = nativeAbiVersion()
                if (version != EXPECTED_ABI_VERSION) {
                    lastLoadError = "AOT ABI mismatch: library reports $version, loader expects $EXPECTED_ABI_VERSION"
                    null
                } else {
                    AotNativeLibrary(name, version)
                }
            } catch (error: UnsatisfiedLinkError) {
                lastLoadError = "could not load library '$name': ${error.message}"
                null
            }

        /** Reason the last [loadLibrary] returned null, if any. */
        public var lastLoadError: String? = null
            private set

        @JvmStatic
        private external fun nativeAbiVersion(): Int
    }
}
