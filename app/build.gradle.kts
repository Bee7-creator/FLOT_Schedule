plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.bee7.dayfloat"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.bee7.dayfloat"
        minSdk = 30
        targetSdk = 35
        versionCode = 2
        versionName = "2.0.0"

        // Google OAuth client ID (Android client bound to package
        // com.bee7.dayfloat and the permanent keystore SHA-1). Can be
        // overridden with DAYFLOAT_GOOGLE_CLIENT_ID in gradle.properties.
        buildConfigField(
            "String",
            "GOOGLE_CLIENT_ID",
            "\"${project.findProperty("DAYFLOAT_GOOGLE_CLIENT_ID") ?: "949495781762-mvjgmj8q809u6080buk6gq8d0o2rt2g5.apps.googleusercontent.com"}\""
        )
    }

    buildFeatures {
        buildConfig = true
    }

    // Stable debug signing: when app/debug.keystore exists (decoded from the
    // KEYSTORE_BASE64 Actions secret by the workflow, or placed there
    // locally), it is used for debug builds so the signing SHA-1 stays
    // identical across builds and the registered Android OAuth client keeps
    // matching the APK. Passwords come from the environment (Actions
    // secrets); the values after ?: are only the conventional Android
    // debug-keystore fallbacks. Without the keystore file, the standard
    // Android debug keystore is used and the build still succeeds.
    val keystoreFile = file("debug.keystore")
    val keystorePassword = System.getenv("KEYSTORE_PASSWORD") ?: "android"
    val keystoreAlias = System.getenv("KEY_ALIAS") ?: "androiddebugkey"
    val keystoreKeyPassword = System.getenv("KEY_PASSWORD") ?: keystorePassword

    signingConfigs {
        if (keystoreFile.exists()) {
            create("sharedDebug") {
                storeFile = keystoreFile
                storePassword = keystorePassword
                keyAlias = keystoreAlias
                keyPassword = keystoreKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            if (keystoreFile.exists()) {
                signingConfig = signingConfigs.getByName("sharedDebug")
            }
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
}
