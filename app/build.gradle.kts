plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val rustDir = rootProject.file("rust")
val jniDir = layout.buildDirectory.dir("rustJniLibs").get().asFile
val bindingsDir = layout.buildDirectory.dir("generated/uniffi").get().asFile
val keystore: String? = System.getenv("KEYSTORE_FILE")
// GitHub Actions passes its run number; local builds are 1.
val buildNumber: Int = System.getenv("VERSION_CODE")?.toIntOrNull() ?: 1

android {
    namespace = "io.github.parsainnerd.filemanager"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "io.github.parsainnerd.filemanager"
        minSdk = 26
        targetSdk = 36
        versionCode = buildNumber
        versionName = "0.1.$buildNumber"
        ndk { abiFilters += "arm64-v8a" }
    }
    signingConfigs {
        if (!keystore.isNullOrEmpty()) create("release") {
            storeFile = file(keystore)
            storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = System.getenv("KEY_ALIAS")
            keyPassword = System.getenv("KEY_PASSWORD")
        }
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }
    buildFeatures { compose = true }
    // Native libraries stay uncompressed in the APK and are not unpacked on install.
    packaging { jniLibs { useLegacyPackaging = false } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets["main"].jniLibs.srcDir(jniDir)
    sourceSets["main"].kotlin.directories.add(bindingsDir.absolutePath)
}

kotlin { jvmToolchain(17) }

val ndkDir = androidComponents.sdkComponents.ndkDirectory

// Native library for the phone (always a release build).
val cargoAndroid = tasks.register<Exec>("cargoAndroid") {
    workingDir = rustDir
    commandLine(
        "cargo", "ndk", "-t", "arm64-v8a", "--platform", "26", "-o", jniDir.absolutePath,
        "build", "--release", "--locked", "--lib",
    )
    doFirst { environment("ANDROID_NDK_HOME", ndkDir.get().asFile.absolutePath) }
}

// Host build keeps the symbols UniFFI reads (the release build strips them).
val cargoHost = tasks.register<Exec>("cargoHost") {
    workingDir = rustDir
    commandLine("cargo", "build", "--locked", "--lib")
}

val uniffiBindings = tasks.register<Exec>("uniffiBindings") {
    dependsOn(cargoHost)
    workingDir = rustDir
    commandLine(
        "cargo", "run", "--locked", "--bin", "uniffi-bindgen", "--", "generate",
        "--library", "target/debug/${System.mapLibraryName("filecore")}",
        "--language", "kotlin", "--no-format", "--out-dir", bindingsDir.absolutePath,
    )
}

tasks.named("preBuild") { dependsOn(cargoAndroid, uniffiBindings) }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.09.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("net.java.dev.jna:jna:5.17.0@aar")
    // Installs src/main/baseline-prof.txt for apps that did not come from Play.
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
}
