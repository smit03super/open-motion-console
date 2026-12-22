plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// CI sets GITHUB_RUN_NUMBER so every build gets a higher versionCode (required for in-place updates).
val buildNumber: Int = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1

// Shared debug key so CI builds can update each other without uninstalling.
// Dev-only key: move to a GitHub secret before any real distribution.
val sharedKeystore = rootProject.file("keystore/shared-debug.jks")

android {
    namespace = "dev.openmotion.console"
    compileSdk = 35
    ndkVersion = "27.0.12077973"

    defaultConfig {
        applicationId = "dev.openmotion.console"
        minSdk = 26
        targetSdk = 35
        versionCode = buildNumber
        versionName = "0.1.$buildNumber"
        // Real phones and tablets only: drops x86 native libraries (smaller, faster install).
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    signingConfigs {
        if (sharedKeystore.exists()) {
            create("shared") {
                storeFile = sharedKeystore
                storePassword = "android"
                keyAlias = "openmotion"
                keyPassword = "android"
            }
        }
    }

    // Same key for both, so a release build installs over an earlier debug one.
    val signing = signingConfigs.getByName(if (sharedKeystore.exists()) "shared" else "debug")
    buildTypes {
        getByName("debug") { signingConfig = signing }
        // What users install. Not debuggable: Android runs debuggable apps without most of its
        // compiler optimizations, which costs tracking and drawing time on every frame.
        getByName("release") {
            signingConfig = signing
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    // Only cpu_delegate.c: gives TensorFlow Lite's CPU path its threads.
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.isReturnDefaultValues = true
    }

    // The fine-tuned pose models and their notice, straight from the repository.
    sourceSets.getByName("main").assets.srcDir(rootProject.file("models"))

    androidResources {
        noCompress += "tflite"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.3")

    val camerax = "1.4.1"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")

    val tflite = "2.16.1"
    implementation("org.tensorflow:tensorflow-lite:$tflite")
    implementation("org.tensorflow:tensorflow-lite-gpu:$tflite")
    implementation("org.tensorflow:tensorflow-lite-gpu-api:$tflite")

    // Lets Android compile the hot paths listed in baseline-prof.txt ahead of time.
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")

    testImplementation("junit:junit:4.13.2")
    // Real Skia drawing on the build machine, for tests that render every screen.
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
}
