plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.oanda.litechart"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.oanda.litechart"
        minSdk = 26
        targetSdk = 34
        val ciRun = (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()
            ?: (project.findProperty("versionBuild")?.toString()?.toIntOrNull())
            ?: 568).coerceAtLeast(1)
        // Stay strictly above previous timestamp-based versionCodes (~1.798B) so in-place upgrades succeed.
        versionCode = 1_800_000_000 + ciRun
        versionName = "1.0.$ciRun"
    }

    signingConfigs {
        create("debug") {
            // Debug signing: use local debug.keystore if present, otherwise generate one in CI
            val debugKeystore = file("debug.keystore")
            if (debugKeystore.exists()) {
                storeFile = debugKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            } else {
                // Fallback: generate a temporary debug keystore in CI
                storeFile = file("${buildDir}/intermediates/debug_keystore/debug.keystore")
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
        create("release") {
            // Release signing: credentials must come from CI secrets / environment variables
            val releaseKeystore = file(System.getenv("RELEASE_KEYSTORE_PATH") ?: "release.keystore")
            storeFile = releaseKeystore
            storePassword = System.getenv("RELEASE_KEYSTORE_PASSWORD") ?: ""
            keyAlias = System.getenv("RELEASE_KEY_ALIAS") ?: ""
            keyPassword = System.getenv("RELEASE_KEY_PASSWORD") ?: ""
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
    }
    
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    
    kotlinOptions {
        jvmTarget = "1.8"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}