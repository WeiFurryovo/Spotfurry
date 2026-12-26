import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.com.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

val watchAbi = providers.gradleProperty("spotfurry.watchAbi").orNull
val watchArchitectures = setOf("armeabi-v7a", "arm64-v8a", "x86_64")
require(watchAbi == null || watchAbi in watchArchitectures)

android {
    namespace = "com.weifurry.spotfurry"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "com.weifurry.spotfurry"
        minSdk = 26
        targetSdk = 36
        versionCode = 6
        versionName = "0.4.0"
        ndk.abiFilters += watchAbi?.let { setOf(it) } ?: watchArchitectures

        resValue(
            "string",
            "apple_music_developer_token",
            providers.gradleProperty("spotfurry.appleMusicDeveloperToken").orElse("").get()
        )
        resValue(
            "string",
            "apple_music_test_song_id",
            providers.gradleProperty("spotfurry.appleMusicTestSongId").orElse("").get()
        )
        resValue(
            "string",
            "apple_music_auth_base_url",
            providers
                .gradleProperty("spotfurry.appleMusicAuthBaseUrl")
                .orElse("https://spotfurry-auth.weifurry-c80.workers.dev")
                .get()
        )
        resValue(
            "string",
            "spotify_auth_base_url",
            providers
                .gradleProperty("spotfurry.spotifyAuthBaseUrl")
                .orElse("https://spotfurry-auth.weifurry-c80.workers.dev")
                .get()
        )
    }

    signingConfigs {
        create("spotfurryDebug") {
            storeFile = rootProject.file("app/signing/spotfurry-debug.keystore")
            storePassword = "spotfurry"
            keyAlias = "spotfurry-debug"
            keyPassword = "spotfurry"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("spotfurryDebug")
        }

        release {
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
        isCoreLibraryDesugaringEnabled = true
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    buildFeatures {
        compose = true
        resValues = true
    }

    packaging {
        jniLibs.useLegacyPackaging = true
        // Do not package a stale binary left by switching from an experiment branch.
        jniLibs.excludes += "**/libspotfurry_librespot.so"
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    val composeBom = platform(libs.androidx.compose.bom)

    implementation(composeBom)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.session)
    val browser = if (watchAbi == null) "geckoview" else "geckoview-$watchAbi"
    implementation("org.mozilla.geckoview:$browser:${libs.versions.geckoview.get()}")
    implementation(libs.wear.compose.material)
    implementation(libs.wear.compose.foundation)
    implementation(libs.wear.compose.navigation3)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.material.icons.extended)
    implementation(libs.zxing.core)
    implementation(fileTree("libs") { include("*.jar", "*.aar") })

    coreLibraryDesugaring(libs.desugar.jdk.libs)

    testImplementation(libs.junit)

    debugImplementation(libs.compose.ui.tooling)
}
