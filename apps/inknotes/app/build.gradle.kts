// SPDX-License-Identifier: AGPL-3.0-only
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.bookedos.inknotes"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.bookedos.inknotes"
        minSdk = 30
        targetSdk = 36
        versionCode = 4
        versionName = "0.1.3"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // The recognition engine ships four ABIs and this device is one of them. Carrying the
        // other three costs about 14 MB of APK for code that can never run here.
        ndk { abiFilters += "arm64-v8a" }
    }

    buildTypes {
        release { isMinifyEnabled = false }
        debug {
            isMinifyEnabled = false
            // Not debuggable since 2026-10-02 ("Yes for all"): Android runs a debuggable app in a slow mode and
            // never compiles it. Same build type, same key, so it installs over the app and keeps its data; after an
            // install: `cmd package compile -m speed -f com.bookedos.inknotes`. run-as no longer works on it
            // (tools/appdata.sh reaches its data as root).
            //   -Pdebuggable=true   a debuggable build (the one installed until 2026-10-01), for a debugger or run-as
            isDebuggable = (project.findProperty("debuggable") as String?)?.toBoolean() ?: false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" } }
    // the handwriting model is read whole into memory; stored, it is not inflated on every start
    androidResources { noCompress += "onnx" }

    // The geometry that decides where ink goes, which strokes an eraser hits and where a line of
    // writing ends is all built on android.graphics. Robolectric runs it for real on this machine,
    // so those tests do not need the device to be awake and unlocked to say anything.
    testOptions { unitTests { isIncludeAndroidResources = true; isReturnDefaultValues = true } }
}

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

// The handwriting model, PP-OCRv6 medium (PaddlePaddle, Apache-2.0; assets/hwr/NOTICE.txt), is 76 MB: the public tree
// does not carry it, this task fetches it from its upstream release, the ONNX export at a fixed Hugging Face revision,
// and keeps it only when its SHA-256 is the pinned one. A file already in place with the pinned hash is used as it is,
// with no network (offline builds); one with any other hash stops the build rather than being replaced quietly.
//   ./gradlew fetchOcrModel     (runs before every build by itself)
val ocrModelUrl = "https://huggingface.co/PaddlePaddle/PP-OCRv6_medium_rec_onnx/resolve/50c7eacafc52fa7bcf4194e8cd08e46f8558504b/inference.onnx"
val ocrModelSha256 = "9c09abf0957f7968c7586464b7397b84ad2387a0497a351af40e9acc71b673ba"
val ocrModelFile = layout.projectDirectory.file("src/main/assets/hwr/pp-ocrv6-medium-rec.onnx").asFile
val fetchOcrModel by tasks.registering {
    group = "build setup"
    description = "Fetch the PP-OCRv6 medium handwriting model from upstream and check its SHA-256 pin"
    outputs.file(ocrModelFile)
    outputs.upToDateWhen { false }   // the check itself is cheap next to a 76 MB download, and must always run
    doLast {
        fun sha256(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { input -> val buf = ByteArray(1 shl 20); while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) } }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
        if (ocrModelFile.isFile) {
            val have = sha256(ocrModelFile)
            if (have == ocrModelSha256) { logger.info("OCR model in place, pin ok"); return@doLast }
            throw GradleException("${ocrModelFile.name} has SHA-256 $have, not the pinned $ocrModelSha256: remove it to fetch the pinned one")
        }
        val tmp = File(temporaryDir, "model.part")
        logger.lifecycle("fetching the OCR model from $ocrModelUrl")
        URI(ocrModelUrl).toURL().openStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
        val got = sha256(tmp)
        if (got != ocrModelSha256) { tmp.delete(); throw GradleException("the downloaded OCR model has SHA-256 $got, not the pinned $ocrModelSha256") }
        ocrModelFile.parentFile.mkdirs()
        Files.move(tmp.toPath(), ocrModelFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        logger.lifecycle("OCR model fetched, pin ok")
    }
}
tasks.named("preBuild") { dependsOn(fetchOcrModel) }

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.coroutines.android)

    // Handwriting recognition: ONNX Runtime (MIT), a JNI call into an engine inside this APK that reads the model
    // in assets/hwr. Its Android build brings usage reporting to Microsoft with it, on by default: the manifest
    // takes out what starts it and every network permission, and App switches it off.
    implementation(libs.onnxruntime.android)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
