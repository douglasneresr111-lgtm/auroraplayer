plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.aurora.player"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.aurora.player"
        minSdk = 26
        targetSdk = 34
        versionCode = 12
        versionName = "2.1"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
