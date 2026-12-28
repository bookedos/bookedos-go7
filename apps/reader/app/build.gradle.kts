// SPDX-License-Identifier: AGPL-3.0-only
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.bookedos.reader"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.bookedos.reader"
        minSdk = 30
        targetSdk = 36
        versionCode = 6
        versionName = "0.1.5"
        // one device, one ABI: nothing native ships today, and a library that brings native code will not add the other three
        ndk { abiFilters += "arm64-v8a" }
    }

    buildTypes {
        release { isMinifyEnabled = false }
        debug {
            isMinifyEnabled = false
            // Not debuggable: Android runs a debuggable app in a slow mode and never compiles it (measured 2026-10-01 on
            // the Go 7: a book opened in 3.7 s debuggable and 1.7 s not, the shelf in 610 ms and 330 ms). It is the same
            // build type, signed with the same key, so it installs over the app and keeps its data either way.
            //   -Pdebuggable=true   a debuggable build, for a debugger, run-as or WebView inspection
            //   -PidSuffix=.perf    another package name, to install a copy beside the real app for a measurement
            isDebuggable = (project.findProperty("debuggable") as String?)?.toBoolean() ?: false
            (project.findProperty("idSuffix") as String?)?.let { applicationIdSuffix = it }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" } }
    testOptions { unitTests { isIncludeAndroidResources = true; isReturnDefaultValues = true } }
}

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.documentfile)
    implementation(libs.commons.compress)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
}
