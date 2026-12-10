plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "fr.norix.obdrelais"
    compileSdk = 34

    defaultConfig {
        applicationId = "fr.norix.obdrelais"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    // Clé fixe : les mises à jour successives s'installent par-dessus la version précédente.
    signingConfigs {
        create("fixed") {
            storeFile = file("obd-debug.jks")
            storePassword = "android"
            keyAlias = "obd"
            keyPassword = "android"
        }
    }
    buildTypes {
        getByName("debug") { signingConfig = signingConfigs.getByName("fixed") }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
}
