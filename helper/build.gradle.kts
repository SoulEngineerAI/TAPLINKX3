import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.jetbrains.kotlin.android)
}

// Runs on the glasses with no screen of its own. It stays alive while TapLink is closed and opens
// TapLink when the phone asks, because the RayNeo launcher force-stops TapLink when it leaves the
// foreground.
android {
    namespace = "com.TapLinkX3.helper"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.TapLinkX3.helper"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            resValue("string", "app_name", "TapLink Helper Dev")
            buildConfigField("String", "TAPLINK_PACKAGE", "\"com.TapLinkX3.app.debug\"")
        }
        release {
            resValue("string", "app_name", "TapLink Helper")
            buildConfigField("String", "TAPLINK_PACKAGE", "\"com.TapLinkX3.app\"")
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    applicationVariants.all {
        outputs.all {
            val output = this as? com.android.build.gradle.api.ApkVariantOutput
            output?.outputFileName = "TaplinkX3-Helper.apk"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
}
