plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.eyeguardmini"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.rakahub.app"
        minSdk = 24
        targetSdk = 34
        versionCode = 23
        versionName = "1.21"
    }

    signingConfigs {
        create("release") {
            // Keystore tetap dari repo (workflow memasangnya ke ~/.android/debug.keystore)
            storeFile = file(System.getenv("RAKA_KEYSTORE") ?: "${System.getProperty("user.home")}/.android/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    buildFeatures {
        buildConfig = true
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")

    // Material 3 untuk tampilan
    implementation("com.google.android.material:material:1.11.0")

    // CameraX
    implementation("androidx.camera:camera-core:1.3.1")
    implementation("androidx.camera:camera-camera2:1.3.1")
    implementation("androidx.camera:camera-lifecycle:1.3.1")
    implementation("androidx.camera:camera-view:1.3.1")

    // Google ML Kit Face Detection (model diunduh lewat Google Play Services → APK jauh lebih kecil)
    implementation("com.google.android.gms:play-services-mlkit-face-detection:17.1.0")

    // PTT Keluarga: koneksi WebSocket ke server relay
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    // Kode QR undangan keluarga
    implementation("com.google.zxing:core:3.5.3")
}
