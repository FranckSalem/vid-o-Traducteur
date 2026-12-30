plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.francksalem.videotraducteur"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.francksalem.videotraducteur"
        minSdk = 29          // Android 10 : nécessaire pour capter le son des autres applis
        targetSdk = 34
        versionCode = 11
        versionName = "6.0"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    // Clé fixe : chaque nouvelle version s'installe par-dessus l'ancienne
    // sans devoir désinstaller.
    signingConfigs {
        getByName("debug") {
            storeFile = file("cle-debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
            storeType = "pkcs12"
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("debug")
        }
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")

    // Reconnaissance vocale anglaise hors ligne
    implementation("net.java.dev.jna:jna:5.13.0@aar")
    implementation("com.alphacephei:vosk-android:0.3.47")

    // Traduction anglais -> français sur le téléphone
    implementation("com.google.mlkit:translate:17.0.3")

    // Connexion internet efficace (HTTP/2, connexion gardée ouverte)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
