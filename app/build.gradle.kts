plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.iui.overlay"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.iui.overlay"
        minSdk = 33
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }

    // Static hardcoded PKCS12 signing key shared by CI and Release APKs
    // so every GitHub Actions artifact can overwrite-install seamlessly.
    signingConfigs {
        create("iuiStatic") {
            storeFile = rootProject.file("signing/iui-static.p12")
            storeType = "PKCS12"
            storePassword = "iui-static-2026"
            keyAlias = "iui-static"
            keyPassword = "iui-static-2026"
            enableV1Signing = false
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("iuiStatic")
            isDebuggable = true
        }
        getByName("release") {
            signingConfig = signingConfigs.getByName("iuiStatic")
            isMinifyEnabled = false
            isShrinkResources = false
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
        buildConfig = true
    }

    packaging {
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/*.kotlin_module"
            )
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:6.1")
}
