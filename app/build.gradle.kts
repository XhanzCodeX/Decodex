plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.farhan.ohqtyscanner"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.farhan.ohqtyscanner"
        minSdk = 26
        targetSdk = 35
        // Nomor build GitHub Actions, supaya tiap APK otomatis punya versi lebih tinggi.
        versionCode = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 9
        versionName = "3.5"
    }

    // PENTING — JANGAN DIHAPUS:
    // Tanpa signingConfig tetap ini, setiap build APK (lokal maupun CI/GitHub Actions)
    // ditandatangani pakai debug.keystore ACAK yang beda-beda. Android menganggap APK
    // bersertifikat berbeda sebagai aplikasi lain → install APK baru WAJIB uninstall
    // dulu → seluruh data lokal (database motif, hasil scan, dsb di SharedPreferences
    // & filesDir) KEHAPUS. File keystore/debug.keystore di-commit ke repo supaya setiap
    // build (lokal/CI) pakai kunci yang SAMA PERSIS → APK baru dikenali Android sebagai
    // UPDATE dari versi lama → install tanpa uninstall → data lokal tetap aman.
    signingConfigs {
        getByName("debug") {
            // Kunci rahasia datang dari GitHub Secrets. Kunci lama hanya cadangan selama Secrets belum dibuat.
            val secretStore = System.getenv("KEYSTORE_FILE")
            if (!secretStore.isNullOrBlank()) {
                storeFile = file(secretStore)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = "decodex"
                keyPassword = System.getenv("KEYSTORE_PASSWORD")
            } else {
                storeFile = file("../keystore/debug.keystore")
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }
    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("debug")
            isDebuggable = false // data aplikasi tidak bisa dibongkar lewat USB (run-as)
        }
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
    implementation("com.google.mediapipe:tasks-vision:0.10.14")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.9.0")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.json:json:20240303")
    // v8: baca tag EXIF Orientation dari foto kamera/galeri (lihat exifOrientationDegrees
    // di ScannerService.kt) — tanpa ini, foto resolusi penuh dari kamera (yang pixelnya
    // TIDAK diputar fisik, cuma ditandai lewat EXIF) kebaca miring 90/180/270 derajat.
    implementation("androidx.exifinterface:exifinterface:1.3.7")
}
