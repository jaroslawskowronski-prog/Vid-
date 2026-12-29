plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "pl.alpr.vision"
    compileSdk = 36
    defaultConfig {
        applicationId = "pl.alpr.vision"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
    }
    buildTypes {
        release { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.media3:media3-exoplayer:1.11.2")
    implementation("androidx.media3:media3-exoplayer-rtsp:1.11.2")
    implementation("androidx.media3:media3-ui:1.11.2")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("androidx.webkit:webkit:1.18.0")
    implementation("androidx.work:work-runtime-ktx:2.10.1")
    // Bundled on-device Latin text recognizer; does not require Gemini or a network API.
    implementation("com.google.mlkit:text-recognition:16.0.1")
    // On-device ONNX inference for the YOLOv11 license-plate detector.
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")
}
