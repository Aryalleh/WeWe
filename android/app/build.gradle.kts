// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Copyright (c) 2026 Aryalleh (https://github.com/Aryalleh)
// Required Notice: keep this header in all copies. Noncommercial use only; see LICENSE and NOTICE. [id: 43dbbc17-4491-48dc-976a-36292b4f70ad]
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

/** The public WeWe server. Invite links on this domain (any port) open the app directly. */
val weweHost = "wewe.aryalleh.ir"
val weweServer = "https://$weweHost"

/*
 * Release signing. App Links only verify when the APK is signed with the key whose
 * SHA-256 is published at https://$weweHost/.well-known/assetlinks.json, so the key must
 * stay the same forever. Provide it either as android/keystore.properties (local, gitignored)
 * or via WEWE_KEYSTORE_* environment variables (CI). Falls back to the debug key.
 */
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun signingValue(prop: String, env: String): String? = keystoreProps.getProperty(prop) ?: System.getenv(env)
val releaseStoreFile = signingValue("storeFile", "WEWE_KEYSTORE_FILE")

android {
    namespace = "app.wewe"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.wewe"
        minSdk = 26
        targetSdk = 35
        versionCode = 10
        versionName = "0.5.2"
        buildConfigField("String", "DEFAULT_SERVER", "\"$weweServer\"")
        manifestPlaceholders["inviteHost"] = weweHost
        // WebRTC adds a large native library per CPU type. Phones are ARM; debug adds the emulator's.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    signingConfigs {
        if (releaseStoreFile != null) {
            create("release") {
                storeFile = rootProject.file(releaseStoreFile)
                storePassword = signingValue("storePassword", "WEWE_KEYSTORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "WEWE_KEY_ALIAS")
                keyPassword = signingValue("keyPassword", "WEWE_KEY_PASSWORD")
            }
        }
    }

    // Compressed native libraries: a much smaller download.
    packaging { jniLibs { useLegacyPackaging = true } }

    buildTypes {
        debug {
            ndk { abiFilters += "x86_64" }
        }
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug").also {
                logger.warn("WeWe: no release keystore configured; signing with the debug key (invite links won't auto-open the app).")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        buildConfig = true
    }
}

dependencies {
    val media3 = "1.5.1"
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.github.webrtc-sdk:android:137.7151.05") // voice and camera

    testImplementation("junit:junit:4.13.2")
}
