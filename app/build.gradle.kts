plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.tubesave.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.tubesave.app"
        minSdk = 29
        targetSdk = 36
        versionCode = 4
        versionName = "1.2.1"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    val ksPath = System.getenv("KEYSTORE_PATH").orEmpty()
    val ksPass = System.getenv("KEYSTORE_PASSWORD").orEmpty()
    val ksAlias = System.getenv("KEY_ALIAS").orEmpty()
    val ksKeyPass = System.getenv("KEY_PASSWORD").orEmpty()
    if (ksPath.isNotBlank() && ksPass.isNotBlank() && ksAlias.isNotBlank() && ksKeyPass.isNotBlank()) {
        val ksFile = file(ksPath)
        if (ksFile.exists()) {
            signingConfigs {
                create("tubesave") {
                    storeFile = ksFile
                    storePassword = ksPass
                    keyAlias = ksAlias
                    keyPassword = ksKeyPass
                }
            }
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfigs.findByName("tubesave")?.let {
                signingConfig = it
            }
        }
        getByName("release") {
            isMinifyEnabled = false
            signingConfigs.findByName("tubesave")?.let {
                signingConfig = it
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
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
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("io.coil-kt:coil:2.6.0")
    implementation("io.github.junkfood02.youtubedl-android:library:0.17.2")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.17.2")
}
