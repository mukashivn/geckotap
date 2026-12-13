import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

val demoSwapRequested = providers.gradleProperty("geckotapDemoSwap").map { it == "true" }.orElse(false)
// TEST ONLY: `-PgeckotapLocalWorker=true` points the release build (prod id + release cert, so wallet identity works)
// at the local Worker over `adb reverse tcp:8787 tcp:8787`, with cleartext allowed for 127.0.0.1 only. Never ship it.
val localWorkerRequested = providers.gradleProperty("geckotapLocalWorker").map { it == "true" }.orElse(false).get()

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    systemProperty("geckotap.test.demoSwap", demoSwapRequested.get().toString())
}

// Release signing secrets live only in the git-ignored android/release-signing.properties
// (storeFile, storePassword, keyAlias, keyPassword). Absent file => release stays unsigned.
val releaseSigningProps = Properties().apply {
    val f = rootProject.file("release-signing.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.android"
    compileSdk = 37

    defaultConfig {
        // Own identity: https://geckotap-id.bee-dev.workers.dev/.well-known/assetlinks.json lists this package
        // + signing cert (identity-site/). Earlier Phantom blocks were caused by the SPL Memo (D5), not the domain.
        applicationId = "fun.geckotap.app"
        minSdk = 26
        targetSdk = 37
        versionCode = 2
        versionName = "1.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        manifestPlaceholders["appLabel"] = "GeckoTap"
    }

    signingConfigs {
        if (releaseSigningProps.containsKey("storeFile")) {
            create("release") {
                storeFile = rootProject.file(releaseSigningProps.getProperty("storeFile"))
                storePassword = releaseSigningProps.getProperty("storePassword")
                keyAlias = releaseSigningProps.getProperty("keyAlias")
                keyPassword = releaseSigningProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            // Installs side by side with the release app (own journal/data); local Worker via `adb reverse tcp:8787 tcp:8787`.
            applicationIdSuffix = ".debug"
            manifestPlaceholders["appLabel"] = "GeckoTap Debug"
            buildConfigField("String", "WORKER_URL", "\"http://127.0.0.1:8787\"")
            buildConfigField("boolean", "LIVE_SWAP_ENABLED", demoSwapRequested.get().toString())
        }
        // FR-026 / T001: no provider credential is injected into any build type. The phone talks to the
        // public, credential-free Solana RPC; provider keys stay in Worker secrets only.
        release {
            val workerUrl = if (localWorkerRequested) "http://127.0.0.1:8787" else "https://geckotap-worker.bee-dev.workers.dev"
            buildConfigField("String", "WORKER_URL", "\"$workerUrl\"")
            if (localWorkerRequested) manifestPlaceholders["appLabel"] = "GeckoTap Local"
            // Owner decision 2026-12-11: swap on in release. Worker caps mainnet invoices (MAX_MAINNET_AMOUNT_ATOMIC, default 1 USDC).
            buildConfigField("boolean", "LIVE_SWAP_ENABLED", "true")
            signingConfigs.findByName("release")?.let { signingConfig = it }
            isMinifyEnabled = true
            isShrinkResources = true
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
    if (localWorkerRequested) {
        // Reuse the debug-only cleartext config (127.0.0.1 / localhost) for this test-only release.
        sourceSets.getByName("release") {
            res.srcDir("src/debug/res")
            manifest.srcFile("src/debug/AndroidManifest.xml")
        }
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.multimult)
    implementation(libs.seeker.connect)
    implementation(libs.seeker.connect.compose)
    implementation(libs.zxing.core)
    testImplementation(libs.junit)
    testImplementation(libs.org.json)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
