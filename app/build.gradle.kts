plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.mbt.taobaoko"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.mbt.taobaoko"
        minSdk = 30 // 접근성 화면 캡처(takeScreenshot)
        targetSdk = 35
        versionCode = 14
        versionName = "1.9-debug"
        ndk { abiFilters += "arm64-v8a" } // 갤럭시(arm64)용만 넣어 APK 크기 줄임
    }

    signingConfigs {
        create("release") {
            storeFile = file("release.jks")
            storePassword = "taobaoko"
            keyAlias = "key"
            keyPassword = "taobaoko"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1") // 앱 안에 포함(오프라인)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.8.1")
}
