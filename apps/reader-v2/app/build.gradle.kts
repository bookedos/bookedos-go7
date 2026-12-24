// SPDX-License-Identifier: AGPL-3.0-only
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

// Build one APK. Share the engine, plugins, assets and unchanged support code with Reader.
// A V2 source replaces the corresponding source at the same relative path, never both.
val reader = file("../../reader/app/src")
val commonSources = layout.buildDirectory.dir("shared/main")
val sharedTests = layout.buildDirectory.dir("shared/test")
val copyReader by tasks.registering(Sync::class) {
    val replacements = fileTree("src/main/java").matching { include("**/*.kt") }
    val paths = replacements.files.map { it.relativeTo(file("src/main/java")).invariantSeparatorsPath }
    from(reader.resolve("main/java")) { exclude(paths) }
    into(commonSources)
}
val copyTests by tasks.registering(Sync::class) {
    from(reader.resolve("test/java")) {
        include("**/LibbyTest.kt", "**/FakeBook.kt", "**/Shots.kt", "**/PanelRequestTest.kt", "**/GrantsTest.kt",
            "**/DbTest.kt", "**/TypographyTest.kt", "**/InkScrollTest.kt")
    }
    into(sharedTests)
}

android {
    sourceSets {
        getByName("main") {
            java.srcDir(commonSources)
            res.srcDir(reader.resolve("main/res"))
            assets.srcDir(reader.resolve("main/assets"))
        }
        getByName("test") {
            java.srcDir(sharedTests)
            resources.srcDir(reader.resolve("test/resources"))
        }
    }

    namespace = "com.bookedos.reader"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.bookedos.reader"
        manifestPlaceholders["readerLabel"] = "@string/app_name"
        minSdk = 30
        targetSdk = 36
        versionCode = 9
        versionName = "2.2.1"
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
            (project.findProperty("idSuffix") as String?)?.let {
                applicationIdSuffix = it
                manifestPlaceholders["readerLabel"] = if (it == ".librarytrial") "Reader Trial" else "Reader V2 Test"
            }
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

tasks.named("preBuild") { dependsOn(copyReader) }
tasks.matching { it.name.endsWith("UnitTestKotlin") }.configureEach { dependsOn(copyTests) }
