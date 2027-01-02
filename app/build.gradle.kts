import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.com.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.weifurry.spotfurry"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.weifurry.spotfurry"
        minSdk = 26
        targetSdk = 36
        versionCode = 11
        versionName = "0.5.0-playplay"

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
        // Do not package a stale binary left by switching from an experiment branch,
        // and omit unsupported 32-bit x86 so every packaged ABI ships libspotfurry_playplay.so.
        jniLibs.excludes += listOf("**/libspotfurry_librespot.so", "**/x86/**")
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
    implementation(libs.media3.exoplayer.hls)
    implementation(libs.media3.exoplayer.dash)
    implementation(libs.media3.session)
    implementation(libs.wear.compose.material)
    implementation(libs.horologist.media)
    implementation(libs.horologist.audio)
    implementation(libs.horologist.material)
    implementation(libs.horologist.layout)
    implementation(libs.wear.chips)
    implementation(libs.wear.compose.foundation)
    implementation(libs.wear.compose.navigation3)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.serialization.protobuf)
    implementation(libs.okhttp)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.material.icons.extended)
    implementation(libs.zxing.core)
    implementation(libs.wear.ongoing)
    implementation(libs.wear.tiles)
    implementation(libs.wear.protolayout)
    implementation(libs.wear.protolayout.material)
    implementation(libs.wear.complications.ktx)
    implementation(fileTree("libs") { include("*.jar", "*.aar") })

    coreLibraryDesugaring(libs.desugar.jdk.libs)

    testImplementation(libs.junit)

    debugImplementation(libs.compose.ui.tooling)
}
