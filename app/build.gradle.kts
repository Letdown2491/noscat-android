import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "io.github.letdown2491.noscat"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "io.github.letdown2491.noscat"
        minSdk = 26
        // Not 37 yet: an app that targets Android 17 needs the user's
        // permission to reach devices on the home network. It comes with
        // noscat 0.13, whose Bluetooth asks for the same permission group.
        targetSdk = 36
        // versionName shares noscat's major.minor (0.7 runs noscat 0.7);
        // the patch counts app-only releases. versionCode goes up with
        // every release.
        versionCode = 16
        versionName = "0.12.0"
        // noscat-ffi is built for arm64 only, so leave out the other ABIs
        // that dependencies bring; a 32-bit phone must not install an APK
        // that crashes without libnoscat_ffi.so.
        ndk { abiFilters += "arm64-v8a" }
    }

    // Release signing: keystore.properties at the repo root (never
    // committed) names the keystore and its passwords:
    //   storeFile=/home/you/.android/noscat-release.jks
    //   storePassword=...
    //   keyAlias=noscat
    //   keyPassword=...
    // Without it, assembleRelease builds an unsigned APK.
    val keystoreFile = rootProject.file("keystore.properties")
    val releaseSigning = if (keystoreFile.exists()) {
        val props = Properties().apply { keystoreFile.inputStream().use { load(it) } }
        signingConfigs.create("release") {
            storeFile = file(props.getProperty("storeFile"))
            storePassword = props.getProperty("storePassword")
            keyAlias = props.getProperty("keyAlias")
            keyPassword = props.getProperty("keyPassword")
        }
    } else {
        null
    }

    buildTypes {
        release {
            // No R8: JNA (the uniffi bindings) finds its classes by
            // reflection, and the app is small enough without shrinking.
            isMinifyEnabled = false
            signingConfig = releaseSigning
        }
    }

    buildFeatures {
        compose = true
    }

    // Termux's library only starts local shells, which this app never does,
    // and it is laid out for 4 KB memory pages, so phones with 16 KB pages
    // would warn about it.
    packaging {
        jniLibs.excludes += "**/libtermux.so"
    }

    // Known findings live in the baseline, so lint flags only new ones:
    // NewApi in the generated uniffi bindings (their Cleaner falls back at
    // runtime) and ProduceStateDoesNotAssignValue false positives.
    // Regenerate with :app:updateLintBaseline after fixing one.
    lint {
        baseline = file("lint-baseline.xml")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // uniffi-generated Kotlin bindings are JNA-based; the @aar classifier is
    // the Android artifact (classes + native .so libs for jna).
    implementation("net.java.dev.jna:jna:5.19.1@aar")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    // The terminal: Termux's emulator and renderer (Apache 2.0, see
    // NOTICE), driven by remote bytes; no local process.
    implementation("com.github.termux.termux-app:terminal-view:v0.118.3")
    // QR: core encodes the npub to a bitmap; embedded provides the scan activity.
    implementation("com.google.zxing:core:3.6.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0@aar")

    val composeBom = platform("androidx.compose:compose-bom:2026.12.00")
    implementation(composeBom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.1")
    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("org.jetbrains.kotlin:kotlin-test-junit:2.5.0")
    testImplementation("junit:junit:4.13.2")
    // The real org.json for unit tests (android.jar's is a stub).
    testImplementation("org.json:json:20261213")
}
