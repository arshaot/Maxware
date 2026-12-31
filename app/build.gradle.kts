plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "com.maxware.vpn"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    defaultConfig {
        applicationId = "com.maxware.vpn"
        minSdk = 24
        targetSdk = 34
        versionCode = 40
        versionName = "4.0.0"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }
    buildTypes { getByName("debug") { isDebuggable = false } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation(files("libs/libv2ray.aar"))
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
}
