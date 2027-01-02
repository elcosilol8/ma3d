# Ma3d Android runtime (GameActivity)

The Android runtime of Ma3d, built on **AndroidX Jetpack GameActivity**
(`androidx.games:games-activity:3.0.5`) per ADR-0009 — Ma3d aims to
compete with Godot, and GameActivity is the activity/surface/input
foundation Android games are expected to use. This is a standalone
Gradle build (its own `settings.gradle.kts`), deliberately not part of
the root engine build: it needs the Android SDK and Google Maven.

## What is here

- `MainActivity : GameActivity` — surface callbacks
  (`surfaceCreated/Changed/Destroyed/RedrawNeeded`, the
  `SurfaceHolder.Callback2` methods), lifecycle, Choreographer frame
  loop, touch → gesture translation, gamepad buttons/sticks/triggers/
  hat, immersive mode, keep-screen-on, preferred refresh rate. Two
  artifact quirks matter: the Java class is
  `com.google.androidgamesdk.GameActivity` (no `androidx.games.*`
  class exists), and it extends `AppCompatActivity` while the
  games-activity POM declares no dependencies, so
  `androidx.appcompat:appcompat:1.7.0` is an explicit dependency and
  the manifest theme is `Theme.AppCompat.NoActionBar`.
- `app/src/main/cpp` — GameActivity cannot run without a native
  library: its `onCreate` loads `libmain.so` (`android.app.lib_name`)
  and calls `initializeNativeCode`, throwing `UnsatisfiedLinkError`
  when it is missing. A minimal `android_main` pumps glue events for
  the activity lifetime, linked against the prefab
  `game-activity_static` module inside the AAR; the engine logic is
  Kotlin until the native GPU presenter grows in the same library.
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
- `CompleteInput` + `GameInput` — every event family GameActivity can
  deliver (multitouch with historical batches, stylus pressure/tilt/
  hover, mouse buttons/wheel, hardware keyboard with modifiers,
  gamepad sticks/triggers/hat/buttons) is translated by
  `CompleteInputTranslator`, queued per frame in `InputFrameQueue`
  (edges survive press+release between frames) and consumed by
  `GameInputConsumer`: WASD/sticks/virtual touch stick pan, triggers/
  wheel/bumpers zoom, space/A/mouse bursts, start/escape pauses,
  back/B cancels. Focus loss, pause, surface destruction and input
  device removal clear all held input (no stuck keys).
- `TalkBackHost` — the game surface exposes a virtual view hierarchy
  to TalkBack through an `AccessibilityNodeProvider` on the decor
  view: heading, live-region status, Burst and Pause/Resume buttons
  and a Zoom slider (click/scroll/set-progress actions mutate the
  scene), accessibility focus tracking, and polite/assertive
  announcements in English and Spanish by device locale.
- Lifecycle: scene state survives recreation via saved instance
  state, predictive back is registered on API 33+, configuration
  changes (locale/font scale/ui mode) refresh semantics in place,
  and `onTrimMemory` sheds transient input state under pressure.

## Real-device limits

No physical device is available in CI. Emulator tests
(`MainActivityWiringTest`, `CompleteInputInstrumentedTest`) prove
event plumbing with real `MotionEvent`/`KeyEvent` objects, TalkBack
node materialization and actions, and scene effects. They cannot
prove physical properties: stylus tilt/pressure curves, gyro bias,
haptic strength, gamepad rumble, Bluetooth hotplug timing, or
TalkBack speech timing with a real screen reader enabled. Those
remain real-device checks before release.

Unit tests for the pure logic live in `app/src/test` (run anywhere);
emulator tests in `app/src/androidTest` verify the real GameActivity
launches, gets a renderable surface and survives pause/recreate.

## Build & test

Requires JDK 17+ (21 supported) and the Android SDK (`ANDROID_HOME`),
compileSdk/targetSdk 34, minSdk 24, NDK 26.3.11579264 and CMake
3.22.1 (both pinned in `app/build.gradle.kts`; AGP downloads them when
the SDK does not have them):

```sh
cd android-app
../gradlew :app:assembleDebug            # APK
../gradlew :app:testDebugUnitTest        # JVM unit tests
../gradlew :app:connectedDebugAndroidTest # emulator/device tests
```

(`ma3d doctor` from the toolchain reports whether the SDK is set up.)

## Integrator requests (shared files, not touched by this lane)

1. **Version catalog** (`gradle/libs.versions.toml`): games-activity
   and appcompat are catalogued; the dependencies are still declared
   directly in `app/build.gradle.kts`, since android-app does not
   consume the root catalog.
2. **local-maven prefetch**: `androidx.games:games-activity:3.0.5`,
   `androidx.appcompat:appcompat:1.7.0` (and their transitive deps)
   are not in `~/workspace/local-maven`, so this module cannot resolve
   offline in the current VM; prefetch them like the other deps
   (ADR-0003) to make `assembleDebug` work offline.
3. **CI emulator job**: run `:app:assembleDebug`,
   `:app:testDebugUnitTest` and `:app:connectedDebugAndroidTest` on an
   emulator (API 34) — ADR-0009 asks for GameActivity with emulator CI.
4. **Settings**: android-app stays a standalone build; only include it
   in the root build if CI provisions the SDK for every job.
