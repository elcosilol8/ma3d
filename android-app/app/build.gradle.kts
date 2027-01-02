plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.ma3d.android"
    compileSdk = 34
    // Pinned so CI does not drift with the runner image; AGP downloads
    // this NDK when the runner does not preinstall it.
    ndkVersion = "26.3.11579264"
    defaultConfig {
        applicationId = "dev.ma3d.android"
        minSdk = 24
        targetSdk = 34
        versionCode = 2
        versionName = "0.2"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        externalNativeBuild {
            cmake {
                // The prefab game-activity_static module is built
                // against c++_shared (see its abi.json); the app must
                // use the same STL or prefab linking fails.
                arguments += "-DANDROID_STL=c++_shared"
            }
        }
    }
    // GameActivity requires a native library (its onCreate loads
    // libmain.so and calls initializeNativeCode, throwing
    // UnsatisfiedLinkError without it), so the minimal android_main
    // in src/main/cpp is part of the app, linked against the prefab
    // module shipped inside the games-activity AAR.
    buildFeatures {
        prefab = true
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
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
    // surface and input plumbing. Mirrored in gradle/libs.versions.toml
    // (androidx-games-activity); declared directly here because
    // android-app is a standalone build that does not consume the root
    // catalog. Note the Java class is
    // com.google.androidgamesdk.GameActivity: the artifact ships no
    // androidx.games.* class despite its Maven coordinates.
    implementation("androidx.games:games-activity:3.0.5")
    // GameActivity extends AppCompatActivity (and uses androidx.core
    // WindowInsetsCompat), but the games-activity POM declares no
    // dependencies at all, so appcompat must be explicit or neither
    // compilation nor launch works. 1.7.0 is the newest release whose
    // AAR metadata allows compileSdk 34 (minCompileSdk=34).
    implementation("androidx.appcompat:appcompat:1.7.0")
    testImplementation("junit:junit:4.13.2")
    // Pure-logic unit tests use kotlin.test assertions on JUnit4.
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit:2.0.21")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
}
