plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.davedawson.roundtimer"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.davedawson.roundtimer"
        minSdk = 26
        targetSdk = 34
        // GitHub Actions bumps this every build so updates install over the top
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "1.0.${System.getenv("GITHUB_RUN_NUMBER") ?: "0"}"
    }

    // Fixed key committed to the repo so every build can update the installed app
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildTypes {
        getByName("debug") {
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
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.webkit:webkit:1.11.0")
    // 1.1.0 final needs compileSdk 36 and a newer Gradle plugin; this one builds with 34
    implementation("androidx.health.connect:connect-client:1.1.0-alpha07")
    // Recording API: steps counted by Google Play services, no Google account needed
    implementation("com.google.android.gms:play-services-fitness:21.2.0")
    // Google Sheets: asks the user to let the app keep a spreadsheet in their Drive
    implementation("com.google.android.gms:play-services-auth:21.2.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
