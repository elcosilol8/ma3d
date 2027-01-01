# Kotlin bindings for the native core

`src/main/kotlin/dev/ma3d/nativecore/NativeCore.kt` is ready to be
wired as a Gradle module by the coordinator (this lane does not touch
`settings.gradle.kts` or existing modules). Suggested wiring:

1. New module `:native-core` (or fold into `platform-jvm` +
   `platform-android` twins like `AotNativeLibrary`): source set =
   this directory, no dependencies beyond the Kotlin stdlib.
2. Desktop: CI builds `cargo build --release -p ma3d-native` per OS
   and ships `libma3d_native.so` / `ma3d_native.dll` /
   `libma3d_native.dylib` next to the runtime; load with
   `NativeCore.load(path)` or `loadLibrary("ma3d_native")`.
3. Android: `cargo build --release -p ma3d-native --target
   aarch64-linux-android` (and `x86_64-linux-android` for emulators),
   `.so` files into `jniLibs/<abi>/`, `loadLibrary("ma3d_native")`
   from the GameActivity host. See `native/CI.md`.
4. Fallback policy: if loading fails (unsupported platform, ABI
   mismatch), the engine keeps the pure-Kotlin implementations —
   they remain the reference and the equivalence vectors guarantee
   both paths agree. Log the typed `Failed.reason`, never crash.

All `external fun`s live in `NativeCore`'s companion object so the
JNI symbol names are uniformly
`Java_dev_ma3d_nativecore_NativeCore_*`, matching the Rust shim.
Handle wrappers (`NativeBiquad`, `NativePhysicsWorld`,
`NativeEcsWorld`) are `AutoCloseable` and double-close safe.

Verification status: the JNI exports were exercised from a Java
harness with the same class/method signatures on this machine
(see the wave-7 lane report); compiling this Kotlin file itself is
part of coordinator integration (Gradle), since this lane does not
run Gradle.
