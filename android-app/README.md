# Ma3d Android runtime (GameActivity)

The Android runtime of Ma3d, built on **AndroidX Jetpack GameActivity**
(`androidx.games:games-activity:3.0.5`) per ADR-0009 — Ma3d aims to
compete with Godot, and GameActivity is the activity/surface/input
foundation Android games are expected to use. This is a standalone
Gradle build (its own `settings.gradle.kts`), deliberately not part of
the root engine build: it needs the Android SDK and Google Maven.

## What is here

- `MainActivity : GameActivity` — surface callbacks
  (`onSurfaceCreated/Changed/Destroyed/RedrawNeeded`), lifecycle,
  Choreographer frame loop, touch → gesture translation, gamepad
  buttons/sticks/triggers/hat, immersive mode, keep-screen-on,
  preferred refresh rate. No native library is declared yet
  (`android.app.lib_name` absent): the runtime is Kotlin; adding the
  meta-data plus the renderer `.so` is the only change when the native
  GPU presenter lands.
- `AndroidRuntime` — pure state machine joining activity lifecycle and
  surface lifecycle; rendering only while RESUMED with a live surface.
- `FrameClock` — fixed-timestep accumulator (60 Hz default) with a
  spiral-of-death guard; display rate never changes gameplay speed.
- `Input` — multi-touch tracker + gesture recognizer (tap, long press,
  drag, pinch scale/rotation, swipe) and gamepad state with radial
  dead zone. Pure Kotlin, JVM-tested.
- `DemoScene` — deterministic seeded scene (orbiting bodies, touch
  attractor, tap burst, pinch zoom, swipe impulse) producing a draw
  list; proves surface + input + simulation end to end.
- `SoftwareRenderer` — interprets the draw list onto a locked Canvas;
  the GPU presenter replaces it behind the same boundary.
- `DisplayPolicy` — immersive/refresh-rate/render-scale rules, pure.

Unit tests for the pure logic live in `app/src/test` (run anywhere);
emulator tests in `app/src/androidTest` verify the real GameActivity
launches, gets a renderable surface and survives pause/recreate.

## Build & test

Requires JDK 17+ (21 supported) and the Android SDK (`ANDROID_HOME`),
compileSdk/targetSdk 34, minSdk 24:

```sh
cd android-app
./gradlew :app:assembleDebug            # APK
./gradlew :app:testDebugUnitTest        # JVM unit tests
./gradlew :app:connectedDebugAndroidTest # emulator/device tests
```

(`ma3d doctor` from the toolchain reports whether the SDK is set up.)

## Integrator requests (shared files, not touched by this lane)

1. **Version catalog** (`gradle/libs.versions.toml`): add
   `games-activity = "3.0.5"` and
   `androidx-games-activity = { module = "androidx.games:games-activity", version.ref = "games-activity" }`
   (plus `androidx-test-*`/`junit` entries if the catalog should cover
   android-app), per Emanuel's rule that every library is catalogued.
   The dependency is declared directly in `app/build.gradle.kts` until
   then, since android-app does not consume the root catalog.
2. **local-maven prefetch**: `androidx.games:games-activity:3.0.5`
   (and its transitive `androidx.activity`/`androidx.core` deps) is
   not in `~/workspace/local-maven`, so this module cannot resolve
   offline in the current VM; prefetch it like the other deps
   (ADR-0003) to make `assembleDebug` work offline.
3. **CI emulator job**: run `:app:assembleDebug`,
   `:app:testDebugUnitTest` and `:app:connectedDebugAndroidTest` on an
   emulator (API 34) — ADR-0009 asks for GameActivity with emulator CI.
4. **Settings**: android-app stays a standalone build; only include it
   in the root build if CI provisions the SDK for every job.
