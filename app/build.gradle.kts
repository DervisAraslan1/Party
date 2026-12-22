import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

// İmza anahtarı repo dışında (VoidOmega-Keys); yoksa debug anahtarıyla imzalanır
val keyFile = file("C:/depo/VoidOmega-Keys/party-key.properties")
val keys = Properties().apply { if (keyFile.exists()) keyFile.inputStream().use { load(it) } }

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.omega.party"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.omega.party"
        minSdk = 26
        targetSdk = 36
        versionCode = 10
        versionName = "0.6.0"
    }

    signingConfigs {
        if (keyFile.exists()) {
            create("release") {
                storeFile = file(keys.getProperty("storeFile"))
                storePassword = keys.getProperty("storePassword")
                keyAlias = keys.getProperty("keyAlias")
                keyPassword = keys.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
