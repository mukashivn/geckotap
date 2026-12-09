import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

val pocRpcProps = Properties().apply {
    rootProject.file("poc-rpc.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}

fun pocRpc(key: String): String {
    val v = (pocRpcProps.getProperty(key) ?: System.getenv(key) ?: "").trim()
    require(v.isEmpty() || (v.startsWith("https://") && !v.contains('"') && !v.contains('\\'))) { "$key must be an https URL" }
    return v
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
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        debug {
            // Phase 0 POC: optional dedicated phone RPC (e.g. same provider as the Worker, so the
            // blockhash it returns is known to the node that broadcasts). Read from the git-ignored
            // android/poc-rpc.properties or env. The URL ends up inside the DEBUG APK: use a key
            // restricted to this POC and never ship it (T24 secret scan). Release builds get "".
            buildConfigField("String", "MAINNET_RPC_URL", "\"${pocRpc("GECKOTAP_MAINNET_RPC_URL")}\"")
            buildConfigField("String", "DEVNET_RPC_URL", "\"${pocRpc("GECKOTAP_DEVNET_RPC_URL")}\"")
        }
        release {
            buildConfigField("String", "MAINNET_RPC_URL", "\"\"")
            buildConfigField("String", "DEVNET_RPC_URL", "\"\"")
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
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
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
    testImplementation(libs.junit)
    testImplementation(libs.org.json)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
