plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val applovinSdkKey = providers.gradleProperty("APPLOVIN_SDK_KEY")
    .orElse(providers.environmentVariable("APPLOVIN_SDK_KEY"))
    .orElse("")
    .get()
val rewardedAdUnitId = providers.gradleProperty("APPLOVIN_REWARDED_AD_UNIT_ID")
    .orElse(providers.environmentVariable("APPLOVIN_REWARDED_AD_UNIT_ID"))
    .orElse("")
    .get()
val androidVersionCode = providers.environmentVariable("ANDROID_VERSION_CODE")
    .orElse("1")
    .get()
    .toInt()
val androidVersionName = providers.environmentVariable("ANDROID_VERSION_NAME")
    .orElse("1.0.$androidVersionCode")
    .get()
val buildBranch = providers.environmentVariable("BUILD_BRANCH").orElse("local").get()
val buildCommit = providers.environmentVariable("BUILD_COMMIT").orElse("unknown").get()
val buildTime = providers.environmentVariable("BUILD_TIME").orElse("unknown").get()

android {
    namespace = "com.adcoin.client"
    compileSdk = 35

    defaultConfig {
        minSdk = 24
        targetSdk = 35
        versionCode = androidVersionCode
        versionName = androidVersionName
        manifestPlaceholders["applovinSdkKey"] = applovinSdkKey
        buildConfigField("String", "APPLOVIN_SDK_KEY", "\"$applovinSdkKey\"")
        buildConfigField("String", "APPLOVIN_REWARDED_AD_UNIT_ID", "\"$rewardedAdUnitId\"")
        buildConfigField("String", "BUILD_BRANCH", "\"$buildBranch\"")
        buildConfigField("String", "BUILD_COMMIT", "\"$buildCommit\"")
        buildConfigField("String", "BUILD_TIME", "\"$buildTime\"")
    }

    // The main APK embeds the separately installable copy APK as an asset.
    // CI builds the copy flavor first and places it in this generated directory.
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/embeddedCopyAssets"))

    flavorDimensions += "distribution"
    productFlavors {
        // Do not name this flavor "main": Android already has a source set named "main".
        create("primary") {
            dimension = "distribution"
            applicationId = "com.pavloffmedev.dcn"
        }
        create("copy") {
            dimension = "distribution"
            applicationId = "com.pavloffmedev.dcn.copy"
        }
    }

    signingConfigs {
        create("release") {
            storeFile = file(System.getenv("ANDROID_KEYSTORE_PATH") ?: "release.keystore")
            storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
            keyAlias = System.getenv("ANDROID_KEY_ALIAS")
            keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
        }
    }

    buildTypes {
        getByName("release") {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging {
        resources.excludes += setOf("/META-INF/AL2.0", "/META-INF/LGPL2.1")
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.02.00"))
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("com.applovin:applovin-sdk:13.7.0")
    // Shizuku 13.1.x makes Shizuku.newProcess() private; 12.2.0 retains
    // the public API used by MainActivity. Keep API and provider in sync.
    implementation("dev.rikka.shizuku:api:12.2.0")
    implementation("dev.rikka.shizuku:provider:12.2.0")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
