plugins {
    id("com.android.application") version "8.9.1"
    id("org.jetbrains.kotlin.android") version "2.0.21"
}
android {
    sourceSets["main"].apply {
        manifest.srcFile("AndroidManifest.xml")
        java.setSrcDirs(listOf("src"))
        res.setSrcDirs(listOf("res"))
    }
    namespace = "com.example.silentocr"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.screentextcopy.app"   // CHANGE to your own unique id BEFORE the first upload: it can never be changed afterwards. Play rejects com.example.*
        minSdk = 26
        targetSdk = 36          // Google Play requires API 36 for new apps/updates (from Aug 31, 2026)
        versionCode = 1; versionName = "0.1.0"
    }
    buildTypes { release { isMinifyEnabled = true; isShrinkResources = true } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("com.google.zxing:core:3.5.3")   // QR codes
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("com.google.mlkit:text-recognition:16.0.1")             // Latin, bundled: works offline
    implementation("com.google.mlkit:text-recognition-devanagari:16.0.1")  // Hindi, Nepali, Marathi..., bundled
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")     // Chinese, bundled
    implementation("com.google.mlkit:text-recognition-japanese:16.0.1")    // Japanese, bundled
    implementation("com.google.mlkit:text-recognition-korean:16.0.1")      // Korean, bundled
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
