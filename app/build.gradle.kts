import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.sentry.android.gradle)
}

val localProps = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }
        ?.inputStream()?.use(::load)
}
fun secretValue(key: String): String =
    System.getenv(key) ?: localProps.getProperty(key) ?: ""

val releaseKeystorePath = System.getenv("ANDROID_KEYSTORE_PATH")
val releaseKeystorePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
val releaseKeyAlias = System.getenv("ANDROID_KEY_ALIAS")
val releaseKeyPassword = System.getenv("ANDROID_KEY_PASSWORD")
val releaseSigningValues = listOf(
    releaseKeystorePath,
    releaseKeystorePassword,
    releaseKeyAlias,
    releaseKeyPassword
)
val releaseSigningConfigured = releaseSigningValues.all { !it.isNullOrBlank() }

if (releaseSigningValues.any { !it.isNullOrBlank() } && !releaseSigningConfigured) {
    throw org.gradle.api.GradleException(
        "Set ANDROID_KEYSTORE_PATH, ANDROID_KEYSTORE_PASSWORD, ANDROID_KEY_ALIAS, and ANDROID_KEY_PASSWORD together."
    )
}

tasks.configureEach {
    if (name.contains("Release", ignoreCase = true) && !releaseSigningConfigured) {
        doFirst {
            throw org.gradle.api.GradleException(
                "Release builds require a signing keystore. Configure the Android signing environment variables."
            )
        }
    }
}

android {
    namespace = "com.copilot.android"
    compileSdk = 36

    if (releaseSigningConfigured) {
        signingConfigs {
            create("release") {
                storeFile = file(checkNotNull(releaseKeystorePath))
                storePassword = checkNotNull(releaseKeystorePassword)
                keyAlias = checkNotNull(releaseKeyAlias)
                keyPassword = checkNotNull(releaseKeyPassword)
            }
        }
    }

    defaultConfig {
        applicationId = "com.copilot.android"
        minSdk = 26 // Platform SpeechRecognizer/TTS voice pipeline
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = "com.copilot.android.HiltTestRunner"

        buildConfigField(
            "String",
            "GOOGLE_OAUTH_WEB_CLIENT_ID",
            "\"${System.getenv("GOOGLE_OAUTH_WEB_CLIENT_ID") ?: ""}\"",
        )
        buildConfigField(
            "String",
            "GOOGLE_OAUTH_WEB_CLIENT_SECRET",
            "\"${System.getenv("GOOGLE_OAUTH_WEB_CLIENT_SECRET") ?: ""}\"",
        )
        buildConfigField(
            "String",
            "SENTRY_DSN",
            "\"${secretValue("SENTRY_DSN")}\"",
        )
        buildConfigField(
            "String",
            "DAVOICE_LICENSE_KEY",
            "\"${secretValue("DAVOICE_LICENSE_KEY")}\"",
        )
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            if (releaseSigningConfigured) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isDebuggable = true
        }
    }

    // DaVoice native engines are arm64-only; the ABI split below only ships arm64-v8a.

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a")
            isUniversalApk = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            pickFirsts += "lib/arm64-v8a/libc++_shared.so"
            pickFirsts += "lib/armeabi-v7a/libc++_shared.so"
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    // DaVoice model assets must stay uncompressed for mmap loading.
    androidResources {
        noCompress("dm", "onnx", "json")
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    // KSP generated sources for Room and AppSearch
    sourceSets {
        getByName("main").kotlin.srcDirs("build/generated/ksp/main/kotlin")
    }
}

dependencies {
    // AndroidX Core
    implementation(libs.androidx.core)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.lifecycle.viewmodel)
    implementation(libs.androidx.lifecycle.viewmodel.savedstate)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.activity.compose)

    // Compose BOM — all Compose versions aligned
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    implementation(libs.compose.animation)
    implementation(libs.compose.foundation)
    debugImplementation(libs.compose.ui.tooling)

    // Navigation
    implementation(libs.navigation.compose)

    // Room — conversation & workflow persistence
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    // DataStore — preferences & onboarding state
    implementation(libs.datastore.preferences)
    implementation(libs.work.runtime)
    implementation(libs.hilt.work)

    // Hilt — dependency injection
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.hilt.navigation.compose)

    // Coroutines
    implementation(libs.coroutines.android)

    // Kotlin serialization (workflow plans, memory facts)
    implementation(libs.kotlinx.serialization.json)

    // Koog OpenAI-compatible LLM client
    implementation(libs.koog.openai.client)
    implementation(libs.koog.http.client.okhttp)
    implementation(libs.okhttp)

    // Google Play services (fused location provider)
    implementation(libs.play.services.location)

    // Google Identity authorization for Workspace APIs (Calendar, Gmail, ...)
    implementation(libs.play.services.auth)

    // AppSearch — on-device index for user-picked document folders
    implementation(libs.appsearch)
    implementation(libs.appsearch.local.storage)
    implementation(libs.documentfile)

    // Shizuku privileged execution bridge
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)

    // DaVoice voice-agent SDK (wake word, on-device STT/TTS, local agent LLM)
    implementation(libs.davoice.keyworddetection)
    implementation(libs.davoice.tts)
    implementation(libs.davoice.llm)
    implementation(libs.picovoice.voice.processor)
    implementation(libs.multidex)
    implementation(libs.appcompat)

    // Sentry crash reporting & agent performance tracing
    implementation(libs.sentry.android)

    // Utilities
    implementation(libs.timber)

    // Unit tests
    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.json)

    // Instrumented tests
    androidTestImplementation(libs.junit.ext)
    androidTestImplementation(libs.espresso.core)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    androidTestImplementation(libs.mockk.android)
    androidTestImplementation(libs.hilt.android.testing)
    kspAndroidTest(libs.hilt.compiler)
    debugImplementation(libs.compose.ui.test.manifest)
}
