// SPDX-License-Identifier: AGPL-3.0-only
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.bookedos.epdsettings"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.bookedos.epdsettings"
        minSdk = 30
        targetSdk = 36
        // Raise versionCode with any change the launcher shows (name, icon): it keeps its own cache of both (2026-10-11:
        // the new icon stayed the old one in the drawer until this was raised; the clock's build file says the same).
        versionCode = 29
        versionName = "0.1.26"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
        debug {
            // Not debuggable since 2026-10-02 ("Yes for all"): Android runs a debuggable app in a slow mode and
            // never compiles it, and this app's wallpaper is the last thing the boot animation waits for. It is the same
            // build type, signed with the same key. This is a system app: after the file is in place the device must be
            // restarted for the switch to take, then `cmd package compile -m speed -f com.bookedos.epdsettings`.
            //   -Pdebuggable=true   a debuggable build (the one installed until 2026-10-01), for a debugger
            isDebuggable = (project.findProperty("debuggable") as String?)?.toBoolean() ?: false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures { compose = true }

    packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" } }
}

// CommandsClosedTest reads the manifest as a file: a changed manifest runs the tests again
tasks.withType<Test>().configureEach { inputs.file("src/main/AndroidManifest.xml") }

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.material3)
    testImplementation(libs.junit)
}
