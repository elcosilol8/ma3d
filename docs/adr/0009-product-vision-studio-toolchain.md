# ADR-0009: Product vision — Ma3d Studio, Toolchain, plugins, LSP

Date: 2026-12-31. Status: accepted (Emanuel's product vision).

Ma3d aims to be a serious engine that can compete with Godot. The
product pieces are:

1. **Android runtime** using AndroidX Jetpack **GameActivity** for the
   game activity.
2. **Ma3d Studio**: the editor as a desktop app and also on Android.
3. **Ma3d Toolchain**: the CLI Studio uses, complete and packageable.
4. **Gradle plugin** for Ma3d/Rotlang projects, usable from the
   terminal and from JetBrains IDEs, plus JetBrains IDE plugin/support
   if needed.
5. **Rotlang LSP**: complete language server for editors (stdio).

Wave priorities: GameActivity in android-app with emulator CI,
packageable toolchain CLI, Gradle plugin with tests (build/cook/run/
check Rotlang tasks), real stdio LSP, and Studio as the product name
of the Compose editor. All through stacked PRs with green CI.
