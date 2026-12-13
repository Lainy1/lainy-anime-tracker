plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.aniliberty.tracker"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.lainy.animetracker"
        minSdk = 24
        targetSdk = 36
        versionCode = 14
        versionName = "1.7.12"
    }

    signingConfigs {
        create("release") {
            storeFile = file("release.jks")
            storePassword = "LainyTracker#2026!PlayKey"
            keyAlias = "lainy_key"
            keyPassword = "LainyTracker#2026!PlayKey"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    // Pure Android Framework + Kotlin stdlib: zero heavy SDKs, minimal RAM & APK size
}
