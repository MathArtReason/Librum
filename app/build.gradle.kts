plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "org.simplereader.app"
    compileSdk = 34
    defaultConfig {
        applicationId = providers.gradleProperty("simpleReaderApplicationId").orNull ?: "org.simplereader.app"
        minSdk = 29
        targetSdk = 34
        versionCode = providers.gradleProperty("simpleReaderVersionCode").orNull?.toInt() ?: 202607024
        versionName = "0.1"
        ndk { abiFilters += "arm64-v8a" }
    }
    buildFeatures { buildConfig = true }
    buildTypes {
        debug { applicationIdSuffix = ".nativeverify" }
        release { isMinifyEnabled = true }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("org.jsoup:jsoup:1.18.3")
    implementation(files("libs/libXray-v26.11.9-arm64.aar"))
}


