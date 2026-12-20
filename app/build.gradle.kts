plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.mewsono.midnightbackup"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.mewsono.midnightbackup"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }

    // Fixed personal DEBUG signing key (app/debug.keystore, committed on
    // purpose): every local and CI build is signed with the same key, so the
    // SHA-1 registered in Google Cloud never changes and Google Sign-In keeps
    // working across rebuilds. This is a debug-only key for a personal
    // sideload app — never reuse it for a published/Play Store release.
    // Delete app/debug.keystore to fall back to your own machine debug key.
    signingConfigs {
        create("ciDebug") {
            val keystoreFile = file("debug.keystore")
            if (keystoreFile.exists()) {
                storeFile = keystoreFile
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    // Use the fixed debug key only when the keystore file is present
    // (it is committed, so it is present in CI and in fresh clones).
    if (file("debug.keystore").exists()) {
        buildTypes.getByName("debug").signingConfig = signingConfigs.getByName("ciDebug")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")

    // WorkManager: battery-friendly scheduled background work (no alarms/polling).
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Reading the user-picked folder via Storage Access Framework.
    implementation("androidx.documentfile:documentfile:1.0.1")

    // Google Sign-In + OAuth token for the Drive REST API.
    implementation("com.google.android.gms:play-services-auth:20.7.0")

    testImplementation("junit:junit:4.13.2")
}
