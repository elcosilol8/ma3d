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
)
