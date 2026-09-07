plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.clawptt"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.clawptt"
        minSdk = 28
        targetSdk = 34
        versionCode = 11
        versionName = "1.2.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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
        buildConfig = true   // AGP 8 defaults this off; MainActivity shows BuildConfig.VERSION_NAME
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Ed25519 for the gateway device-identity proof. Used via BouncyCastle's *lightweight* API, not
    // JCA: R8 breaks JCA provider registration, so Signature.getInstance("Ed25519") would fail only
    // in a signed release build. (The official OpenClaw client does the same, for the same reason.)
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")
    // On-device STT
    implementation("com.alphacephei:vosk-android:0.3.47")
    implementation("net.java.dev.jna:jna:5.13.0@aar")   // runtime dep of vosk-android
}
