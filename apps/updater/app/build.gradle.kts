// SPDX-License-Identifier: AGPL-3.0-only
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.bookedos.updater"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.bookedos.updater"
        // Built for BookedOS on the Go 7 and baked into its system image. Nothing older ever runs it.
        minSdk = 34
        targetSdk = 36
        versionCode = 18
        versionName = "1.4.12"
    }

    buildTypes {
        release { isMinifyEnabled = false }
        debug {
            isMinifyEnabled = false
            // Not debuggable, as the other system apps here: a debuggable app runs in a slow mode and is never compiled.
            isDebuggable = (project.findProperty("debuggable") as String?)?.toBoolean() ?: false
        }
    }

    // a font size or Dark theme change now rebuilds the page (fontScale and density left out of configChanges)
    testOptions { unitTests { isIncludeAndroidResources = true; isReturnDefaultValues = true } }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

// No AndroidX, no Material: plain framework views. The engine's logic is :core, tested on the Mac.
dependencies {
    implementation(project(":core"))
    implementation(project(":booked-ui"))
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
}
