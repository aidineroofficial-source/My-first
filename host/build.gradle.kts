plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.onyx.stream.host"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.onyx.stream.host"
        minSdk = 29
        targetSdk = 34
        versionCode = 3
        versionName = "2.1"
    }
    signingConfigs {
        create("onyx") {
            storeFile = rootProject.file("onyx.keystore")
            storePassword = "onyxstream"
            keyAlias = "onyx"
            keyPassword = "onyxstream"
        }
    }
    buildTypes {
        getByName("debug") { signingConfig = signingConfigs.getByName("onyx") }
    }
    sourceSets["main"].java.srcDir("../common/java")
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
