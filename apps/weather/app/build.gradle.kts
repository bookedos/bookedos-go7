// SPDX-License-Identifier: AGPL-3.0-only
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.bookedos.weather"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.bookedos.weather"
        // Built for BookedOS on the Go 7 and baked into its system image. Nothing older ever runs it.
        minSdk = 34
        targetSdk = 36
        versionCode = 13
        versionName = "1.1.8"
    }

    buildTypes {
        release { isMinifyEnabled = false }
        debug {
            isMinifyEnabled = false
            // Not debuggable, as the other system apps here: a debuggable app runs in a slow mode and is never compiled.
            isDebuggable = (project.findProperty("debuggable") as String?)?.toBoolean() ?: false
        }
    }

    testOptions { unitTests { isIncludeAndroidResources = true; isReturnDefaultValues = true } }

    // the screen tests read the same provider fixtures as core's tests
    sourceSets { getByName("test") { resources.srcDir("../core/src/test/resources") } }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

// No AndroidX, no Material, no Google libraries: plain framework views, HttpsURLConnection, JobScheduler, AppWidgets.
dependencies {
    implementation(project(":core"))
    implementation(project(":booked-ui"))
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
}
