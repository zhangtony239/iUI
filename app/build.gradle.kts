import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.iui.overlay"
    compileSdk = 36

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

    buildFeatures {
        buildConfig = true
        compose = true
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

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:6.1")

    // Compose + Kyant0/AndroidLiquidGlass (Settings UI only; overlays remain pure native Views)
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation(platform("androidx.compose:compose-bom:2025.12.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.runtime:runtime")
    implementation("io.github.kyant0:backdrop:1.0.6")
    implementation("io.github.kyant0:shapes:1.2.0")
}
