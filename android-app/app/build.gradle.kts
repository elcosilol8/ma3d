plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.ma3d.android"
    compileSdk = 34
    defaultConfig {
        applicationId = "dev.ma3d.android"
        minSdk = 24
        targetSdk = 34
        versionCode = 2
        versionName = "0.2"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // No NDK/native code yet: GameActivity runs without a native
        // library (no android.app.lib_name meta-data). When the GPU
        // presenter lands, add ndk { abiFilters } + externalNativeBuild
        // here and the meta-data in the manifest.
    }
    buildTypes {
        release {
            isMinifyEnabled = false
        }
        debug {
            isDebuggable = true
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
        // Same explicit-API discipline as the engine modules.
        freeCompilerArgs += listOf("-Xexplicit-api=strict")
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
    testOptions {
        unitTests {
            isReturnDefaultValues = false
        }
    }
}

dependencies {
    // AndroidX Jetpack GameActivity (ADR-0009): the game activity,
    // surface and input plumbing. Declared here in the module build
    // file because android-app is a standalone build; integrator:
    // please mirror in gradle/libs.versions.toml as
    //   games-activity = "3.0.5"
    //   androidx-games-activity = { module = "androidx.games:games-activity", version.ref = "games-activity" }
    // and prefetch it into local-maven for offline builds.
    implementation("androidx.games:games-activity:3.0.5")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
}
