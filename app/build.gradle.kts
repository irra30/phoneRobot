plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.robolink"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.robolink"
        minSdk = 26
        targetSdk = 35
        // Version = GitHub Actions run number, e.g. 1.23 (abc1234). Local builds: 1.0 (local).
        val run = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0
        val sha = System.getenv("GITHUB_SHA")?.take(7) ?: "local"
        versionCode = run.coerceAtLeast(1)
        versionName = "1.$run"
        buildConfigField("String", "GIT_SHA", "\"$sha\"")
        // Pixel 6 and nearly all current phones are 64-bit ARM; keeps the APK small.
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    // The AI model is memory-mapped, so it must stay uncompressed in the APK.
    androidResources { noCompress += "tflite" }
    // OpenCV and MediaPipe may both ship the C++ runtime.
    packaging { jniLibs { pickFirsts += "**/libc++_shared.so" } }

    // Fixed signing key (from the GitHub secrets ROBOLINK_KEYSTORE_B64 / ROBOLINK_KEYSTORE_PASSWORD)
    // so every build installs as an update over the previous one. Without it: random debug key.
    val keystore = System.getenv("ROBOLINK_KEYSTORE")
    val keystorePassword = System.getenv("ROBOLINK_KEYSTORE_PASSWORD")
    val fixedKey = !keystore.isNullOrEmpty() && !keystorePassword.isNullOrEmpty()
    if (fixedKey) {
        signingConfigs.create("robolink") {
            storeFile = file(keystore!!)
            storeType = "pkcs12"
            storePassword = keystorePassword
            keyAlias = "robolink"
            keyPassword = keystorePassword
        }
    }

    buildTypes {
        debug {
            if (fixedKey) signingConfig = signingConfigs.getByName("robolink")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName(if (fixedKey) "robolink" else "debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // USB serial to the flight controller (CDC-ACM, FTDI, CP210x, CH34x)
    implementation("com.github.mik3y:usb-serial-for-android:3.8.1")
    // On-device object detection (EfficientDet-Lite0, 80 COCO classes)
    implementation("com.google.mediapipe:tasks-vision:0.10.29")
    // ArUco marker detection for precision landing
    implementation("org.opencv:opencv:4.10.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303") // real org.json for JVM tests (android.jar only has stubs)
}
