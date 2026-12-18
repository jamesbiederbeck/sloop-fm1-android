import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// ABIs to build: arm64-v8a for phones and tablets, x86_64 for Android Studio's emulator.
// One only: -PfmAbis=arm64-v8a. The NDK: -PndkVer=25.2.9519653 (any r25 or later works).
val abis: List<String> = (findProperty("fmAbis") as String? ?: "arm64-v8a,x86_64").split(",").map { it.trim() }

android {
    namespace = "dev.sloopnative"
    compileSdk = 35
    ndkVersion = (findProperty("ndkVer") as String?) ?: "27.2.12479018"

    defaultConfig {
        applicationId = "dev.sloopnative"
        minSdk = 26                  // AAudio
        targetSdk = 35
        versionCode = 1
        versionName = "2.8.5-native.1"
        ndk { abiFilters += abis }
        externalNativeBuild { cmake { arguments += "-DANDROID_STL=none" } }
    }

    externalNativeBuild {
        cmake { path = file("src/main/cpp/CMakeLists.txt") }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // signed with the debug key so a release build installs straight away; use your own
            // signingConfig to publish
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }
