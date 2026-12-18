import org.gradle.internal.os.OperatingSystem
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// The ABIs the Rust library is built for, and their Rust targets and NDK clang prefixes.
// arm64-v8a: phones and tablets (the emulator's AArch64 JIT). x86_64: Android Studio's emulator
// (the x86-64 JIT). Build one with -PfmAbis=arm64-v8a.
val abis: List<String> = (findProperty("fmAbis") as String? ?: "arm64-v8a,x86_64").split(",").map { it.trim() }
val rustTargets = mapOf("arm64-v8a" to "aarch64-linux-android", "x86_64" to "x86_64-linux-android")
val minSdkLevel = 26 // AAudio

android {
    namespace = "dev.fm1port"
    compileSdk = 35
    ndkVersion = (findProperty("ndkVer") as String?) ?: "27.2.12479018"

    defaultConfig {
        applicationId = "dev.fm1port"
        minSdk = minSdkLevel
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += abis }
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
    sourceSets["main"].jniLibs.srcDir(layout.buildDirectory.dir("rustJniLibs"))
}

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

// ---- the Rust library (../native), built with cargo and the NDK's clang as its linker
val nativeDir = rootProject.file("native")

fun ndkHostTag(): String {
    val os = OperatingSystem.current()
    return when {
        os.isWindows -> "windows-x86_64"
        os.isMacOsX -> "darwin-x86_64"
        else -> "linux-x86_64"
    }
}

// cargo: -PcargoBin=..., else $CARGO, else ~/.cargo/bin/cargo (an IDE started from the desktop
// often has no ~/.cargo/bin on its PATH), else whatever "cargo" the PATH finds
val cargoBin: String = (findProperty("cargoBin") as String?)
    ?: System.getenv("CARGO")
    ?: File(System.getProperty("user.home"), ".cargo/bin/cargo" + if (OperatingSystem.current().isWindows) ".exe" else "")
        .takeIf { it.exists() }?.path
    ?: "cargo"

val cargoTasks = abis.map { abi ->
    val target = rustTargets[abi] ?: error("no Rust target for ABI $abi")
    tasks.register<Exec>("cargoBuild-$abi") {
        group = "build"
        description = "Builds libfm1android.so for $abi with cargo"
        inputs.dir(nativeDir.resolve("src"))
        inputs.dir(rootProject.file("third_party"))
        inputs.file(nativeDir.resolve("Cargo.toml"))
        val out = layout.buildDirectory.file("rustJniLibs/$abi/libfm1android.so")
        outputs.file(out)
        workingDir = nativeDir
        doFirst {
            val ndk = android.ndkDirectory
            val ext = if (OperatingSystem.current().isWindows) ".cmd" else ""
            val linker = ndk.resolve("toolchains/llvm/prebuilt/${ndkHostTag()}/bin/$target$minSdkLevel-clang$ext")
            check(linker.exists()) { "no NDK linker at $linker (install NDK ${android.ndkVersion})" }
            val envTarget = target.uppercase().replace('-', '_')
            environment("CARGO_TARGET_${envTarget}_LINKER", linker.absolutePath)
            environment("CC_${target.replace('-', '_')}", linker.absolutePath)
        }
        commandLine(cargoBin, "build", "--release", "--target", target, "--lib")
        doLast {
            copy {
                from(nativeDir.resolve("target/$target/release/libfm1android.so"))
                into(layout.buildDirectory.dir("rustJniLibs/$abi"))
            }
        }
    }
}
tasks.named("preBuild") { dependsOn(cargoTasks) }
