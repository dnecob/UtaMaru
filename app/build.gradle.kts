plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "org.example.voicepitchlooper"
    compileSdk = 36
    defaultConfig {
        applicationId = "org.example.voicepitchlooper"
        minSdk = 31              // Android 12+
        targetSdk = 36
        versionCode = 49
        versionName = "0.10.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // CMake downloads missing Signalsmith headers during initial Gradle Sync.
    externalNativeBuild {
        cmake { path = file("src/main/cpp/CMakeLists.txt") }
    }
    // Local signing credentials are read from the user's Gradle properties, never from Git.
    val releaseStore = providers.gradleProperty("utamaruSigningStoreFile").orNull
    val releaseStorePassword = providers.gradleProperty("utamaruSigningStorePassword").orNull
    val releaseAlias = providers.gradleProperty("utamaruSigningKeyAlias").orNull
    val releaseKeyPassword = providers.gradleProperty("utamaruSigningKeyPassword").orNull
    if (listOf(releaseStore, releaseStorePassword, releaseAlias, releaseKeyPassword).all { it != null }) {
        signingConfigs.create("localRelease") {
            storeFile = file(requireNotNull(releaseStore))
            storePassword = releaseStorePassword
            keyAlias = releaseAlias
            keyPassword = releaseKeyPassword
        }
    }
    buildTypes {
        debug {
            isDefault = false
        }
        release {
            isDefault = true
            isMinifyEnabled = false
            signingConfigs.findByName("localRelease")?.let { signingConfig = it }
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}
