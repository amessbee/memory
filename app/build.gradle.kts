import java.net.URI
import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

// --- On-device speaker recognition -------------------------------------------------------------
// sherpa-onnx (Apache-2.0) runs two small models on the phone: Silero VAD (MIT) finds speech, and
// 3D-Speaker CAM++ (Apache-2.0) turns stretches of speech into voiceprints. They are downloaded once,
// at build time, from the official GitHub releases, checked against pinned SHA-256 sums and packed
// into the APK. The app has no INTERNET permission, so nothing it does can go online.
data class MlFile(val path: String, val url: String, val sha256: String)

val mlDir = rootProject.file("ml") // git-ignored download cache
val sherpaReleases = "https://github.com/k2-fsa/sherpa-onnx/releases/download"
val sherpaAar = "sherpa-onnx-static-link-onnxruntime-2.0.3.aar"
val mlFiles = listOf(
    MlFile(sherpaAar, "$sherpaReleases/v2.0.3/$sherpaAar", "7744a3a8f08f017d59c2d8ed8d9b700345561f5abe9f4e06dc6eaef3a0b977b4"),
    MlFile(
        "assets/ml/silero_vad_v5.onnx",
        "$sherpaReleases/asr-models/silero_vad_v5.onnx",
        "6b99cbfd39246b6706f98ec13c7c50c6b299181f2474fa05cbc8046acc274396",
    ),
    MlFile(
        "assets/ml/speaker_campplus.onnx",
        "$sherpaReleases/speaker-recongition-models/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx",
        "53cab20ba8f2eb2f6e2d89ecc18e88ef3222169b61b4419cbc13666744a4574b",
    ),
)

// Runs while Gradle configures the project (including Android Studio's sync), so the library is
// there before anything compiles against it. Files already downloaded are not fetched again.
for (file in mlFiles) {
    val target = File(mlDir, file.path)
    if (target.isFile) continue
    target.parentFile.mkdirs()
    logger.lifecycle("Downloading ${target.name} (one time, ${file.url.substringBefore("/releases")})")
    val partial = File(target.path + ".part")
    URI(file.url).toURL().openStream().use { input -> partial.outputStream().use { input.copyTo(it) } }
    val actual = MessageDigest.getInstance("SHA-256").digest(partial.readBytes()).joinToString("") { "%02x".format(it) }
    if (actual != file.sha256) {
        partial.delete()
        throw GradleException("Checksum mismatch for ${file.url}: expected ${file.sha256}, got $actual")
    }
    check(partial.renameTo(target)) { "Could not move ${partial.name} into place" }
}

android {
    namespace = "com.mudassir.memory"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.mudassir.memory"
        minSdk = 29
        targetSdk = 35
        versionCode = 3
        versionName = "1.2"
        // The speech models' native code is large; this phone (and Apple-silicon emulators) are 64-bit ARM.
        ndk { abiFilters += "arm64-v8a" }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    sourceSets["main"].assets.directories.add(File(mlDir, "assets").path)
    // A test conversation for the on-device speaker test (not in git; the test skips without it).
    sourceSets["androidTest"].assets.directories.add(File(mlDir, "test-assets").path)
    androidResources {
        // Loaded straight from the APK; compressing them saves almost nothing.
        noCompress += "onnx"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Personal sideloaded app: sign release builds with the debug key so they install directly.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
    }
}

// AGP 9 compiles Kotlin itself; the Compose plugin pins the Kotlin version (see libs.versions.toml).
kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    implementation(files(File(mlDir, sherpaAar)))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.kotlinx.coroutines.android)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
}
