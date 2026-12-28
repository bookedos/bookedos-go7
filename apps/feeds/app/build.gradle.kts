// SPDX-License-Identifier: AGPL-3.0-only
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.bookedos.feeds"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.bookedos.feeds"
        // Built for BookedOS on the Go 7 and baked into its system image. Nothing older ever runs it.
        minSdk = 34
        targetSdk = 36
        versionCode = 3
        versionName = "0.1.2"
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
    sourceSets { getByName("test") { resources.srcDir("../core/src/test/resources") } }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

// No AndroidX, no Material, no Google libraries: plain framework views, SQLite, HttpURLConnection, JobScheduler.
dependencies {
    implementation(project(":core"))
    implementation(project(":reflow"))
    implementation(project(":booked-ui"))
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
}
