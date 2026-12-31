pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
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
    "telemetry",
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
