plugins {
    id("com.android.application")
}

android {
    namespace = "org.methings.bootstrap"
    compileSdk = 36

    defaultConfig {
        applicationId = "org.methings.bootstrap"
        // Silent updates of an app one has installed oneself need API 31.
        minSdk = 31
        targetSdk = 35
        // Releases take both from the bootstrap-v tag, see docs/RELEASE.md.
        versionCode = providers.gradleProperty("methingsBootstrapVersionCode").orNull?.toInt() ?: 1
        versionName = providers.gradleProperty("methingsBootstrapVersionName").orNull ?: "0.0.0-dev"
        ndk { abiFilters += "arm64-v8a" }
        buildConfigField("String", "BODY", "\"jp.espresso3389.methings.body\"")
        buildConfigField("String", "OFFICIAL", "\"jp.espresso3389.methings.v2\"")
        // The production certificate, see docs/RELEASE.md.
        buildConfigField("String", "OFFICIAL_CERT", "\"154c024b1374c2da55b3dfa4fd7d57b9a05a44ed46977b4c0bb10471e0cd624f\"")
        buildConfigField("String", "FEED", "\"https://methings.org/latest.json\"")
    }

    // Shared with :app. The original SDK debug key is the production signer and must not be used.
    signingConfigs.getByName("debug") {
        storeFile = gradle.gradleUserHomeDir.resolve("methings/debug.keystore")
    }
    buildTypes {
        debug { applicationIdSuffix = ".dev" }
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { buildConfig = true }
    // The ADB pairing and TLS libraries are loaded from the APK's extracted files.
    packaging { jniLibs { useLegacyPackaging = true } }
}

tasks.matching { it.name == "validateSigningDebug" }.configureEach {
    dependsOn(":app:createDevelopmentKey")
}

dependencies {
    implementation("com.android.tools.build:apksig:9.0.1")
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.conscrypt:conscrypt-android:2.10.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
