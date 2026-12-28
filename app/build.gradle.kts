import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
    id("com.google.dagger.hilt.android")
}

android {
    namespace = "com.iosmaps.rea"
    // Purpose/Contract: satisfy the donor OkHttp5.5.1 AAR's minCompileSdk37; runtime targets remain below.
    // Invocation/Verification: GitHub release build; retain target36/min29 and existing package/signing.
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    defaultConfig {
        // Separate install identity: the original Maps app remains installed independently.
        applicationId = "com.iosmaps.appleweb"
        minSdk = 29 // unchanged Vela runtime requires Android 10
        targetSdk = 36
        versionCode = 4
        versionName = "0.4"
        // N of the release tag "ci-N-attempt", set by build-apk.yml for published builds only; 0 = Updater.kt never checks.
        buildConfigField("int", "BUILD_NUMBER", (System.getenv("RELEASE_BUILD_NUMBER")?.toIntOrNull() ?: 0).toString())
        // Apple place data and the existing Vela keyless route provider require no personal API key.
        // Keep the original phone ABI policy for Vela's native libraries.
        ndk { abiFilters += "arm64-v8a" }
    }
    // Apple 3D buildings (Claude 2026-12-01): native style-73 decoder (app/src/main/cpp, bldg142 from iosmaps-rea renderer-core).
    ndkVersion = "27.0.12077973"
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }
    buildFeatures { compose = true; buildConfig = true }
    // Purpose: consume bundled library Baseline Profiles in an installable non-debuggable APK.
    // Invocation: :app:assembleRelease; ProfileInstaller 1.4.1 comes from vela-app-runtime.
    // Contract: retain the existing signing identity and donor's no-shrinking policy.
    // Verification: source port only; release lint/build and assets/dexopt/baseline.prof remain acceptance gates.
    buildTypes {
        getByName("release") {
            isDebuggable = false
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    tasks.withType<KotlinCompile>().configureEach { compilerOptions.jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.core:core-ktx:1.18.0")
    // Purpose: reuse the donor's Vela guidance screen in this application, with its Hilt graph.
    // Invocation: Directions GO -> VelaNavigationActivity; Apple WebView remains in the back stack.
    // Contract: identical donor modules, no Google map/navigation dependency; runtime validation pending.
    implementation(project(":vela-app-runtime"))
    implementation("com.google.dagger:hilt-android:2.60.1")
    ksp("com.google.dagger:hilt-android-compiler:2.60.1")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    // Look Around (ported from applemaps-consumer-nav): Apple coverage tiles are protobuf; GroundMetadataTile is checked in as lite Java.
    implementation("com.google.protobuf:protobuf-javalite:3.22.3")
    // R3dCodec uses the donor's XZ/LZMA implementation for phone-side Flyover decoding.
    implementation("org.tukaani:xz:1.10")
    // Purpose/Invocation: donor Flyover HTTP/2 pooling; one source-owned client closes on renderer teardown.
    // Contract: same pinned donor version; AndroidX Startup initializes its Android platform integration.
    // Verification: actual Apple requests and GitHub release compilation.
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
}
