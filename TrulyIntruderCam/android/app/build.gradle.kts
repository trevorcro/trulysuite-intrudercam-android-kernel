plugins {
    id("com.android.application")
    // The Flutter Gradle Plugin must be applied after the Android and Kotlin Gradle plugins.
    id("dev.flutter.flutter-gradle-plugin")
}

// Truly Intruder Cam (the user asked, 2026-11-23): after the phone is
// unlocked (or a wrong PIN is tried, via Device Administrator) it quietly
// records a short front-camera video with the date and time burned in.
// Android only; no internet. Not released.
android {
    namespace = "com.trulysuite.intrudercam"
    compileSdk = 37
    ndkVersion = flutter.ndkVersion

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    defaultConfig {
        applicationId = "com.trulysuite.intrudercam"
        // Only the ABIs asked for (--target-platform), as the Camera.
        val abiOf = mapOf(
            "android-arm" to "armeabi-v7a",
            "android-arm64" to "arm64-v8a",
            "android-x64" to "x86_64",
        )
        val askedAbis = (project.findProperty("target-platform") as String?)
            ?.split(",")?.mapNotNull { abiOf[it.trim()] }.orEmpty()
        if (askedAbis.isNotEmpty()) {
            ndk {
                abiFilters.clear()
                abiFilters += askedAbis
            }
        }
        // Android 7 and up, as the other Truly apps.
        minSdk = maxOf(flutter.minSdkVersion, 24)
        targetSdk = flutter.targetSdkVersion
        versionCode = flutter.versionCode
        versionName = flutter.versionName
    }

    // The Truly release key, as every Truly app (TRULY_KEYSTORE_PATH,
    // TRULY_KEYSTORE_PASSWORD, TRULY_KEY_ALIAS, TRULY_KEY_PASSWORD).
    val releaseStore = System.getenv("TRULY_KEYSTORE_PATH")
        ?.takeIf { it.isNotBlank() && file(it).exists() }
    signingConfigs {
        if (releaseStore != null) {
            create("release") {
                storeFile = file(releaseStore)
                storePassword = System.getenv("TRULY_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("TRULY_KEY_ALIAS") ?: "truly"
                keyPassword = System.getenv("TRULY_KEY_PASSWORD")
                    ?: System.getenv("TRULY_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            signingConfig = if (releaseStore != null) {
                signingConfigs.getByName("release")
            } else {
                // A release build never goes out on the debug key.
                gradle.taskGraph.whenReady {
                    if (allTasks.any { it.name.contains("Release") }) {
                        throw GradleException("TRULY_KEYSTORE_PATH is not set (or its file is missing): no release build on the debug key.")
                    }
                }
                signingConfigs.getByName("debug")
            }
            // No R8 shrinking, as the other Truly apps (shared_preferences
            // over JNI by name).
            isMinifyEnabled = false
            isShrinkResources = false
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

flutter {
    source = "../.."
}

dependencies {
    // CaptureService calls FFmpegKit from Kotlin, so the app module needs the
    // ffmpeg-kit library on its own compile classpath (the Flutter plugin
    // ffmpeg_kit_flutter_new_full only exposes it transitively). Same AAR and
    // version the plugin pulls, so nothing is duplicated.
    implementation("com.antonkarpenko:ffmpeg-kit-full:2.3.0")
}
