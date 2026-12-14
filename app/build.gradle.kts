import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
}

val kioskApplicationId: String = providers.gradleProperty("kioskApplicationId").get()

// All four come from the environment (CI secrets or the lab password manager).
// The keystore is the one irreplaceable secret: without it, provisioned phones
// can never receive a DPC update.
val keystorePath: String? = System.getenv("KIOSK_KEYSTORE")

android {
    namespace = "org.neonkiosk"
    compileSdk = 35

    defaultConfig {
        applicationId = kioskApplicationId
        // The S25 ships Android 15 (API 35). 33 keeps older emulators usable for tests.
        minSdk = 33
        targetSdk = 35
        // CI passes -PversionCode=<run number>. Local builds use 1.
        versionCode = providers.gradleProperty("versionCode").orNull?.toInt() ?: 1
        versionName = providers.gradleProperty("versionName").orNull ?: "dev"
    }

    signingConfigs {
        // Created only when the keystore is configured, so that debug builds and
        // unit tests never touch signing state that does not exist.
        if (keystorePath != null) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("KIOSK_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KIOSK_KEY_ALIAS")
                keyPassword = System.getenv("KIOSK_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

// A release APK without the lab key cannot update a provisioned phone, and an
// unsigned one cannot be installed at all. preReleaseBuild is the first task of
// each release build, so the build stops before it makes an APK.
tasks.matching { it.name == "preReleaseBuild" }.configureEach {
    doFirst {
        check(keystorePath != null) {
            "Release builds need KIOSK_KEYSTORE, KIOSK_KEYSTORE_PASSWORD, KIOSK_KEY_ALIAS and KIOSK_KEY_PASSWORD."
        }
    }
}

dependencies {
    // No runtime dependencies on purpose: platform APIs and the Kotlin stdlib only.
    testImplementation("junit:junit:4.13.2")
    // The platform org.json classes are stubs in local JVM tests. This is the
    // real implementation, for KioskConfig tests only.
    testImplementation("org.json:json:20260814")
}
