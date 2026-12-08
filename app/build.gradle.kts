plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.onyx.mapper"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.onyx.mapper"
        minSdk = 30
        targetSdk = 34
        versionCode = 4
        versionName = "1.2.1"
    }
    signingConfigs {
        create("onyx") {
            storeFile = rootProject.file("onyx.keystore")
            storePassword = "onyxmapper"
            keyAlias = "onyx"
            keyPassword = "onyxmapper"
        }
    }
    buildTypes {
        getByName("debug") { signingConfig = signingConfigs.getByName("onyx") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
