// SPDX-License-Identifier: AGPL-3.0-only
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.bookedos.files"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.bookedos.files"
        // Built for BookedOS on the Go 7 and baked into its image. Nothing older ever runs it.
        minSdk = 34
        targetSdk = 36
        versionCode = 7
        versionName = "0.1.4"
    }

    buildTypes {
        release { isMinifyEnabled = false }
        debug {
            isMinifyEnabled = false
            // Not debuggable, as the other system apps here: a debuggable app runs in a slow mode and is never compiled.
            isDebuggable = (project.findProperty("debuggable") as String?)?.toBoolean() ?: false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

// No AndroidX, no Material, no Google libraries: plain framework views. The file engine is :core, tested on the Mac.
dependencies {
    implementation(project(":core"))
    testImplementation(libs.junit)
}
