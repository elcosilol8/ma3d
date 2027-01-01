pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        // Android Gradle Plugin (kmp-core androidTarget gate).
        google()
    }
}

dependencyResolutionManagement {
    // PREFER_SETTINGS (not FAIL_ON_PROJECT_REPOS): Kotlin/JS Node provisioning
    // adds its nodejs.org distributions repository at project level.
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        mavenCentral()
        google()
    }
}

rootProject.name = "ma3d"

includeBuild("build-logic")

include(
    "math",
    "ecs",
    "core",
    "render",
    "assets",
    "rotlang",
    "editor",
    "testkit",
    "render-pbr",
    "platform-jvm",
    "physics",
    "rotlang-vm",
    "audio",
    "i18n",
    "a11y",
    "cli",
    "bench",
    "content",
    "gameplay",
    "platform-android",
    "net",
    "rotlang-stdlib",
    "animation",
    "samples:hello-engine",
    "samples:vertical-slice",
    "samples:ui-hud",
    "gpu-lwjgl",
    "kmp-core",
    "editor-gui",
    "samples:arena-game",
    "samples:puzzle-game",
    "native-core",
)

// KMP Android gate: AGP must be applied to kmp-core BEFORE its build
// script applies Kotlin Multiplatform, or the KMP plugin cannot infer
// the AGP version. Applying it here (only with the gate property set,
// CI android job) keeps no-SDK builds untouched.
gradle.beforeProject {
    if (name == "kmp-core" &&
        gradle.startParameter.projectProperties["ma3d.kmp.androidTargets"] == "true"
    ) {
        pluginManager.apply("com.android.library")
    }
}
