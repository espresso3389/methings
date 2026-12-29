plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// The original SDK debug key is now the production signer. Never fall back to it.
val developmentKey = gradle.gradleUserHomeDir.resolve("methings/debug.keystore")
val createDevelopmentKey = tasks.register<Exec>("createDevelopmentKey") {
    val keytool = if (File.separatorChar == '\\') "keytool.exe" else "keytool"
    executable = File(System.getProperty("java.home"), "bin/$keytool").absolutePath
    args("-genkeypair", "-keystore", developmentKey, "-storepass", "android",
        "-alias", "androiddebugkey", "-keypass", "android", "-keyalg", "RSA",
        "-validity", "10950", "-dname", "CN=me.things Development,O=Android,C=US")
    outputs.file(developmentKey)
    onlyIf { !developmentKey.exists() }
}
tasks.matching { it.name == "validateSigningDebug" }.configureEach {
    dependsOn(createDevelopmentKey)
}

android {
    namespace = "jp.espresso3389.methings"
    compileSdk = 36

    defaultConfig {
        applicationId = "jp.espresso3389.methings.v2"
        minSdk = 30
        targetSdk = 35
        // Untagged local builds keep the last pre-automation development install compatible.
        val buildCode = providers.gradleProperty("methingsVersionCode").orNull
        val buildName = providers.gradleProperty("methingsVersionName").orNull
        require((buildCode == null) == (buildName == null)) { "Supply both version properties together" }
        versionCode = buildCode?.toInt() ?: 290
        versionName = buildName ?: "0.0.0-dev"

        // Only scripts/release_apk.sh and publish_release.ps1 set this, so every other build can be told apart.
        val official = providers.gradleProperty("methingsOfficial").orNull == "true"
        manifestPlaceholders["appIcon"] = if (official) "@mipmap/ic_launcher" else "@mipmap/ic_launcher_own"
        manifestPlaceholders["appRoundIcon"] = if (official) "@mipmap/ic_launcher_round" else "@mipmap/ic_launcher_own"

        // A build made by someone else must not be replaced by an official release without asking.
        buildConfigField("boolean", "OFFICIAL_RELEASE", "$official")

        // Who the app of this phone's own bootstrap accepts data from, see docs/BOOTSTRAP.md.
        buildConfigField("String", "OFFICIAL_CERT", "\"154c024b1374c2da55b3dfa4fd7d57b9a05a44ed46977b4c0bb10471e0cd624f\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            val abis = (findProperty("abiFilters") as? String)
                ?.split(",")
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.toSet()
                ?: setOf("arm64-v8a")
            abiFilters += abis
        }
    }

    signingConfigs.getByName("debug") {
        storeFile = developmentKey
    }
    buildTypes {
        release {
            isDebuggable = false
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.05.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.browser:browser:1.8.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    // HTTP client for LLM APIs (Anthropic / OpenAI-compatible)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // First-class USB-Serial driver for M5Stack / ESP32 / Arduino (CP210x, CH34x/CH9102, FTDI, CDC-ACM)
    implementation("com.github.mik3y:usb-serial-for-android:3.9.0")

    // On-device offline OCR (ML Kit Text Recognition) for grounded visual servoing
    implementation("com.google.mlkit:text-recognition:16.0.1")

    // On-device Android AICore (Gemini Nano) via ML Kit GenAI Prompt API (text + multimodal vision)
    implementation("com.google.mlkit:genai-prompt:1.0.0")

    // Google ARCore for real-time 30fps non-AI 6-DoF VIO SLAM + Depth/PointCloud obstacle sensing
    implementation("com.google.ar:core:1.48.0")

    // Embedded QuickJS (ES2023 + native async/await & Promises) for autonomous control scripts (run_script)
    implementation("io.github.dokar3:quickjs-kt:1.0.5")

    // Offline QR code generation for LAN remote UI access
    implementation("com.google.zxing:core:3.5.3")

    // Built-in standalone on-device Wireless ADB (ADB-TLS + SPAKE2 pairing, zero external apps)
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.conscrypt:conscrypt-android:2.10.0")

    // Unit tests
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}

// The encrypted relay and the local WebView consume the same self-contained page.
abstract class BundleWebUi : DefaultTask() {
    @get:InputDirectory
    abstract val webSource: DirectoryProperty

    @get:OutputDirectory
    abstract val webAssets: DirectoryProperty

    @TaskAction
    fun bundle() {
        val template = webSource.get().file("index.html").asFile.readText()
        val page = Regex("""(?m)^// include ([a-z0-9]+[.]js)\r?$""").replace(template) {
            webSource.get().file(it.groupValues[1]).asFile.readText()
        }
        val target = webAssets.get().file("www/index.html").asFile
        target.parentFile.mkdirs()
        target.writeText(page)
    }
}
androidComponents.onVariants { variant ->
    val bundleWebUi = tasks.register<BundleWebUi>("bundle${variant.name.replaceFirstChar { it.uppercase() }}WebUi") {
        webSource.set(layout.projectDirectory.dir("src/main/web"))
    }
    variant.sources.assets?.addGeneratedSourceDirectory(bundleWebUi, BundleWebUi::webAssets)
}
