plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "dev.unicam"
    compileSdk = 37
    buildToolsVersion = "37.0.0"
    defaultConfig {
        applicationId = "io.github.fughilli.unicam"
        minSdk = 36
        // From 37 on, Android ignores an app's fixed orientation on large screens, such as an unfolded phone.
        targetSdk = 36
        versionCode = 3
        versionName = "1.1"
        manifestPlaceholders["label"] = "UniCam"
    }
    buildTypes {
        // Lives beside the released app, which is signed with another key.
        debug { applicationIdSuffix = ".debug"; manifestPlaceholders["label"] = "UniCam debug" }
    }
    buildFeatures { compose = true }
    // An encrypted list of libraries that only Google can read. F-Droid refuses it.
    dependenciesInfo { includeInApk = false }
    // The optional accuracy checks solve many alignments at once.
    testOptions { unitTests.all { it.maxHeapSize = "3g"; it.maxParallelForks = 2 } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.compose)
    implementation(libs.media3.muxer)
    implementation(libs.media3.common)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui)
    implementation(libs.serialization.json)
    testImplementation(libs.junit)
}
