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
        targetSdk = 35
        val ciRun = (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()
            ?: (project.findProperty("versionBuild")?.toString()?.toIntOrNull())
            ?: 568).coerceAtLeast(1)
        // Stay strictly above previous timestamp-based versionCodes (~1.798B) so in-place upgrades succeed.
        versionCode = 1_800_000_000 + ciRun
        versionName = "1.0.$ciRun"
    }

    signingConfigs {
        val debug = signingConfigs.getByName("debug")
        debug.storeFile = file("debug.keystore")
        debug.storePassword = "android"
        debug.keyAlias = "androiddebugkey"
        debug.keyPassword = "android"
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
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
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.7.0")
    implementation("androidx.work:work-runtime-ktx:2.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}