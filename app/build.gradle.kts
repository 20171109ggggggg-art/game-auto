plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.asyong.gameauto"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.asyong.gameauto"
        minSdk = 30            // 無障礙截圖 takeScreenshot 需要 Android 11 以上
        targetSdk = 35
        versionCode = 14
        versionName = "1.014"
    }

    val ksPath: String? = System.getenv("KEYSTORE_FILE")
    val hasKs = ksPath != null && file(ksPath).exists()
    signingConfigs {
        if (hasKs) {
            create("release") {
                storeFile = file(ksPath!!)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // 沒設定固定簽章時退回 debug 簽章（簽章不同時需先解除安裝舊版）
            signingConfig = signingConfigs.getByName(if (hasKs) "release" else "debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { buildConfig = true }
    lint { checkReleaseBuilds = false; abortOnError = false }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
