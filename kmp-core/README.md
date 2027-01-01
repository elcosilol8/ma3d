# kmp-core

Kotlin Multiplatform core of Ma3d: the deterministic, platform-neutral
primitives the rest of the engine builds on.

## Layout

- `src/commonMain` — pure common code, no platform APIs:
  - `Fixed.kt` — Q16.16 fixed-point math, deterministic trig/log/exp,
    `FixedVec2`/`FixedVec3` for lockstep simulation.
  - `Rng.kt` — SplitMix64, xoshiro256**, PCG32 and a counter-based RNG.
    Same seed, same stream, every platform.
  - `Collections.kt` — ring buffer, stable priority queue, sparse set/map,
    bitset and an open-addressing int map with reproducible iteration order.
  - `TimeAndHash.kt` — tick time, fixed-step accumulator, FNV-1a/Murmur
    stable hashing, CRC-32, incremental state hasher.
  - `Binary.kt` — explicit-byte-order writer/reader, varints, checksummed
    frames, bit packing with quantized values.
  - `Platform.kt` — the only `expect` declarations: platform name,
    endianness and a monotonic clock for profiling (never for simulation).
- `src/jvmMain` — JVM actuals plus `ByteBuffer` bridges and a frame pacer.
- `InputActions.kt` — action-based input model shared by desktop and
  Android (bindings, contexts, remapping with conflict policies,
  evaluator, axis shaping, remap capture). Gameplay reads actions, never
  raw keys.
- `PlatformTargets.kt` — rollout model as data: desktop + Android first
  (GameActivity), web after, iOS final; Android API capabilities, renderer
  selection, quality tiers, zero-telemetry privacy contract, save slots.
- `VirtualInput.kt` — portable virtual touch controls (safe-area layout,
  multitouch runtime), control glyphs per device family, stick shaping
  (dead zones/curves), radial menus and haptic pattern compilation.
- `XrReadiness.kt` — OpenXR-ready architecture as data: session lifecycle,
  reference spaces/play area, view/swapchain negotiation, pose prediction,
  action sets with suggested bindings, comfort vignette/snap turn,
  foveation policy and hand-gesture detection. No headset required to test.
- `src/androidMain` — Android actuals, prepared but **not compiled** (see
  Targets).
- `src/androidUnitTest` / `src/androidInstrumentedTest` — Android tests,
  ready to run the moment the target is enabled (see below).
- `src/commonTest` / `src/jvmTest` — tests; common tests run on the JVM
  target today and will run on every future target unchanged.

## Targets

`jvm()` is always enabled; `js`/`wasmJs` (and gated `linuxX64`) compile in
CI with `-Pma3d.kmp.extraTargets=true`.

The Android target is **prepared, not enabled** (waves 5-6, honest
status): `androidTarget` needs the Android Gradle Plugin plus an Android
SDK. AGP is not in the version catalog (only `kotlin-android` is pinned)
and the build VM has no SDK, so enabling it now would break the main
build for everyone. The `androidMain` actuals are complete (all four
`expect`s), and `androidUnitTest`/`androidInstrumentedTest` are written.
Passing `-Pma3d.kmp.androidTargets=true` today fails configuration with a
pointer here, instead of silently doing nothing.

### Enabling the Android target (integrator diff, exact)

1. `gradle/libs.versions.toml` — pin AGP (same version android-app uses):

   ```toml
   [versions]
   agp = "8.5.2"
   [plugins]
   android-library = { id = "com.android.library", version.ref = "agp" }
   ```

2. Root `build.gradle.kts` — declare the plugin once so sibling modules
   share one classloader (same fix the native target needs):

   ```kotlin
   plugins {
       alias(libs.plugins.kotlin.multiplatform) apply false
       alias(libs.plugins.kotlin.jvm) apply false
       alias(libs.plugins.android.library) apply false
   }
   ```

3. `kmp-core/build.gradle.kts` — apply AGP gated on the property + SDK, so
   the offline/no-SDK build is unchanged. A `plugins {}` block cannot be
   conditional, so the safe pattern is: only add the alias line below in
   the same change that adds AGP to the catalog, and gate the *target*:

   ```kotlin
   plugins {
       alias(libs.plugins.kotlin.multiplatform)
       alias(libs.plugins.android.library) // integrator: add with catalog AGP
   }

   val androidTargets: Boolean =
       providers.gradleProperty("ma3d.kmp.androidTargets")
           .map { it.toBoolean() }.getOrElse(false)
   val sdkDir: String? =
       providers.environmentVariable("ANDROID_HOME").orNull
           ?: providers.environmentVariable("ANDROID_SDK_ROOT").orNull

   // Inside kotlin { }:
   if (androidTargets) {
       check(sdkDir != null) { "ma3d.kmp.androidTargets=true needs ANDROID_HOME" }
       androidTarget {
           publishLibraryVariants("release")
       }
   }

   // Top level, only meaningful with the target on:
   if (androidTargets) {
       android {
           namespace = "dev.ma3d.kmp"
           compileSdk = 34
           defaultConfig { minSdk = 24 }
           compileOptions {
               sourceCompatibility = JavaVersion.VERSION_17
               targetCompatibility = JavaVersion.VERSION_17
           }
       }
   }
   ```

   Caveat: applying `com.android.library` makes Gradle resolve AGP even
   when `androidTargets=false`, so the offline local-maven seed must gain
   AGP (and its deps) in the same change, or configuration breaks offline.
   That is why this lane did not apply it: catalog/settings/CI are
   integrator-owned. `settings.gradle.kts` needs no change (`:kmp-core`
   is already included); the standalone `android-app` build is untouched.

4. `.github/workflows/ci.yml` — extend the `android` job (SDK present):

   ```yaml
   - name: KMP Android target (compile + unit tests)
     run: ./gradlew -Pma3d.kmp.androidTargets=true :kmp-core:compileKotlinAndroid :kmp-core:testDebugUnitTest --console=plain
   # inside the emulator step script, after connectedDebugAndroidTest:
   #   ../gradlew -Pma3d.kmp.androidTargets=true :kmp-core:connectedDebugAndroidTest --console=plain
   ```

Until that lands, Android behavior of this module is verified through
the common tests on JVM (the same code Android will run) plus the
platform-android models and the android-app GameActivity lane — not by
compiling `androidMain` itself. That remains the honest gap.

## Determinism contract

Everything in `commonMain` except `monotonicNanos()` is a pure function of
its inputs, computed with integer arithmetic where floating point could
differ between platforms. That is what replay, lockstep networking and
cross-platform state hashing rely on.
