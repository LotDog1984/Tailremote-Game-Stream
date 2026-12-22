plugins {
    id("com.android.application")
}

// CI passes the version (-PtvVersionCode=N -PtvVersionName=3.0.N) so the in-app
// updater can tell builds apart.
val tvVersionCode = (findProperty("tvVersionCode") as String?)?.toIntOrNull() ?: 1
val tvVersionName = (findProperty("tvVersionName") as String?) ?: "0.1.0"

android {
    namespace = "com.tailremote.tv"
    compileSdk = 35

    defaultConfig {
        // Its own app id, so it installs next to the original TailRemote TV app.
        applicationId = "com.tailremote.gamestream.tv"
        minSdk = 26
        targetSdk = 35
        versionCode = tvVersionCode
        versionName = tvVersionName

        // TVs and phones are ARM; leaving x86 out keeps the download small.
        ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
    }

    // Every build must be signed with the same key for in-app updates to install.
    // Set TV_KEYSTORE_FILE / TV_KEYSTORE_PASSWORD / TV_KEY_ALIAS / TV_KEY_PASSWORD
    // (GitHub secrets in CI) to use your own key; otherwise the public test key in
    // android-tv/keystore is used, which is fine for testing but not for publishing.
    signingConfigs {
        create("shared") {
            val path = System.getenv("TV_KEYSTORE_FILE")
            storeFile = if (!path.isNullOrBlank()) file(path) else rootProject.file("keystore/test-signing.jks")
            storePassword = System.getenv("TV_KEYSTORE_PASSWORD").takeUnless { it.isNullOrBlank() } ?: "tailremote-test"
            keyAlias = System.getenv("TV_KEY_ALIAS").takeUnless { it.isNullOrBlank() } ?: "tv"
            keyPassword = System.getenv("TV_KEY_PASSWORD").takeUnless { it.isNullOrBlank() } ?: "tailremote-test"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("shared")
        }
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("shared")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // WebRTC for the native video player on TVs (hardware H.264, HEVC and AV1).
    implementation("io.github.webrtc-sdk:android:150.7871.10")
}
