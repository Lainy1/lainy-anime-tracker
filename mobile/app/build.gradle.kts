import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        keystorePropertiesFile.inputStream().use { load(it) }
    }
}

android {
    namespace = "com.aniliberty.tracker"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.lainy.animetracker"
        minSdk = 24
        targetSdk = 36
        versionCode = 28
        versionName = "2.2.0"
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        create("release") {
            val storePath = keystoreProperties.getProperty("storeFile")?.trim().orEmpty()
            val sPass = keystoreProperties.getProperty("storePassword")?.trim().orEmpty()
            val alias = keystoreProperties.getProperty("keyAlias")?.trim().orEmpty()
            val kPass = keystoreProperties.getProperty("keyPassword")?.trim().orEmpty()
            if (storePath.isNotEmpty() && sPass.isNotEmpty() && alias.isNotEmpty() && kPass.isNotEmpty()) {
                storeFile = rootProject.file(storePath)
                storePassword = sPass
                keyAlias = alias
                keyPassword = kPass
            }
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
            enableV4Signing = false
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            val relSigning = signingConfigs.getByName("release")
            if (relSigning.storeFile != null && relSigning.storeFile!!.exists()) {
                signingConfig = relSigning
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
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

dependencies {
    implementation("com.yandex.android:mobileads:7.12.0")
}
