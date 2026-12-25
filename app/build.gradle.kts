android {
    namespace = "com.tubesave.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.tubesave.app"
        minSdk = 29
        targetSdk = 37
        versionCode = 4
        versionName = "1.2.1"

        ndk {
            abiFilters += listOf("arm64-v8a")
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
